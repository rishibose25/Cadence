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

use crate::crossfade::contracts::MAX_CROSSFADE_DURATION_MS;
use crate::crossfade::handoff::MAX_PLANAR_CHANNELS;

/// Default limiter threshold (-0.5 dBFS ≈ 0.94406). Signals below this level receive
/// exact unity gain (`1.0`) so endpoints (`p = 0`, `p = 1`) remain untouched within `1e-6`.
pub const DEFAULT_LIMITER_THRESHOLD: f32 = 0.944_060_9;

/// Default limiter ceiling (-0.1 dBFS ≈ 0.98855) preventing inter-sample/0 dBFS clipping.
pub const DEFAULT_LIMITER_CEILING: f32 = 0.988_553_1;

/// Zero-latency, channel-linked soft-knee safety limiter.
///
/// Computes the cross-channel peak per frame so all channels (`1..=16`) are attenuated
/// by the **exact same scalar gain**, preserving inter-channel spatial cues untouched.
#[derive(Debug, Clone, Copy)]
pub struct ChannelLinkedSoftLimiter {
    pub threshold: f32,
    pub ceiling: f32,
}

impl Default for ChannelLinkedSoftLimiter {
    fn default() -> Self {
        Self {
            threshold: DEFAULT_LIMITER_THRESHOLD,
            ceiling: DEFAULT_LIMITER_CEILING,
        }
    }
}

impl ChannelLinkedSoftLimiter {
    /// Computes the scalar gain for a frame whose cross-channel maximum absolute value is `peak`.
    #[inline]
    pub fn frame_gain(&self, peak: f32) -> f32 {
        if !peak.is_finite() || peak <= self.threshold {
            return 1.0;
        }
        let head = (self.ceiling - self.threshold).max(1e-4);
        let over = peak - self.threshold;
        let limited = self.threshold + head * (over / head).tanh();
        (limited / peak).clamp(0.0, 1.0)
    }
}

/// Preallocated, zero-allocation channel-linked lookahead peak limiter (`1..=16` channels).
///
/// Uses an internal preallocated planar delay buffer (`lookahead_frames`) and a circular
/// monotonic deque for O(1) sliding-window minimum gain calculation, followed by smooth
/// release so transient peaks never overshoot `ceiling` and spatial balance is preserved.
pub struct LookaheadLimiter {
    channels: usize,
    lookahead_frames: usize,
    delay_planes: Vec<f32>,
    write_pos: usize,
    frame_counter: u64,
    /// Circular monotonic deque storing `(frame_idx, required_gain)`.
    deque: Vec<(u64, f32)>,
    dq_head: usize,
    dq_len: usize,
    envelope_gain: f32,
    release_coeff: f32,
    soft_knee: ChannelLinkedSoftLimiter,
    enabled: bool,
}

impl LookaheadLimiter {
    pub fn new(
        channels: usize,
        sample_rate_hz: u32,
        lookahead_frames: usize,
        release_ms: f32,
    ) -> Self {
        let ch = channels.clamp(1, MAX_PLANAR_CHANNELS);
        let la = lookahead_frames.clamp(1, 512);
        let sr = sample_rate_hz.max(8_000) as f32;
        let rel_samples = (sr * (release_ms.max(5.0) * 0.001)).max(1.0);
        let release_coeff = (-1.0_f32 / rel_samples).exp();
        let _ = MAX_CROSSFADE_DURATION_MS;

        Self {
            channels: ch,
            lookahead_frames: la,
            delay_planes: vec![0.0; ch * la],
            write_pos: 0,
            frame_counter: 0,
            deque: vec![(0, 1.0); la + 2],
            dq_head: 0,
            dq_len: 0,
            envelope_gain: 1.0,
            release_coeff,
            soft_knee: ChannelLinkedSoftLimiter::default(),
            enabled: true,
        }
    }

    pub fn set_enabled(&mut self, enabled: bool) {
        self.enabled = enabled;
    }

    pub fn latency_frames(&self) -> usize {
        if self.enabled {
            self.lookahead_frames
        } else {
            0
        }
    }

    pub fn reset(&mut self) {
        self.delay_planes.fill(0.0);
        self.write_pos = 0;
        self.frame_counter = 0;
        self.dq_head = 0;
        self.dq_len = 0;
        self.envelope_gain = 1.0;
    }

