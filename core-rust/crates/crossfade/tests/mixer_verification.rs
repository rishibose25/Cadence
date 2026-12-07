//! Automated acceptance and property tests for `cadence_crossfade` Deliverable 1:
//! - Equal-power identity `g_out^2 + g_in^2 = 1` within `1e-6` at every sample
//! - Uncorrelated noise power constancy within +/-0.1 dB across the overlap
//! - Gain evaluator error bounds (Phasor vs LUT vs BlockRamp)
//! - Endpoint exactness at p=0 and p=1 within `1e-6` + boundary continuity
//! - Compromise -4.5 dB law & EqualGain coherent sum
//! - Loudness normalization + multi-channel linked limiter (no > 0 dBFS, ILD preserved)
//! - Silence trimming at -60 dBFS
//! - State machine lifecycle, pause-freeze, abort, fast skip (300..=800 ms),
//!   incoming underrun degradation, premature outgoing EOF
//! - Wait-free PlanTripleBuffer hand-off & TransitionHints JSON validation
//! - Property tests for block sizes 1..=8192, channel counts 1..=16, mid-block edges,
//!   and endpoint spatial cue preservation.

use cadence_crossfade::{
    compute_loudness_gain_db, db_to_linear_f32, detect_silence_trim_frames, eval_curve_exact_f64,
    BlockRampGainEvaluator, ControlCommand, CrossfadeMixer, CrossfadeSettings, CurveLaw,
    IncomingSlice, LfePolicy, LimiterConfig, LimiterMode, LowBandPolicy, LutGainEvaluator,
    MixLimiter, MixerConfig, PhasorGainEvaluator, PlanarView, PlanarViewMut, PlanTripleBuffer,
    PlannedBy, TempoRampPlan, TransitionHints, TransitionPlan, TransitionState,
};
use proptest::prelude::*;

/// Deterministic xorshift64* PRNG producing uniform noise in `[-amp, +amp]`.
fn make_white_noise(seed: u64, len: usize, amp: f32) -> Vec<f32> {
    let mut state = seed.max(1);
    let mut out = Vec::with_capacity(len);
    for _ in 0..len {
        state ^= state >> 12;
        state ^= state << 25;
        state ^= state >> 27;
        let v = state.wrapping_mul(0x2545_F491_4F6C_DD1D);
        // Map top 24 bits to [-1.0, +1.0]
        let unit = ((v >> 40) as f32) / ((1u32 << 24) as f32) * 2.0 - 1.0;
        out.push(unit * amp);
    }
    out
}

#[test]
fn equal_power_identity_holds_within_1e_6_at_every_sample_3s_and_12s() {
    for &len_frames in &[144_000_u64, 576_000_u64] {
        let mut phasor = PhasorGainEvaluator::new(CurveLaw::EqualPower, len_frames);
        let mut max_power_err = 0.0_f64;
        let mut max_curve_err = 0.0_f64;

        for k in 0..len_frames {
            let pair = phasor.next_pair();
            let p = (k as f64) / ((len_frames - 1) as f64);
            let (ref_out, ref_in) = eval_curve_exact_f64(CurveLaw::EqualPower, p);

            let power = f64::from(pair.out) * f64::from(pair.out)
                + f64::from(pair.in_) * f64::from(pair.in_);
            max_power_err = max_power_err.max((power - 1.0).abs());
            max_curve_err = max_curve_err
                .max((f64::from(pair.out) - ref_out).abs())
                .max((f64::from(pair.in_) - ref_in).abs());

            if k == 0 {
                assert_eq!(pair.out, 1.0);
                assert_eq!(pair.in_, 0.0);
            } else if k == len_frames - 1 {
                assert_eq!(pair.out, 0.0);
                assert_eq!(pair.in_, 1.0);
            }
        }

        assert!(
            max_power_err < 1e-6,
            "EqualPower g_out^2 + g_in^2 drifted by {max_power_err:e} over {len_frames} frames"
        );
        assert!(
            max_curve_err < 1e-6,
            "Phasor curve error {max_curve_err:e} exceeded 1e-6 over {len_frames} frames"
        );
    }
}

