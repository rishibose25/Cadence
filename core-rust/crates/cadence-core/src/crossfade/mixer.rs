#![forbid(unsafe_code)]
#![cfg_attr(
    not(test),
    deny(
        clippy::unwrap_used,
        clippy::expect_used,
        clippy::panic,
        clippy::indexing_slicing
    )
)]

use crate::crossfade::contracts::TransitionPlan;
use crate::crossfade::gains::{db_to_linear, GainLut, GainSmoother};
use crate::crossfade::handoff::{PlanTripleReader, RtCommand, SpscCommandQueue, MAX_PLANAR_CHANNELS};
use crate::crossfade::limiter::ChannelLinkedSoftLimiter;
use crate::crossfade::state::{TransitionState, TransitionStateMachine};

pub const MAX_BLOCK_FRAMES: usize = 8192;
const CHUNK_FRAMES: usize = 256;
const DENORMAL_THRESHOLD: f32 = 1.0e-20_f32;

/// Branchless denormal flush and NaN/Inf sanitization for real-time audio safety.
#[inline(always)]
pub fn sanitize_and_flush_denormal(sample: f32) -> f32 {
    if !sample.is_finite() || sample.abs() < DENORMAL_THRESHOLD {
        0.0
    } else {
        sample
    }
}

/// Preallocated planar workspace for up to `16` channels and `8192` frames, allocated once
/// off the audio thread so the real-time callback performs zero heap allocations.
pub struct PreallocatedPlanarScratch {
    channels: usize,
    max_frames: usize,
    planes: Vec<Vec<f32>>,
}

impl PreallocatedPlanarScratch {
    pub fn new(channels: usize, max_frames: usize) -> Self {
        let ch = channels.clamp(1, MAX_PLANAR_CHANNELS);
        let frames = max_frames.clamp(1, MAX_BLOCK_FRAMES);
        Self {
            channels: ch,
            max_frames: frames,
            planes: (0..ch).map(|_| vec![0.0f32; frames]).collect(),
        }
    }

    pub fn channels(&self) -> usize {
        self.channels
    }

    pub fn max_frames(&self) -> usize {
        self.max_frames
    }

    /// Borrows mutable channel slices up to `frames` without heap allocation.
    pub fn as_mut_slices<'a>(
        &'a mut self,
        active_channels: usize,
        frames: usize,
        out: &mut [Option<&'a mut [f32]>],
    ) {
        let ch_limit = active_channels.min(self.channels).min(out.len());
        let f_limit = frames.min(self.max_frames);
        for (dst, plane) in out.iter_mut().zip(self.planes.iter_mut()).take(ch_limit) {
            *dst = plane.get_mut(..f_limit);
        }
    }
}

/// Real-time-safe planar `f32` crossfade mixer supporting `1..=16` channels and any block size
/// `1..=8192`, including mid-block transition start/end boundaries.
///
/// Strictly `#![forbid(unsafe_code)]`, zero heap allocations in `process_planar`, zero locks,
/// zero panics/unwraps/indexing in the hot path.
pub struct CrossfadeMixer {
    sample_rate_hz: u32,
    channels: usize,
    lut: &'static GainLut,
    state_machine: TransitionStateMachine,
    out_norm_smoother: GainSmoother,
    in_norm_smoother: GainSmoother,
    limiter: ChannelLinkedSoftLimiter,
    limiter_enabled: bool,
    last_plan_id: u64,
}

impl CrossfadeMixer {
    pub fn new(sample_rate_hz: u32, channels: usize) -> Self {
        let sr = sample_rate_hz.max(8_000);
        let ch = channels.clamp(1, MAX_PLANAR_CHANNELS);
        Self {
            sample_rate_hz: sr,
            channels: ch,
            // Eagerly initializes the immutable quarter-wave LUT off the audio thread.
            lut: GainLut::global(),
            state_machine: TransitionStateMachine::new(sr),
            out_norm_smoother: GainSmoother::new(1.0),
            in_norm_smoother: GainSmoother::new(1.0),
            limiter: ChannelLinkedSoftLimiter::default(),
            limiter_enabled: true,
            last_plan_id: 0,
        }
    }

    pub fn set_limiter_enabled(&mut self, enabled: bool) {
        self.limiter_enabled = enabled;
    }