    /// Processes planar channels in-place with zero heap allocations.
    pub fn process_planar(&mut self, planes: &mut [&mut [f32]], frames: usize) {
        if !self.enabled || frames == 0 || planes.is_empty() {
            return;
        }
        let active_ch = self.channels.min(planes.len());
        let mut usable = frames;
        for p in planes.iter().take(active_ch) {
            usable = usable.min(p.len());
        }
        if usable == 0 {
            return;
        }

        let la = self.lookahead_frames;
        let dq_cap = self.deque.len();

        for f in 0..usable {
            // 1. Cross-channel peak of incoming frame `f`.
            let mut in_peak = 0.0f32;
            for plane in planes.iter().take(active_ch) {
                if let Some(&s) = plane.get(f) {
                    if s.is_finite() {
                        in_peak = in_peak.max(s.abs());
                    }
                }
            }

            let req_gain = if in_peak > self.soft_knee.ceiling {
                (self.soft_knee.ceiling / in_peak).clamp(0.0, 1.0)
            } else {
                self.soft_knee.frame_gain(in_peak)
            };

            // 2. Push `(frame_counter, req_gain)` into circular monotonic min-deque.
            let expire_before = self.frame_counter.saturating_sub((la as u64).saturating_sub(1));
            while self.dq_len > 0 {
                let front_idx = self.dq_head % dq_cap;
                let front_frame = self.deque.get(front_idx).map(|x| x.0).unwrap_or(u64::MAX);
                if front_frame < expire_before {
                    self.dq_head = (self.dq_head + 1) % dq_cap;
                    self.dq_len -= 1;
                } else {
                    break;
                }
            }
            while self.dq_len > 0 {
                let back_idx = (self.dq_head + self.dq_len - 1) % dq_cap;
                let back_gain = self.deque.get(back_idx).map(|x| x.1).unwrap_or(1.0);
                if back_gain >= req_gain {
                    self.dq_len -= 1;
                } else {
                    break;
                }
            }
            if self.dq_len < dq_cap {
                let push_idx = (self.dq_head + self.dq_len) % dq_cap;
                if let Some(slot) = self.deque.get_mut(push_idx) {
                    *slot = (self.frame_counter, req_gain);
                    self.dq_len += 1;
                }
            }

            let window_min_gain = self
                .deque
                .get(self.dq_head % dq_cap)
                .map(|x| x.1)
                .unwrap_or(1.0);

            // Fast attack to window minimum, smooth release back toward 1.0.
            if window_min_gain < self.envelope_gain {
                self.envelope_gain = window_min_gain;
            } else {
                self.envelope_gain =
                    window_min_gain + self.release_coeff * (self.envelope_gain - window_min_gain);
            }
            let gain = self.envelope_gain.clamp(0.0, 1.0);

            // 3. Swap each channel through its preallocated delay ring and apply linked gain.
            for (ch_idx, plane) in planes.iter_mut().enumerate().take(active_ch) {
                if let Some(sample_mut) = plane.get_mut(f) {
                    let x = if sample_mut.is_finite() {
                        *sample_mut
                    } else {
                        0.0
                    };
                    let ring_slot = ch_idx * la + self.write_pos;
                    if let Some(delay_slot) = self.delay_planes.get_mut(ring_slot) {
                        let delayed = *delay_slot;
                        *delay_slot = x;
                        *sample_mut = delayed * gain;
                    }
                }
            }

            self.write_pos = (self.write_pos + 1) % la;
            self.frame_counter = self.frame_counter.saturating_add(1);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn soft_limiter_is_unity_below_threshold_and_bounds_correlated_peaks() {
        let lim = ChannelLinkedSoftLimiter::default();
        assert_eq!(lim.frame_gain(0.5), 1.0);
        assert_eq!(lim.frame_gain(0.9), 1.0);

        let g_hot = lim.frame_gain(1.414_213_5);
        assert!(g_hot * 1.414_213_5 <= lim.ceiling);
        assert!(g_hot > 0.0);
    }

    #[test]
    fn lookahead_limiter_prevents_overshoot_and_preserves_channel_ratio() {
        let mut lim = LookaheadLimiter::new(4, 48_000, 64, 40.0);
        let mut c0 = vec![0.2f32; 256];
        let mut c1 = vec![0.1f32; 256];
        let mut c2 = vec![0.05f32; 256];
        let mut c3 = vec![0.0f32; 256];
        // Inject correlated +3 dB burst at frame 100
        for i in 100..140 {
            c0[i] = 1.414;
            c1[i] = 0.707;
            c2[i] = 0.3535;
        }
        let mut refs = [
            c0.as_mut_slice(),
            c1.as_mut_slice(),
            c2.as_mut_slice(),
            c3.as_mut_slice(),
        ];
        lim.process_planar(&mut refs, 256);

        for i in 64..256 {
            assert!(c0[i].abs() <= DEFAULT_LIMITER_CEILING + 1e-5);
            assert!(c1[i].abs() <= DEFAULT_LIMITER_CEILING + 1e-5);
            if c0[i].abs() > 1e-4 {
                assert!(((c1[i] / c0[i]) - 0.5).abs() < 1e-5);
                assert!(((c2[i] / c0[i]) - 0.25).abs() < 1e-5);
            }
        }
    }
}