#[test]
fn gain_evaluators_error_bounds_comparison() {
    let len_frames = 144_000_u64; // 3 s @ 48 kHz
    let lut = LutGainEvaluator::new();
    let mut phasor = PhasorGainEvaluator::new(CurveLaw::EqualPower, len_frames);

    let mut max_phasor_err = 0.0_f64;
    let mut max_lut_err = 0.0_f64;
    let mut max_lut_power_err = 0.0_f64;

    for k in 0..len_frames {
        let p = (k as f64) / ((len_frames - 1) as f64);
        let (ref_out, ref_in) = eval_curve_exact_f64(CurveLaw::EqualPower, p);

        let gp = phasor.next_pair();
        max_phasor_err = max_phasor_err
            .max((f64::from(gp.out) - ref_out).abs())
            .max((f64::from(gp.in_) - ref_in).abs());

        let gl = lut.eval(CurveLaw::EqualPower, p);
        max_lut_err = max_lut_err
            .max((f64::from(gl.out) - ref_out).abs())
            .max((f64::from(gl.in_) - ref_in).abs());
        let lut_pow =
            f64::from(gl.out) * f64::from(gl.out) + f64::from(gl.in_) * f64::from(gl.in_);
        max_lut_power_err = max_lut_power_err.max((lut_pow - 1.0).abs());
    }

    assert!(max_phasor_err < 2e-7, "phasor err={max_phasor_err:e}");
    assert!(max_lut_err < 2e-7, "lut err={max_lut_err:e}");
    assert!(max_lut_power_err < 1e-6, "lut power err={max_lut_power_err:e}");

    // Verify BlockRamp exceeds 1e-6 on a 512-frame block for a 3 s fade (why it was rejected).
    let block_size = 512usize;
    let mut block_ramp =
        BlockRampGainEvaluator::for_block(CurveLaw::EqualPower, 72_000, block_size, len_frames);
    let mut max_block_err = 0.0_f64;
    for i in 0..block_size {
        let g = block_ramp.next_pair();
        let p = ((72_000 + i as u64) as f64) / ((len_frames - 1) as f64);
        let (ref_out, ref_in) = eval_curve_exact_f64(CurveLaw::EqualPower, p);
        max_block_err = max_block_err
            .max((f64::from(g.out) - ref_out).abs())
            .max((f64::from(g.in_) - ref_in).abs());
    }
    assert!(
        max_block_err > 1e-6,
        "expected BlockRamp(512) error > 1e-6, got {max_block_err:e}"
    );
}

#[test]
fn curve_laws_equal_gain_and_compromise_45_db_center() {
    let (eg_o, eg_i) = eval_curve_exact_f64(CurveLaw::EqualGain, 0.5);
    assert!((eg_o - 0.5).abs() < 1e-12);
    assert!((eg_i - 0.5).abs() < 1e-12);
    assert!(((eg_o + eg_i) - 1.0).abs() < 1e-12);

    let (c_o, c_i) = eval_curve_exact_f64(CurveLaw::Compromise45Db, 0.5);
    let center_db = 20.0 * c_o.log10();
    assert!((c_o - c_i).abs() < 1e-12);
    assert!(
        (center_db - (-4.515_449_9)).abs() < 1e-4,
        "expected ~-4.515 dB center, got {center_db}"
    );
}