    pub fn set_immediate_norm_gains(&mut self, out_db: f32, in_db: f32) {
        self.out_norm_smoother.set_immediate(db_to_linear(out_db));
        self.in_norm_smoother.set_immediate(db_to_linear(in_db));
    }

    pub fn state(&self) -> TransitionState {
        self.state_machine.state()
    }

    pub fn state_machine(&self) -> &TransitionStateMachine {
        &self.state_machine
    }

    pub fn state_machine_mut(&mut self) -> &mut TransitionStateMachine {
        &mut self.state_machine
    }

    pub fn arm_plan(&mut self, plan: TransitionPlan) {
        if plan.valid && plan.plan_id != 0 && plan.plan_id != self.last_plan_id {
            self.last_plan_id = plan.plan_id;
            let ramp_frames = ((u64::from(self.sample_rate_hz) * 8) / 1000).clamp(32, 1024) as u32;
            self.out_norm_smoother
                .set_target(db_to_linear(plan.gain_out_db), ramp_frames);
            // Incoming track hasn't entered yet (or enters at p=0 with gain 0), so snap its
            // loudness normalization gain smoothly before/at entry.
            self.in_norm_smoother
                .set_immediate(db_to_linear(plan.gain_in_db));
            self.state_machine.accept_plan(plan);
        } else if !plan.valid {
            self.state_machine.accept_plan(plan);
        }
    }

    /// Polls lock-free plan triple-buffer and SPSC command queue at callback start.
    pub fn poll_rt_inputs<const CMD_CAP: usize>(
        &mut self,
        plan_reader: &mut PlanTripleReader,
        cmd_queue: &SpscCommandQueue<CMD_CAP>,
    ) {
        if let Some(plan) = plan_reader.take_latest() {
            self.arm_plan(plan);
        }
        while let Some(cmd) = cmd_queue.pop() {
            if let RtCommand::FormatChanged {
                sample_rate_hz,
                channels,
            } = cmd
            {
                self.sample_rate_hz = sample_rate_hz.max(8_000);
                self.channels = usize::from(channels).clamp(1, MAX_PLANAR_CHANNELS);
            }
            self.state_machine.handle_command(cmd);
        }
    }