#[test]
fn uncorrelated_noise_power_is_constant_within_0_1_db_across_overlap() {
    let sr = 48_000_u32;
    let fade_frames = 48_000_usize * 4; // 4 s overlap
    let block_size = 512_usize;

    // Two uncorrelated zero-mean noise streams scaled well below limiter threshold.
    let amp = 0.25_f32;
    let a_l = make_white_noise(0x1111_2222_3333_4444, fade_frames, amp);
    let a_r = make_white_noise(0x5555_6666_7777_8888, fade_frames, amp);
    let b_l = make_white_noise(0x9999_AAAA_BBBB_CCCC, fade_frames, amp);
    let b_r = make_white_noise(0xDDDD_EEEE_FFFF_1234, fade_frames, amp);

    // Measure average power of A alone as baseline reference (across 4096-sample windows).
    let ref_power: f64 = a_l
        .iter()
        .zip(a_r.iter())
        .map(|(&l, &r)| 0.5 * (f64::from(l) * f64::from(l) + f64::from(r) * f64::from(r)))
        .sum::<f64>()
        / (fade_frames as f64);

    let mut mixer = CrossfadeMixer::new(MixerConfig::new(sr, 2).expect("valid config"))
        .expect("mixer init");
    mixer.arm_plan(TransitionPlan {
        plan_id: 1,
        start_frame_out: 0,
        start_frame_in: 0,
        len_frames: fade_frames as u64,
        curve: CurveLaw::EqualPower,
        low_policy: LowBandPolicy::FullBand,
        tempo_ramp: None,
        gain_out_db: 0.0,
        gain_in_db: 0.0,
        planned_by: PlannedBy::Default,
        skip_crossfade: false,
    });

    let mut out_l = vec![0.0_f32; fade_frames];
    let mut out_r = vec![0.0_f32; fade_frames];

    let mut pos = 0;
    while pos < fade_frames {
        let n = (fade_frames - pos).min(block_size);
        let a_planes = [&a_l[pos..pos + n], &a_r[pos..pos + n]];
        let b_planes = [&b_l[pos..pos + n], &b_r[pos..pos + n]];
        let mut o_l = vec![0.0_f32; n];
        let mut o_r = vec![0.0_f32; n];
        let mut o_planes: [&mut [f32]; 2] = [&mut o_l[..], &mut o_r[..]];

        let res = mixer
            .process_planar(
                PlanarView::new(&a_planes).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_planes).expect("b"),
                    available_frames: n,
                }),
                &mut PlanarViewMut::new(&mut o_planes).expect("o"),
                None,
            )
            .expect("process");
        assert_eq!(res.frames_processed, n);
        out_l[pos..pos + n].copy_from_slice(&o_l);
        out_r[pos..pos + n].copy_from_slice(&o_r);
        pos += n;
    }

    assert_eq!(mixer.state(), TransitionState::Completed);

    // Check RMS power in 8 equal 0.5-second windows (24,000 stereo frames = 48,000 samples each)
    // to keep statistical variance tiny while testing across the full fade trajectory.
    let win = 24_000_usize;
    for w in 0..(fade_frames / win) {
        let start = w * win;
        let end = start + win;
        let win_power: f64 = out_l[start..end]
            .iter()
            .zip(out_r[start..end].iter())
            .map(|(&l, &r)| 0.5 * (f64::from(l) * f64::from(l) + f64::from(r) * f64::from(r)))
            .sum::<f64>()
            / (win as f64);
        let delta_db = 10.0 * (win_power / ref_power).log10();
        assert!(
            delta_db.abs() <= 0.1,
            "window {w} deviated by {delta_db:+.4} dB (limit +/-0.1 dB)"
        );
    }
}

#[test]
fn endpoint_exactness_and_boundary_continuity_no_click() {
    let sr = 48_000_u32;
    let pre_frames = 1_000_usize;
    let fade_frames = 144_000_usize; // 3 s
    let post_frames = 1_000_usize;
    let total = pre_frames + fade_frames + post_frames;

    // Smooth 440 Hz and 660 Hz sine tones below limiter threshold.
    let mut a = vec![0.0_f32; total];
    let mut b = vec![0.0_f32; total];
    for i in 0..total {
        let t = (i as f64) / f64::from(sr);
        a[i] = 0.4 * (2.0 * std::f64::consts::PI * 440.0 * t).sin() as f32;
        b[i] = 0.4 * (2.0 * std::f64::consts::PI * 660.0 * t).sin() as f32;
    }

    let gain_out_db = -2.5_f32;
    let gain_in_db = -1.5_f32;
    let norm_out = db_to_linear_f32(gain_out_db);
    let norm_in = db_to_linear_f32(gain_in_db);

    let mut mixer =
        CrossfadeMixer::new(MixerConfig::new(sr, 1).expect("mono")).expect("mixer init");
    mixer.set_outgoing_loudness_db(gain_out_db, true);
    mixer.arm_plan(TransitionPlan {
        plan_id: 42,
        start_frame_out: pre_frames as u64,
        start_frame_in: 0,
        len_frames: fade_frames as u64,
        curve: CurveLaw::EqualPower,
        low_policy: LowBandPolicy::FullBand,
        tempo_ramp: None,
        gain_out_db,
        gain_in_db,
        planned_by: PlannedBy::Hints,
        skip_crossfade: false,
    });

    let mut output = vec![0.0_f32; total];
    let mut pos = 0;
    let block = 384; // deliberately does not divide pre_frames or fade_frames -> mid-block edges!
    while pos < total {
        let n = (total - pos).min(block);
        let a_p = [&a[pos..pos + n]];
        let b_p = [&b[pos..pos + n]];
        let mut o_buf = vec![0.0_f32; n];
        let mut o_p: [&mut [f32]; 1] = [&mut o_buf[..]];
        mixer
            .process_planar(
                PlanarView::new(&a_p).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_p).expect("b"),
                    available_frames: n,
                }),
                &mut PlanarViewMut::new(&mut o_p).expect("o"),
                None,
            )
            .expect("process");
        output[pos..pos + n].copy_from_slice(&o_buf);
        pos += n;
    }

    // Exact endpoint at p = 0 (index = pre_frames)
    let err_p0 = (output[pre_frames] - a[pre_frames] * norm_out).abs();
    assert!(err_p0 < 1e-6, "p=0 endpoint error {err_p0:e} >= 1e-6");

    // Exact endpoint at p = 1 (index = pre_frames + fade_frames - 1)
    let end_idx = pre_frames + fade_frames - 1;
    let err_p1 = (output[end_idx] - b[end_idx] * norm_in).abs();
    assert!(err_p1 < 1e-6, "p=1 endpoint error {err_p1:e} >= 1e-6");

    // Boundary continuity: max natural 1-sample slope of a 660 Hz, 0.4 amp sine is
    // 0.4 * 2*pi*660/48000 ~= 0.0346. Verify no discontinuity exceeds 0.04 at either edge.
    let jump_start = (output[pre_frames] - output[pre_frames - 1]).abs();
    let jump_end = (output[end_idx + 1] - output[end_idx]).abs();
    assert!(jump_start < 0.04, "click at fade start: jump={jump_start}");
    assert!(jump_end < 0.04, "click at fade end: jump={jump_end}");
}

#[test]
fn correlated_sum_is_limited_below_0_dbfs_while_preserving_spatial_ild() {
    let sr = 48_000_u32;
    let n = 512_usize;

    // 7.1.4 (12 channels) with distinct spatial level ratios per channel.
    // Two identical hot signals summing in EqualPower reach 0.85 * sqrt(2) ~= +1.6 dBFS.
    let ratios: [f32; 12] = [1.0, 0.75, 0.5, 0.25, 0.9, 0.6, 0.4, 0.8, 0.3, 0.7, 0.55, 0.45];
    let planes_vec: Vec<Vec<f32>> = ratios.iter().map(|&r| vec![0.85 * r; n]).collect();

    for mode in [
        LimiterMode::SoftZeroLatency,
        LimiterMode::Lookahead { frames: 64 },
    ] {
        let mut work = planes_vec.clone();
        let mut limiter = MixLimiter::new(
            sr,
            LimiterConfig {
                enabled: true,
                mode,
                threshold_db: -1.0,
                ceiling_db: -0.1,
                release_ms: 60.0,
            },
        );
        // Simulate +3 dB correlated crossfade sum (> 0 dBFS)
        for ch in &mut work {
            for s in ch.iter_mut() {
                *s *= std::f32::consts::SQRT_2;
            }
        }
        let mut refs: Vec<&mut [f32]> = work.iter_mut().map(|v| v.as_mut_slice()).collect();
        let bad = limiter.process_planar(&mut refs, n);
        assert_eq!(bad, 0);

        let ceiling_lin = db_to_linear_f32(-0.1);
        let check_from = limiter.latency_frames();
        for t in check_from..n {
            let ch0 = work[0][t];
            assert!(
                ch0.abs() <= ceiling_lin + 1e-5,
                "limiter mode {mode:?} exceeded ceiling: {ch0} > {ceiling_lin}"
            );
            // Verify inter-channel ILD ratio ch[c] / ch[0] == ratios[c] / ratios[0] exactly!
            for (c, &expected_ratio) in ratios.iter().enumerate() {
                let actual_ratio = work[c][t] / ch0;
                assert!(
                    (actual_ratio - expected_ratio).abs() < 1e-5,
                    "spatial ILD distorted on ch {c}: actual={actual_ratio}, expected={expected_ratio}"
                );
            }
        }
    }
}