    /// Mixes planar `deck_a` and `deck_b` into planar `out` for `frames` frames (`1..=8192`)
    /// across `active_channels` (`1..=16`).
    ///
    /// Zero heap allocations, zero locks, zero panics, zero indexing in hot loops.
    pub fn process_planar(
        &mut self,
        deck_a: &[&[f32]],
        deck_b: &[&[f32]],
        out: &mut [&mut [f32]],
        active_channels: usize,
        frames: usize,
    ) {
        let ch_count = active_channels
            .min(self.channels)
            .min(MAX_PLANAR_CHANNELS)
            .min(deck_a.len())
            .min(deck_b.len())
            .min(out.len());
        if ch_count == 0 || frames == 0 {
            return;
        }

        let mut usable_frames = frames;
        for p in deck_a.iter().take(ch_count) {
            usable_frames = usable_frames.min(p.len());
        }
        for p in deck_b.iter().take(ch_count) {
            usable_frames = usable_frames.min(p.len());
        }
        for p in out.iter().take(ch_count) {
            usable_frames = usable_frames.min(p.len());
        }
        if usable_frames == 0 {
            return;
        }

        let headroom_db = self.state_machine.active_plan().headroom_db.clamp(-12.0, 0.0);

        let mut offset = 0usize;
        while offset < usable_frames {
            let chunk = (usable_frames - offset).min(CHUNK_FRAMES);

            // Stack-only per-frame coefficients for this <=256-frame L1-hot sub-chunk.
            let mut gain_a_buf = [0.0f32; CHUNK_FRAMES];
            let mut gain_b_buf = [0.0f32; CHUNK_FRAMES];
            let mut peak_buf = [0.0f32; CHUNK_FRAMES];
            let mut link_gain_buf = [1.0f32; CHUNK_FRAMES];

            for (ga, gb) in gain_a_buf
                .iter_mut()
                .zip(gain_b_buf.iter_mut())
                .take(chunk)
            {
                let coeffs = self.state_machine.step_frame(self.lut);
                let norm_a = self.out_norm_smoother.next();
                let norm_b = self.in_norm_smoother.next();
                let headroom_lin = if headroom_db < -1e-4 && coeffs.headroom_mod_weight > 0.0 {
                    db_to_linear(headroom_db * coeffs.headroom_mod_weight)
                } else {
                    1.0
                };
                let scale = coeffs.master_ramp_gain * headroom_lin;
                *ga = coeffs.out_curve_gain * norm_a * scale;
                *gb = coeffs.in_curve_gain * norm_b * scale;
            }

            // Pass 1: mix all channels using iterator/zip loops and track cross-channel peak.
            for (ch_out, (ch_a, ch_b)) in out
                .iter_mut()
                .zip(deck_a.iter().zip(deck_b.iter()))
                .take(ch_count)
            {
                let out_slice = ch_out.get_mut(offset..offset + chunk);
                let a_slice = ch_a.get(offset..offset + chunk);
                let b_slice = ch_b.get(offset..offset + chunk);

                if let (Some(dst_s), Some(a_s), Some(b_s)) = (out_slice, a_slice, b_slice) {
                    for (((dst, (&sa, &sb)), (&ga, &gb)), pk) in dst_s
                        .iter_mut()
                        .zip(a_s.iter().zip(b_s.iter()))
                        .zip(gain_a_buf.iter().zip(gain_b_buf.iter()))
                        .zip(peak_buf.iter_mut())
                    {
                        let clean_a = sanitize_and_flush_denormal(sa);
                        let clean_b = sanitize_and_flush_denormal(sb);
                        let mixed = sanitize_and_flush_denormal(clean_a * ga + clean_b * gb);
                        *dst = mixed;
                        let abs_m = mixed.abs();
                        if abs_m > *pk {
                            *pk = abs_m;
                        }
                    }
                }
            }

            // Pass 2: compute channel-linked limiter gain per frame & apply identically across
            // all channels so spatial inter-channel ratios and phase stay untouched.
            if self.limiter_enabled {
                let mut any_over_threshold = false;
                for (lg, &pk) in link_gain_buf.iter_mut().zip(peak_buf.iter()).take(chunk) {
                    let g = self.limiter.frame_gain(pk);
                    *lg = g;
                    if g < 1.0 {
                        any_over_threshold = true;
                    }
                }

                if any_over_threshold {
                    for ch_out in out.iter_mut().take(ch_count) {
                        if let Some(dst_s) = ch_out.get_mut(offset..offset + chunk) {
                            for (dst, &lg) in dst_s.iter_mut().zip(link_gain_buf.iter()) {
                                *dst = sanitize_and_flush_denormal(*dst * lg);
                            }
                        }
                    }
                }
            }

            offset += chunk;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crossfade::contracts::{CurveLaw, LowBandPolicy, PlannedBy};
    use crate::crossfade::handoff::new_plan_triple_buffer;

    fn make_plan(
        id: u64,
        start_out: u64,
        len_frames: u64,
        curve: CurveLaw,
        gain_out_db: f32,
        gain_in_db: f32,
    ) -> TransitionPlan {
        TransitionPlan {
            plan_id: id,
            start_frame_out: start_out,
            start_frame_in: 0,
            len_frames,
            curve,
            low_policy: LowBandPolicy::FullBand,
            tempo_ramp: None,
            gain_out_db,
            gain_in_db,
            headroom_db: 0.0,
            planned_by: PlannedBy::Default,
            valid: true,
        }
    }

    fn xorshift64(state: &mut u64) -> f32 {
        let mut x = *state;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        *state = x;
        let unit = ((x >> 40) as f32) / 16_777_216.0;
        unit * 2.0 - 1.0
    }

    #[test]
    fn uncorrelated_noise_output_power_stays_within_01db_of_constant() {
        let sr = 48_000u32;
        let fade_frames = 48_000u64 * 4; // 4 seconds
        let mut mixer = CrossfadeMixer::new(sr, 2);
        mixer.set_limiter_enabled(false); // verify pure mixing power law
        mixer.arm_plan(make_plan(1, 0, fade_frames, CurveLaw::EqualPower, 0.0, 0.0));

        // Two independent white-noise tracks with identical RMS (~0.25).
        let mut rng_a = 0x1234_5678_9ABC_DEF0u64;
        let mut rng_b = 0x0FED_CBA9_8765_4321u64;
        let a_l: Vec<f32> = (0..fade_frames).map(|_| xorshift64(&mut rng_a) * 0.25).collect();
        let a_r: Vec<f32> = (0..fade_frames).map(|_| xorshift64(&mut rng_a) * 0.25).collect();
        let b_l: Vec<f32> = (0..fade_frames).map(|_| xorshift64(&mut rng_b) * 0.25).collect();
        let b_r: Vec<f32> = (0..fade_frames).map(|_| xorshift64(&mut rng_b) * 0.25).collect();

        let mut out_l = vec![0.0f32; fade_frames as usize];
        let mut out_r = vec![0.0f32; fade_frames as usize];

        let a_refs = [a_l.as_slice(), a_r.as_slice()];
        let b_refs = [b_l.as_slice(), b_r.as_slice()];
        let mut out_refs = [out_l.as_mut_slice(), out_r.as_mut_slice()];
        mixer.process_planar(&a_refs, &b_refs, &mut out_refs, 2, fade_frames as usize);

        // Measure 125ms windows (6000 frames) across the overlap.
        let win = 6_000usize;
        let ref_power: f64 = a_l.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / a_l.len() as f64;
        for chunk in out_l.chunks_exact(win) {
            let p: f64 = chunk.iter().map(|&s| (s as f64) * (s as f64)).sum::<f64>() / win as f64;
            let diff_db = 10.0 * (p / ref_power).log10();
            assert!(
                diff_db.abs() < 0.1,
                "Window power excursion {diff_db} dB exceeded +/-0.1 dB"
            );
        }
    }

    #[test]
    fn endpoint_exactness_within_1e6_and_boundary_continuity() {
        let mut mixer = CrossfadeMixer::new(48_000, 2);
        let gain_out_db = -3.0f32;
        let gain_in_db = -2.0f32;
        let norm_a = db_to_linear(gain_out_db);
        let norm_b = db_to_linear(gain_in_db);
        mixer.set_immediate_norm_gains(gain_out_db, gain_in_db);

        let start_out = 512u64;
        let len_frames = 4096u64;
        let total = 5120usize;
        mixer.arm_plan(make_plan(1, start_out, len_frames, CurveLaw::EqualPower, gain_out_db, gain_in_db));
        mixer.set_immediate_norm_gains(gain_out_db, gain_in_db);

        let a0: Vec<f32> = (0..total)
            .map(|i| (2.0 * std::f32::consts::PI * 440.0 * i as f32 / 48_000.0).sin() * 0.4)
            .collect();
        let a1 = a0.clone();
        let b0: Vec<f32> = (0..total)
            .map(|i| (2.0 * std::f32::consts::PI * 554.37 * i as f32 / 48_000.0).sin() * 0.4)
            .collect();
        let b1 = b0.clone();
        let mut out0 = vec![0.0f32; total];
        let mut out1 = vec![0.0f32; total];

        let a_refs = [a0.as_slice(), a1.as_slice()];
        let b_refs = [b0.as_slice(), b1.as_slice()];
        let mut out_refs = [out0.as_mut_slice(), out1.as_mut_slice()];
        mixer.process_planar(&a_refs, &b_refs, &mut out_refs, 2, total);

        // At p = 0 (frame `start_out`): exact single Track A * norm_a.
        assert!((out0[start_out as usize] - a0[start_out as usize] * norm_a).abs() < 1e-6);
        // At p = 1 (frame `start_out + len_frames`): exact single Track B * norm_b.
        let end_idx = (start_out + len_frames) as usize;
        assert!((out0[end_idx] - b0[end_idx] * norm_b).abs() < 1e-6);

        // No step discontinuity across boundaries.
        for i in 1..total {
            let diff = (out0[i] - out0[i - 1]).abs();
            assert!(diff < 0.08, "Unexpected discontinuity {diff} at frame {i}");
        }
    }

    #[test]
    fn property_arbitrary_block_sizes_and_channels_1_to_16_match_single_frame_reference() {
        let block_sizes = [1usize, 7, 96, 255, 256, 512, 1023, 8192];
        let channel_counts = [1usize, 2, 6, 12, 16];

        for &ch in &channel_counts {
            let total = 10_000usize;
            let start_out = 777u64; // intentionally mid-block for every block size > 1
            let len_frames = 5_333u64;

            let mut a_planes = vec![vec![0.0f32; total]; ch];
            let mut b_planes = vec![vec![0.0f32; total]; ch];
            for c in 0..ch {
                for f in 0..total {
                    a_planes[c][f] = ((f as f32 * 0.013 + c as f32 * 0.3).sin()) * 0.35;
                    b_planes[c][f] = ((f as f32 * 0.021 + c as f32 * 0.5).cos()) * 0.35;
                }
            }

            // Reference: block size = 1.
            let mut ref_mixer = CrossfadeMixer::new(48_000, ch);
            ref_mixer.arm_plan(make_plan(1, start_out, len_frames, CurveLaw::EqualPower, 0.0, 0.0));
            let mut ref_out = vec![vec![0.0f32; total]; ch];
            for f in 0..total {
                let a_sl: Vec<&[f32]> = a_planes.iter().map(|p| &p[f..f + 1]).collect();
                let b_sl: Vec<&[f32]> = b_planes.iter().map(|p| &p[f..f + 1]).collect();
                let mut o_sl: Vec<&mut [f32]> = ref_out.iter_mut().map(|p| &mut p[f..f + 1]).collect();
                ref_mixer.process_planar(&a_sl, &b_sl, &mut o_sl, ch, 1);
            }

            for &bs in &block_sizes {
                let mut test_mixer = CrossfadeMixer::new(48_000, ch);
                test_mixer.arm_plan(make_plan(1, start_out, len_frames, CurveLaw::EqualPower, 0.0, 0.0));
                let mut test_out = vec![vec![0.0f32; total]; ch];
                let mut pos = 0usize;
                while pos < total {
                    let cur = (total - pos).min(bs);
                    let a_sl: Vec<&[f32]> = a_planes.iter().map(|p| &p[pos..pos + cur]).collect();
                    let b_sl: Vec<&[f32]> = b_planes.iter().map(|p| &p[pos..pos + cur]).collect();
                    let mut o_sl: Vec<&mut [f32]> =
                        test_out.iter_mut().map(|p| &mut p[pos..pos + cur]).collect();
                    test_mixer.process_planar(&a_sl, &b_sl, &mut o_sl, ch, cur);
                    pos += cur;
                }

                for c in 0..ch {
                    for f in 0..total {
                        assert!(
                            (test_out[c][f] - ref_out[c][f]).abs() < 1e-6,
                            "Mismatch ch={ch} block_size={bs} frame={f}"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn sanitizes_nan_inf_and_flushes_denormals() {
        let mut mixer = CrossfadeMixer::new(48_000, 2);
        let a0 = [f32::NAN, f32::INFINITY, f32::NEG_INFINITY, 1e-35_f32, 0.25];
        let a1 = [0.1, f32::NAN, -1e-38_f32, 0.0, -0.25];
        let b0 = [0.0; 5];
        let b1 = [0.0; 5];
        let mut o0 = [0.0; 5];
        let mut o1 = [0.0; 5];

        let a_refs = [&a0[..], &a1[..]];
        let b_refs = [&b0[..], &b1[..]];
        let mut o_refs = [&mut o0[..], &mut o1[..]];
        mixer.process_planar(&a_refs, &b_refs, &mut o_refs, 2, 5);

        assert!(o0.iter().all(|s| s.is_finite()));
        assert!(o1.iter().all(|s| s.is_finite()));
        assert_eq!(o0[0], 0.0);
        assert_eq!(o0[1], 0.0);
        assert_eq!(o0[2], 0.0);
        assert_eq!(o0[3], 0.0); // denormal flushed
        assert!((o0[4] - 0.25).abs() < 1e-6);
    }

    #[test]
    fn polls_triple_buffer_and_command_queue_cleanly() {
        let (mut writer, mut reader) = new_plan_triple_buffer();
        let cmd_q = SpscCommandQueue::<16>::new();
        let mut mixer = CrossfadeMixer::new(48_000, 2);

        writer.publish(make_plan(42, 0, 48_000, CurveLaw::EqualPower, 0.0, 0.0));
        mixer.poll_rt_inputs(&mut reader, &cmd_q);
        assert_eq!(mixer.state(), TransitionState::Armed);
    }
}