#[test]
fn silence_trimming_and_loudness_matching_work_as_specified() {
    let mut ch0 = vec![0.0_f32; 1_000];
    let mut ch1 = vec![0.0_f32; 1_000];
    // Below -60 dBFS (0.001) noise floor at edges
    for s in ch0.iter_mut().take(120) {
        *s = 0.0005;
    }
    // Active audio starts at frame 120 on ch1 and ends at frame 849 on ch0
    for s in ch1.iter_mut().take(800).skip(120) {
        *s = 0.05;
    }
    for s in ch0.iter_mut().take(850).skip(200) {
        *s = -0.2;
    }
    let trim = detect_silence_trim_frames(&[&ch0, &ch1], -60.0);
    assert_eq!(trim.lead_in_frames, 120);
    assert_eq!(trim.lead_out_frames, 150);
    assert_eq!(trim.total_frames, 1_000);

    // Track at -18 LUFS, true peak -2 dBTP -> target -14 LUFS needs +4 dB,
    // capped to +1 dB by -1 dBTP true-peak ceiling!
    let gain = compute_loudness_gain_db(-18.0, -2.0, -14.0, -1.0);
    assert!((gain - 1.0).abs() < 1e-6);

    // Hot track at -8 LUFS, true peak -0.2 dBTP -> target -14 LUFS needs -6 dB.
    let gain_hot = compute_loudness_gain_db(-8.0, -0.2, -14.0, -1.0);
    assert!((gain_hot - (-6.0)).abs() < 1e-6);
}

#[test]
fn state_machine_pause_skip_abort_underrun_and_premature_eof() {
    let sr = 48_000_u32;
    let (mut pub_ep, mut sub_ep) = PlanTripleBuffer::split();
    let mut mixer = CrossfadeMixer::new(MixerConfig::new(sr, 2).expect("stereo")).expect("init");

    let plan = TransitionPlan {
        plan_id: 7,
        start_frame_out: 100,
        start_frame_in: 50,
        len_frames: 4_800,
        curve: CurveLaw::EqualPower,
        low_policy: LowBandPolicy::BassSwap {
            crossover_hz: 150.0,
            swap_frame: 2_400,
            swap_len_frames: 2_400,
            mono_below_crossover: true,
            lfe_policy: LfePolicy::FollowLowBand,
        },
        tempo_ramp: Some(TempoRampPlan {
            start_ratio: 1.0,
            end_ratio: 1.02,
            max_deviation_ratio: 0.06,
        }),
        gain_out_db: -1.0,
        gain_in_db: -1.0,
        planned_by: PlannedBy::Hints,
        skip_crossfade: false,
    };

    // Wait-free triple-buffer handoff preserves all fields losslessly.
    pub_ep.publish_plan(plan);
    mixer.sync_from_consumer(&mut sub_ep);
    assert_eq!(mixer.state(), TransitionState::Armed);
    assert_eq!(mixer.active_plan(), plan);

    let a_l = vec![0.3_f32; 512];
    let a_r = vec![0.3_f32; 512];
    let b_l = vec![0.25_f32; 512];
    let b_r = vec![0.25_f32; 512];
    let mut o_l = vec![0.0_f32; 512];
    let mut o_r = vec![0.0_f32; 512];

    // Enter Fading mid-block at frame 100
    let res = {
        let a_p = [&a_l[..], &a_r[..]];
        let b_p = [&b_l[..], &b_r[..]];
        let mut o_p: [&mut [f32]; 2] = [&mut o_l[..], &mut o_r[..]];
        mixer
            .process_planar(
                PlanarView::new(&a_p).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_p).expect("b"),
                    available_frames: 512,
                }),
                &mut PlanarViewMut::new(&mut o_p).expect("o"),
                Some(&sub_ep),
            )
            .expect("process")
    };
    assert!(res.fade_started_in_block);
    assert_eq!(res.state, TransitionState::Fading);

    // Pause during fade: ramps down over 10 ms (480 frames) and freezes progress.
    pub_ep.send_command(ControlCommand::Pause);
    mixer.sync_from_consumer(&mut sub_ep);
    let frozen_progress = mixer.fade_progress_f64();
    for _ in 0..2 {
        let a_p = [&a_l[..], &a_r[..]];
        let b_p = [&b_l[..], &b_r[..]];
        let mut o_p: [&mut [f32]; 2] = [&mut o_l[..], &mut o_r[..]];
        mixer
            .process_planar(
                PlanarView::new(&a_p).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_p).expect("b"),
                    available_frames: 512,
                }),
                &mut PlanarViewMut::new(&mut o_p).expect("o"),
                Some(&sub_ep),
            )
            .expect("pause block");
    }
    assert!((mixer.fade_progress_f64() - frozen_progress).abs() < 1e-9);
    assert_eq!(o_l[511], 0.0, "paused output must settle at exact silence");

    // Resume and trigger FastSkip (400 ms)
    pub_ep.send_command(ControlCommand::Resume);
    mixer.sync_from_consumer(&mut sub_ep);
    pub_ep.send_command(ControlCommand::FastSkip { duration_ms: 400 });
    mixer.sync_from_consumer(&mut sub_ep);
    assert_eq!(mixer.state(), TransitionState::Fading);
    assert_eq!(mixer.active_plan().len_frames, 19_200);

    // Incoming decoder underrun during fade degrades smoothly & increments counter.
    let underrun_res = {
        let a_p = [&a_l[..], &a_r[..]];
        let b_p = [&b_l[..], &b_r[..]];
        let mut o_p: [&mut [f32]; 2] = [&mut o_l[..], &mut o_r[..]];
        mixer
            .process_planar(
                PlanarView::new(&a_p).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_p).expect("b"),
                    available_frames: 128,
                }),
                &mut PlanarViewMut::new(&mut o_p).expect("o"),
                Some(&sub_ep),
            )
            .expect("underrun block")
    };
    assert!(underrun_res.incoming_underrun_detected);
    assert_eq!(pub_ep.telemetry().incoming_underruns, 1);

    // Premature outgoing EOF notification records once and stays finite.
    mixer.notify_outgoing_eof(200);
    {
        let a_p = [&a_l[..], &a_r[..]];
        let b_p = [&b_l[..], &b_r[..]];
        let mut o_p: [&mut [f32]; 2] = [&mut o_l[..], &mut o_r[..]];
        mixer
            .process_planar(
                PlanarView::new(&a_p).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_p).expect("b"),
                    available_frames: 512,
                }),
                &mut PlanarViewMut::new(&mut o_p).expect("o"),
                Some(&sub_ep),
            )
            .expect("eof block");
    }
    assert_eq!(pub_ep.telemetry().premature_outgoing_eofs, 1);

    // Abort ramps smoothly to 0 and reaches Aborted state.
    pub_ep.send_command(ControlCommand::Abort);
    mixer.sync_from_consumer(&mut sub_ep);
    for _ in 0..2 {
        let a_p = [&a_l[..], &a_r[..]];
        let mut o_p: [&mut [f32]; 2] = [&mut o_l[..], &mut o_r[..]];
        mixer
            .process_planar(
                PlanarView::new(&a_p).expect("a"),
                None,
                &mut PlanarViewMut::new(&mut o_p).expect("o"),
                Some(&sub_ep),
            )
            .expect("abort block");
    }
    assert_eq!(mixer.state(), TransitionState::Aborted);
    assert_eq!(pub_ep.telemetry().state, TransitionState::Aborted);
}

#[test]
fn transition_hints_json_contract_round_trips_and_validates() {
    let raw = r#"{
        "schema_version": 1,
        "content_id": "track:cadence:001",
        "sample_rate": 48000,
        "duration_s": 214.5,
        "loudness": { "integrated_lufs": -11.4, "true_peak_dbtp": -0.6 },
        "trim": { "lead_in_s": 0.12, "lead_out_s": 1.35 },
        "tempo": {
            "head": { "bpm": 122.0, "confidence": 0.89, "candidates": [{"bpm": 122.0, "confidence": 0.89}, {"bpm": 61.0, "confidence": 0.35}] },
            "tail": { "bpm": 122.1, "confidence": 0.84, "candidates": [{"bpm": 122.1, "confidence": 0.84}] }
        },
        "beats": { "beats_per_bar": 4, "head_downbeats_s": [0.48, 2.45, 4.42], "tail_downbeats_s": [205.2, 207.16, 209.13] },
        "energy": { "hop_s": 0.5, "head_rms_db": [-28.0, -20.5, -15.2], "tail_rms_db": [-14.0, -18.5, -26.0] },
        "bass": { "low_band_energy_ratio": 0.42, "kick_dominant": true },
        "intro": { "end_s": 12.0, "kind": "instrumental" },
        "outro": { "start_s": 198.0, "kind": "fade" },
        "analysis": { "version": "1.0.0", "method": "librosa_onset_plp+pyloudnorm", "overall_confidence": 0.86 }
    }"#;

    let hints = TransitionHints::from_json_str(raw).expect("valid v1 hints");
    assert_eq!(hints.schema_version, 1);
    assert_eq!(hints.trim.threshold_dbfs, -60.0);
    assert!(!hints.is_continuous_mix);

    // Reject unknown schema version
    let bad = raw.replace("\"schema_version\": 1", "\"schema_version\": 2");
    assert!(TransitionHints::from_json_str(&bad).is_err());

    // Short track fallback shrinks cleanly
    let short_plan = TransitionPlan::default_fallback(
        99,
        48_000,
        48_000 * 5,
        48_000 * 5,
        0,
        0,
        CrossfadeSettings {
            duration_s: 10.0,
            ..CrossfadeSettings::default()
        },
        0.0,
        0.0,
    );
    assert!(!short_plan.skip_crossfade);
    assert_eq!(short_plan.len_frames, 48_000 * 2); // shrunk to 40% of 5 s = 2 s
}

#[test]
fn nan_inf_and_denormals_never_propagate_to_output() {
    let mut mixer =
        CrossfadeMixer::new(MixerConfig::new(48_000, 2).expect("stereo")).expect("init");
    let a_l = [f32::NAN, f32::INFINITY, f32::NEG_INFINITY, 1e-38_f32, 0.25];
    let a_r = [0.25, f32::NAN, 1e-40_f32, -0.25, f32::INFINITY];
    let mut o_l = [0.0_f32; 5];
    let mut o_r = [0.0_f32; 5];
    let a_p = [&a_l[..], &a_r[..]];
    let mut o_p: [&mut [f32]; 2] = [&mut o_l[..], &mut o_r[..]];

    let res = mixer
        .process_planar(
            PlanarView::new(&a_p).expect("a"),
            None,
            &mut PlanarViewMut::new(&mut o_p).expect("o"),
            None,
        )
        .expect("process");
    assert_eq!(res.non_finite_sanitized, 5);
    for &s in o_l.iter().chain(o_r.iter()) {
        assert!(s.is_finite(), "non-finite sample leaked: {s}");
    }
    assert_eq!(o_l[3], 0.0, "denormal must flush to 0.0");
    assert_eq!(o_r[2], 0.0, "denormal must flush to 0.0");
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(32))]

    #[test]
    fn prop_any_block_size_1_to_8192_any_channels_1_to_16_mid_block_edges_and_endpoint_exactness(
        channels in 1usize..=16,
        block_size in 1usize..=8_192,
        start_offset in 0usize..=257,
        fade_len in 2usize..=1_024,
        tail_frames in 0usize..=129,
        gain_out_db in -6.0_f32..=0.0_f32,
        gain_in_db in -6.0_f32..=0.0_f32,
    ) {
        let total_frames = start_offset + fade_len + tail_frames;
        let norm_out = db_to_linear_f32(gain_out_db);
        let norm_in = db_to_linear_f32(gain_in_db);

        // Distinct per-channel spatial signatures kept well below -1 dBFS limiter threshold.
        let a_data: Vec<Vec<f32>> = (0..channels)
            .map(|ch| {
                let ch_scale = 0.25 + 0.02 * (ch as f32);
                (0..total_frames)
                    .map(|t| ch_scale * (((t + ch * 7) as f32) * 0.03).sin())
                    .collect()
            })
            .collect();
        let b_data: Vec<Vec<f32>> = (0..channels)
            .map(|ch| {
                let ch_scale = 0.20 + 0.02 * (ch as f32);
                (0..total_frames)
                    .map(|t| ch_scale * (((t + ch * 13) as f32) * 0.05).cos())
                    .collect()
            })
            .collect();

        let mut mixer = CrossfadeMixer::new(
            MixerConfig::new(48_000, channels).expect("valid config")
        ).expect("mixer init");
        mixer.set_outgoing_loudness_db(gain_out_db, true);
        mixer.arm_plan(TransitionPlan {
            plan_id: 1,
            start_frame_out: start_offset as u64,
            start_frame_in: 0,
            len_frames: fade_len as u64,
            curve: CurveLaw::EqualPower,
            low_policy: LowBandPolicy::FullBand,
            tempo_ramp: None,
            gain_out_db,
            gain_in_db,
            planned_by: PlannedBy::Default,
            skip_crossfade: false,
        });

        let mut out_full: Vec<Vec<f32>> = (0..channels).map(|_| vec![0.0_f32; total_frames]).collect();
        let mut pos = 0;
        while pos < total_frames {
            let n = (total_frames - pos).min(block_size);
            let a_slices: Vec<&[f32]> = a_data.iter().map(|v| &v[pos..pos + n]).collect();
            let b_slices: Vec<&[f32]> = b_data.iter().map(|v| &v[pos..pos + n]).collect();
            let mut o_vecs: Vec<Vec<f32>> = (0..channels).map(|_| vec![0.0_f32; n]).collect();
            let mut o_slices: Vec<&mut [f32]> = o_vecs.iter_mut().map(|v| v.as_mut_slice()).collect();

            let res = mixer.process_planar(
                PlanarView::new(&a_slices).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_slices).expect("b"),
                    available_frames: n,
                }),
                &mut PlanarViewMut::new(&mut o_slices).expect("o"),
                None,
            ).expect("process");
            prop_assert_eq!(res.frames_processed, n);

            for ch in 0..channels {
                out_full[ch][pos..pos + n].copy_from_slice(&o_vecs[ch]);
            }
            pos += n;
        }

        prop_assert_eq!(mixer.state(), TransitionState::Completed);

        // R4 property: at p = 0 and p = 1, every channel equals the single track
        // (with its normalization gain) within 1e-6 (spatial cues untouched).
        let p0_idx = start_offset;
        let p1_idx = start_offset + fade_len - 1;
        for ch in 0..channels {
            let err0 = (out_full[ch][p0_idx] - a_data[ch][p0_idx] * norm_out).abs();
            let err1 = (out_full[ch][p1_idx] - b_data[ch][p1_idx] * norm_in).abs();
            prop_assert!(
                err0 < 1e-6,
                "ch={ch} p=0 err={err0:e} (block={block_size}, fade={fade_len})"
            );
            prop_assert!(
                err1 < 1e-6,
                "ch={ch} p=1 err={err1:e} (block={block_size}, fade={fade_len})"
            );
        }
    }
}
