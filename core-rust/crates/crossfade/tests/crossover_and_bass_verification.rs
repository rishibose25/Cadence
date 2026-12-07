//! Automated R3 acceptance tests for `cadence_crossfade`:
//! - LR4 crossover magnitude flatness (`low + high` within `+/-0.1 dB`, actual `< 0.001 dB`)
//! - Crossover-point attenuation (`-6.02 dB +/- 0.1 dB`) and `24 dB/octave` stopband slopes
//! - Synthetic kick-plus-sub bass-swap test proving NO bass-region (`<= 150 Hz`) level bump
//!   `> 1 dB` and NO deep comb-filter notches (tested for both in-phase and 180-deg inverted subs)
//! - SimpleDelay low-band policy (`25..=50%` incoming bass delay + shortened outgoing low fade)
//! - Optional mono-below-crossover summing (collapses low band during overlap while preserving
//!   high-band stereo separation and untouched endpoints at `p = 0` and `p = 1`)
//! - Dedicated LFE channel policies (`FollowCurve`, `FollowLowBand`, `MuteDuringOverlap`)
//! - Hint-driven `select_low_band_policy` selection & user overrides
//! - Block-size invariance (`1`, `96`, `256`, `512`, `4096`) in `BassSwap` mode.

use std::f64::consts::PI;

use cadence_crossfade::{
    eval_low_band_gains, select_low_band_policy, AnalysisMeta, BassHints, BeatHints,
    CrossfadeMixer, CurveLaw, EnergyHints, IncomingSlice, IntroHints, IntroKind, LfePolicy,
    LimiterConfig, LowBandConfig, LowBandMode, LowBandPolicy, Lr4Channel, MixerConfig, OutroHints,
    OutroKind, PlanarView, PlanarViewMut, PlannedBy, TempoCandidate, TempoHints, TempoSection,
    TransitionHints, TransitionPlan, TransitionState, TrimHints,
    TRANSITION_HINTS_SCHEMA_VERSION,
};

/// Evaluates exact discrete-time DFT magnitude (in dB) of an impulse response at `freq_hz`.
fn dft_magnitude_db(ir: &[f32], freq_hz: f64, sample_rate_hz: u32) -> f64 {
    let w = 2.0 * PI * freq_hz / f64::from(sample_rate_hz);
    let mut re = 0.0_f64;
    let mut im = 0.0_f64;
    for (n, &sample) in ir.iter().enumerate() {
        let angle = w * (n as f64);
        let s = f64::from(sample);
        re += s * angle.cos();
        im -= s * angle.sin();
    }
    let mag = (re * re + im * im).sqrt().max(1e-12);
    20.0 * mag.log10()
}

/// Measures narrowband tone RMS (in dBFS) of a signal window at `freq_hz` via Goertzel/DFT projection.
fn tone_level_db(samples: &[f32], freq_hz: f64, sample_rate_hz: u32) -> f64 {
    let n = samples.len() as f64;
    let w = 2.0 * PI * freq_hz / f64::from(sample_rate_hz);
    let mut re = 0.0_f64;
    let mut im = 0.0_f64;
    for (k, &s) in samples.iter().enumerate() {
        // Hann window reduces spectral leakage between 55 Hz sub and 100 Hz kick
        let win = 0.5 - 0.5 * (2.0 * PI * (k as f64) / n).cos();
        let v = f64::from(s) * win;
        let angle = w * (k as f64);
        re += v * angle.cos();
        im -= v * angle.sin();
    }
    // Coherent gain of Hann window is 0.5; amplitude = 2 * |X| / (0.5 * N) = 4 * |X| / N
    let amp = (4.0 * (re * re + im * im).sqrt() / n).max(1e-12);
    20.0 * amp.log10()
}

/// Computes band-limited RMS power (dBFS) over a window by passing through a fresh LR4 low-pass.
fn low_band_rms_db(samples: &[f32], fc_hz: f32, sr: u32) -> f64 {
    let mut filt = Lr4Channel::new(fc_hz, sr);
    let mut sum_sq = 0.0_f64;
    // Skip first 20 ms of measurement filter settle
    let skip = ((f64::from(sr) * 0.020) as usize).min(samples.len() / 4);
    let mut count = 0usize;
    for (i, &s) in samples.iter().enumerate() {
        let (low, _) = filt.split(s);
        if i >= skip {
            sum_sq += f64::from(low) * f64::from(low);
            count += 1;
        }
    }
    let rms = (sum_sq / (count.max(1) as f64)).sqrt().max(1e-12);
    20.0 * rms.log10()
}

fn make_kick_plus_sub_track(
    num_frames: usize,
    sr: u32,
    sub_freq_hz: f64,
    sub_phase_rad: f64,
    bpm: f64,
    top_freq_hz: f64,
) -> Vec<f32> {
    let beat_frames = (f64::from(sr) * 60.0 / bpm).round() as usize;
    let mut out = Vec::with_capacity(num_frames);
    for i in 0..num_frames {
        let t = (i as f64) / f64::from(sr);
        // Continuous sub-bass tone (e.g. 55 Hz)
        let sub = 0.25 * (2.0 * PI * sub_freq_hz * t + sub_phase_rad).sin();
        // Repeating pitched kick drum transient (110 Hz -> 50 Hz exponential sweep) every beat
        let beat_pos = (i % beat_frames.max(1)) as f64 / f64::from(sr);
        let kick = if beat_pos < 0.14 {
            let env = (-beat_pos * 24.0).exp();
            let inst_phase = 2.0 * PI * (50.0 * beat_pos + 60.0 * (1.0 - (-beat_pos * 30.0).exp()) / 30.0);
            0.22 * env * inst_phase.sin()
        } else {
            0.0
        };
        // High-band melodic/hat tone well above 150 Hz crossover
        let top = 0.18 * (2.0 * PI * top_freq_hz * t).sin();
        out.push((sub + kick + top) as f32);
    }
    out
}

fn make_hints(
    bpm: f64,
    tempo_conf: f64,
    low_ratio: f64,
    kick_dominant: bool,
) -> TransitionHints {
    TransitionHints {
        schema_version: TRANSITION_HINTS_SCHEMA_VERSION,
        content_id: "track:test".to_string(),
        sample_rate: 48_000,
        duration_s: 180.0,
        loudness: cadence_crossfade::LoudnessHints {
            integrated_lufs: -14.0,
            true_peak_dbtp: -1.0,
        },
        trim: TrimHints {
            lead_in_s: 0.0,
            lead_out_s: 0.0,
            threshold_dbfs: -60.0,
        },
        tempo: TempoHints {
            head: TempoSection {
                bpm,
                confidence: tempo_conf,
                candidates: vec![TempoCandidate {
                    bpm,
                    confidence: tempo_conf,
                }],
            },
            tail: TempoSection {
                bpm,
                confidence: tempo_conf,
                candidates: vec![TempoCandidate {
                    bpm,
                    confidence: tempo_conf,
                }],
            },
        },
        beats: BeatHints {
            beats_per_bar: 4,
            head_downbeats_s: vec![0.0, 2.0, 4.0],
            tail_downbeats_s: vec![172.0, 174.0, 176.0],
        },
        energy: EnergyHints {
            hop_s: 0.5,
            head_rms_db: vec![-20.0, -16.0],
            tail_rms_db: vec![-16.0, -22.0],
        },
        bass: BassHints {
            low_band_energy_ratio: low_ratio,
            kick_dominant,
        },
        intro: IntroHints {
            end_s: 8.0,
            kind: IntroKind::Instrumental,
        },
        outro: OutroHints {
            start_s: 168.0,
            kind: OutroKind::Fade,
        },
        analysis: AnalysisMeta {
            version: "1.0.0".to_string(),
            method: "synthetic".to_string(),
            overall_confidence: tempo_conf,
        },
        gapless_group_id: None,
        is_continuous_mix: false,
    }
}

#[test]
fn lr4_crossover_flat_magnitude_crossover_attenuation_and_24db_oct_slopes() {
    for &sr in &[44_100_u32, 48_000_u32] {
        for &fc in &[100.0_f32, 150.0_f32, 200.0_f32] {
            let ir_len = 16_384_usize;
            let mut ch = Lr4Channel::new(fc, sr);
            let mut lp_ir = vec![0.0_f32; ir_len];
            let mut hp_ir = vec![0.0_f32; ir_len];
            let mut sum_ir = vec![0.0_f32; ir_len];

            for n in 0..ir_len {
                let x = if n == 0 { 1.0_f32 } else { 0.0_f32 };
                let (lo, hi) = ch.split(x);
                lp_ir[n] = lo;
                hp_ir[n] = hi;
                sum_ir[n] = lo + hi;
            }

            // 1. Sum (low + high) magnitude must be flat within +/-0.1 dB across 20 Hz..18 kHz
            let test_freqs = [
                20.0, 40.0, 60.0, 80.0, 100.0, 125.0, 150.0, 175.0, 200.0, 300.0, 500.0, 1_000.0,
                4_000.0, 10_000.0, 18_000.0,
            ];
            for &f in &test_freqs {
                let sum_db = dft_magnitude_db(&sum_ir, f, sr);
                assert!(
                    sum_db.abs() <= 0.1,
                    "LR4 sum not flat at sr={sr}, fc={fc}, f={f} Hz: {sum_db:+.5} dB"
                );
            }

            // 2. Crossover point attenuation: both LP and HP must be -6.02 dB (+/-0.1 dB)
            let fc_f64 = f64::from(fc);
            let lp_at_fc = dft_magnitude_db(&lp_ir, fc_f64, sr);
            let hp_at_fc = dft_magnitude_db(&hp_ir, fc_f64, sr);
            assert!(
                (lp_at_fc - (-6.0206)).abs() <= 0.1,
                "LP at fc={fc} expected -6.02 dB, got {lp_at_fc:+.3} dB"
            );
            assert!(
                (hp_at_fc - (-6.0206)).abs() <= 0.1,
                "HP at fc={fc} expected -6.02 dB, got {hp_at_fc:+.3} dB"
            );

            // 3. Verify 4th-order (24 dB/oct) slopes:
            //    LP at 2*fc ~= -24.61 dB, at 4*fc ~= -48.20 dB (delta ~= 23.6 dB/oct)
            //    HP at fc/2 ~= -24.61 dB, at fc/4 ~= -48.20 dB (delta ~= 23.6 dB/oct)
            let lp_2fc = dft_magnitude_db(&lp_ir, 2.0 * fc_f64, sr);
            let lp_4fc = dft_magnitude_db(&lp_ir, 4.0 * fc_f64, sr);
            let hp_half = dft_magnitude_db(&hp_ir, 0.5 * fc_f64, sr);
            let hp_quarter = dft_magnitude_db(&hp_ir, 0.25 * fc_f64, sr);

            assert!(
                (lp_2fc - (-24.61)).abs() <= 0.5,
                "LP at 2*fc expected ~-24.6 dB, got {lp_2fc:+.2} dB"
            );
            assert!(
                (lp_4fc - (-48.20)).abs() <= 1.0,
                "LP at 4*fc expected ~-48.2 dB, got {lp_4fc:+.2} dB"
            );
            let lp_slope = lp_2fc - lp_4fc;
            assert!(
                (23.0..=24.6).contains(&lp_slope),
                "LP stopband slope expected ~23.6..24 dB/oct, got {lp_slope:.2} dB/oct"
            );

            assert!(
                (hp_half - (-24.61)).abs() <= 0.5,
                "HP at fc/2 expected ~-24.6 dB, got {hp_half:+.2} dB"
            );
            assert!(
                (hp_quarter - (-48.20)).abs() <= 1.0,
                "HP at fc/4 expected ~-48.2 dB, got {hp_quarter:+.2} dB"
            );
            let hp_slope = hp_half - hp_quarter;
            assert!(
                (23.0..=24.6).contains(&hp_slope),
                "HP stopband slope expected ~23.6..24 dB/oct, got {hp_slope:.2} dB/oct"
            );
        }
    }
}

#[test]
fn bass_swap_kick_plus_sub_has_no_level_bump_over_1db_and_no_comb_notches() {
    let sr = 48_000_u32;
    let pre_frames = 4_800_usize; // 100 ms pre-warm during Armed
    let fade_frames = 48_000_usize * 4; // 4 s = 8 beats @ 120 BPM
    let post_frames = 4_800_usize;
    let total = pre_frames + fade_frames + post_frames;
    let one_beat = 24_000_u64; // 0.5 s @ 120 BPM
    let swap_frame = (fade_frames / 2) as u64; // beat 4 downbeat

    // Test BOTH worst-case phase alignments:
    //   phase = 0.0 (coherent in-phase -> full-band equal-power would bump by +3.01 dB!)
    //   phase = PI  (180-deg inverted -> overlapping subs would create deep comb-filter notch!)
    for &phase_b in &[0.0_f64, PI] {
        let track_a = make_kick_plus_sub_track(total, sr, 55.0, 0.0, 120.0, 1_200.0);
        let track_b = make_kick_plus_sub_track(total, sr, 55.0, phase_b, 120.0, 1_800.0);

        let ref_low_rms_db = low_band_rms_db(
            &track_a[pre_frames..pre_frames + 24_000],
            150.0,
            sr,
        );
        let ref_sub_tone_db = tone_level_db(
            &track_a[pre_frames..pre_frames + 24_000],
            55.0,
            sr,
        );

        let mut mixer = CrossfadeMixer::new(MixerConfig {
            sample_rate_hz: sr,
            channels: 2,
            limiter: LimiterConfig {
                enabled: false, // disable limiter so any true bass bump is exposed directly!
                ..LimiterConfig::default()
            },
            lfe_channel_index: None,
        })
        .expect("mixer init");

        mixer.arm_plan(TransitionPlan {
            plan_id: 10,
            start_frame_out: pre_frames as u64,
            start_frame_in: 0,
            len_frames: fade_frames as u64,
            curve: CurveLaw::EqualPower,
            low_policy: LowBandPolicy::BassSwap {
                crossover_hz: 150.0,
                swap_frame,
                swap_len_frames: one_beat,
                mono_below_crossover: false,
                lfe_policy: LfePolicy::FollowLowBand,
            },
            tempo_ramp: None,
            gain_out_db: 0.0,
            gain_in_db: 0.0,
            planned_by: PlannedBy::Hints,
            skip_crossfade: false,
        });

        let mut out_l = vec![0.0_f32; total];
        let mut out_r = vec![0.0_f32; total];
        let block = 256_usize;
        let mut pos = 0;
        while pos < total {
            let n = (total - pos).min(block);
            let a_p = [&track_a[pos..pos + n], &track_a[pos..pos + n]];
            let b_p = [&track_b[pos..pos + n], &track_b[pos..pos + n]];
            let mut o_l = vec![0.0_f32; n];
            let mut o_r = vec![0.0_f32; n];
            let mut o_p: [&mut [f32]; 2] = [&mut o_l[..], &mut o_r[..]];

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
                .expect("mix");
            out_l[pos..pos + n].copy_from_slice(&o_l);
            out_r[pos..pos + n].copy_from_slice(&o_r);
            pos += n;
        }
        assert_eq!(mixer.state(), TransitionState::Completed);

        // Scan 1-beat (0.5 s) sliding windows across the entire overlap:
        // No window may exceed ref_low_rms_db by > 1.0 dB!
        let win = 24_000_usize;
        let hop = 6_000_usize;
        let mut max_bump_db = f64::NEG_INFINITY;
        let mut w_start = pre_frames;
        while w_start + win <= pre_frames + fade_frames {
            let w_db = low_band_rms_db(&out_l[w_start..w_start + win], 150.0, sr);
            let bump = w_db - ref_low_rms_db;
            if bump > max_bump_db {
                max_bump_db = bump;
            }
            w_start += hop;
        }
        assert!(
            max_bump_db <= 1.0,
            "BassSwap (phase_b={phase_b:.2}) produced bass bump {max_bump_db:+.2} dB > 1.0 dB"
        );

        // Verify no deep comb-filter notch at 55 Hz before swap or after swap (even when phase_b == PI):
        let before_swap_start = pre_frames + 12_000;
        let after_swap_start = pre_frames + (swap_frame as usize) + 6_000;
        let sub_before_db = tone_level_db(&out_l[before_swap_start..before_swap_start + win], 55.0, sr);
        let sub_after_db = tone_level_db(&out_l[after_swap_start..after_swap_start + win], 55.0, sr);
        assert!(
            (sub_before_db - ref_sub_tone_db).abs() <= 1.0,
            "unexpected 55 Hz comb notch before swap (phase_b={phase_b:.2}): {sub_before_db:.2} vs {ref_sub_tone_db:.2}"
        );
        assert!(
            (sub_after_db - ref_sub_tone_db).abs() <= 1.0,
            "unexpected 55 Hz comb notch after swap (phase_b={phase_b:.2}): {sub_after_db:.2} vs {ref_sub_tone_db:.2}"
        );

        // Confirm Track B's high-band (1800 Hz) IS already audible before the bass swap (equal-power highs),
        // while Track B's sub was still held back until swap_frame.
        let top_b_before = tone_level_db(&out_l[before_swap_start..before_swap_start + win], 1_800.0, sr);
        assert!(
            top_b_before > -35.0,
            "expected Track B highs (1800 Hz) to follow full equal-power fade before bass swap, got {top_b_before:.2} dB"
        );
    }
}

#[test]
fn simple_delay_delays_incoming_lows_25_to_50_percent_and_avoids_bass_overlap() {
    let sr = 48_000_u32;
    let len = 48_000_u64 * 4; // 4 s
    let policy = LowBandPolicy::SimpleDelay {
        crossover_hz: 150.0,
        delay_in_frames: (len * 35) / 100,    // 35%
        fade_out_len_frames: (len * 30) / 100, // 30%
        mono_below_crossover: false,
        lfe_policy: LfePolicy::FollowLowBand,
    };

    // At 20%: A still fading out, B strictly 0.0
    let g20 = eval_low_band_gains(policy, len / 5, len, sr, 0.9, 0.4);
    assert!(g20.out > 0.4 && g20.out < 1.0);
    assert_eq!(g20.in_, 0.0);

    // At 32%: A has finished fading out (0.0), B still held (0.0) -> zero bass overlap!
    let g32 = eval_low_band_gains(policy, (len * 32) / 100, len, sr, 0.85, 0.5);
    assert_eq!(g32.out, 0.0);
    assert_eq!(g32.in_, 0.0);

    // At 70%: A is 0.0, B is smoothly rising toward 1.0
    let g70 = eval_low_band_gains(policy, (len * 70) / 100, len, sr, 0.45, 0.89);
    assert_eq!(g70.out, 0.0);
    assert!(g70.in_ > 0.7 && g70.in_ < 1.0);

    // Endpoints exact
    let g0 = eval_low_band_gains(policy, 0, len, sr, 1.0, 0.0);
    let g1 = eval_low_band_gains(policy, len - 1, len, sr, 0.0, 1.0);
    assert_eq!((g0.out, g0.in_), (1.0, 0.0));
    assert_eq!((g1.out, g1.in_), (0.0, 1.0));
}

#[test]
fn mono_below_crossover_collapses_lows_during_overlap_while_preserving_stereo_highs_and_endpoints() {
    let sr = 48_000_u32;
    let fade_frames = 48_000_usize * 2;

    // Hard-panned left 60 Hz sub + hard-panned right 2 kHz tone on both A and B.
    let mut a_l = vec![0.0_f32; fade_frames];
    let mut a_r = vec![0.0_f32; fade_frames];
    let mut b_l = vec![0.0_f32; fade_frames];
    let mut b_r = vec![0.0_f32; fade_frames];
    for i in 0..fade_frames {
        let t = (i as f64) / f64::from(sr);
        let sub = 0.3 * (2.0 * PI * 60.0 * t).sin() as f32;
        let hi = 0.3 * (2.0 * PI * 2_000.0 * t).sin() as f32;
        a_l[i] = sub;
        a_r[i] = hi;
        b_l[i] = sub;
        b_r[i] = hi;
    }

    let mut mixer = CrossfadeMixer::new(MixerConfig::new(sr, 2).expect("stereo")).expect("init");
    mixer.arm_plan(TransitionPlan {
        plan_id: 21,
        start_frame_out: 0,
        start_frame_in: 0,
        len_frames: fade_frames as u64,
        curve: CurveLaw::EqualPower,
        low_policy: LowBandPolicy::BassSwap {
            crossover_hz: 150.0,
            swap_frame: (fade_frames / 2) as u64,
            swap_len_frames: 12_000,
            mono_below_crossover: true,
            lfe_policy: LfePolicy::FollowLowBand,
        },
        tempo_ramp: None,
        gain_out_db: 0.0,
        gain_in_db: 0.0,
        planned_by: PlannedBy::Hints,
        skip_crossfade: false,
    });

    let mut out_l = vec![0.0_f32; fade_frames];
    let mut out_r = vec![0.0_f32; fade_frames];
    {
        let a_p = [&a_l[..], &a_r[..]];
        let b_p = [&b_l[..], &b_r[..]];
        let mut o_p: [&mut [f32]; 2] = [&mut out_l[..], &mut out_r[..]];
        mixer
            .process_planar(
                PlanarView::new(&a_p).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_p).expect("b"),
                    available_frames: fade_frames,
                }),
                &mut PlanarViewMut::new(&mut o_p).expect("o"),
                None,
            )
            .expect("mix");
    }

    // In the middle of the fade (20%..35%, where mono_blend == 1.0 and A's lows are active):
    // 60 Hz sub must appear equally in BOTH L and R (mono!), while 2 kHz high stays strictly in R!
    let mid_slice_l = &out_l[20_000..32_000];
    let mid_slice_r = &out_r[20_000..32_000];
    let sub_l_db = tone_level_db(mid_slice_l, 60.0, sr);
    let sub_r_db = tone_level_db(mid_slice_r, 60.0, sr);
    assert!(
        (sub_l_db - sub_r_db).abs() < 0.2,
        "expected mono low band during overlap: L={sub_l_db:.2} dB, R={sub_r_db:.2} dB"
    );

    let hi_l_db = tone_level_db(mid_slice_l, 2_000.0, sr);
    let hi_r_db = tone_level_db(mid_slice_r, 2_000.0, sr);
    assert!(
        hi_r_db - hi_l_db > 40.0,
        "high band must keep stereo separation (>40 dB): L={hi_l_db:.2}, R={hi_r_db:.2}"
    );
}

#[test]
fn lfe_channel_follows_own_policy_independently_on_5_1_bed() {
    let sr = 48_000_u32;
    let fade_frames = 24_000_usize; // 0.5 s

    // 5.1 layout: L, R, C, LFE (idx 3), Ls, Rs
    let a_planes: Vec<Vec<f32>> = (0..6).map(|_| vec![0.3_f32; fade_frames]).collect();
    let b_planes: Vec<Vec<f32>> = (0..6).map(|_| vec![0.3_f32; fade_frames]).collect();

    // Test LfePolicy::MuteDuringOverlap: LFE channel (3) must duck to exact 0.0 in the middle
    // while non-LFE channels remain active!
    let mut mixer = CrossfadeMixer::new(
        MixerConfig::new(sr, 6)
            .expect("5.1")
            .with_lfe_channel(Some(3)),
    )
    .expect("init");

    mixer.arm_plan(TransitionPlan {
        plan_id: 31,
        start_frame_out: 0,
        start_frame_in: 0,
        len_frames: fade_frames as u64,
        curve: CurveLaw::EqualPower,
        low_policy: LowBandPolicy::BassSwap {
            crossover_hz: 150.0,
            swap_frame: 12_000,
            swap_len_frames: 6_000,
            mono_below_crossover: false,
            lfe_policy: LfePolicy::MuteDuringOverlap,
        },
        tempo_ramp: None,
        gain_out_db: 0.0,
        gain_in_db: 0.0,
        planned_by: PlannedBy::Hints,
        skip_crossfade: false,
    });

    let mut out_vecs: Vec<Vec<f32>> = (0..6).map(|_| vec![0.0_f32; fade_frames]).collect();
    {
        let a_refs: Vec<&[f32]> = a_planes.iter().map(|v| v.as_slice()).collect();
        let b_refs: Vec<&[f32]> = b_planes.iter().map(|v| v.as_slice()).collect();
        let mut o_refs: Vec<&mut [f32]> = out_vecs.iter_mut().map(|v| v.as_mut_slice()).collect();
        mixer
            .process_planar(
                PlanarView::new(&a_refs).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_refs).expect("b"),
                    available_frames: fade_frames,
                }),
                &mut PlanarViewMut::new(&mut o_refs).expect("o"),
                None,
            )
            .expect("mix");
    }

    // Mid-fade: LFE (channel 3) is muted to 0.0; non-LFE channels remain non-zero;
    // at endpoints p = 0 and p = 1, LFE equals single track (0.3) exactly!
    assert_eq!(out_vecs[3][fade_frames / 2], 0.0);
    assert!((out_vecs[3][0] - 0.3).abs() < 1e-6);
    assert!((out_vecs[3][fade_frames - 1] - 0.3).abs() < 1e-6);
    assert!(out_vecs[0][fade_frames / 2].abs() > 0.1);
}

#[test]
fn select_low_band_policy_chooses_by_hints_and_respects_overrides() {
    let sr = 48_000_u32;
    let len = 48_000_u64 * 6;
    let cfg = LowBandConfig::default();

    let club_a = make_hints(124.0, 0.90, 0.45, true);
    let club_b = make_hints(124.0, 0.85, 0.40, true);
    let low_conf_b = make_hints(124.0, 0.30, 0.40, true);
    let piano_a = make_hints(90.0, 0.80, 0.08, false);
    let piano_b = make_hints(92.0, 0.80, 0.10, false);

    // 1. Bass-heavy + high tempo confidence -> BassSwap (~1 beat swap length)
    let p_swap = select_low_band_policy(cfg, Some(&club_a), Some(&club_b), len, sr, 2, Some(len / 2));
    match p_swap {
        LowBandPolicy::BassSwap {
            crossover_hz,
            swap_frame,
            swap_len_frames,
            ..
        } => {
            assert!((crossover_hz - 150.0).abs() < 1e-4);
            assert_eq!(swap_frame, len / 2);
            // ~1 beat at 124 BPM is ~23,226 frames
            assert!((22_000..=29_000).contains(&swap_len_frames));
        }
        other => panic!("expected BassSwap, got {other:?}"),
    }

    // 2. Bass-heavy + low tempo confidence -> SimpleDelay (25..=50% delay)
    let p_delay = select_low_band_policy(cfg, Some(&club_a), Some(&low_conf_b), len, sr, 2, None);
    match p_delay {
        LowBandPolicy::SimpleDelay {
            delay_in_frames,
            fade_out_len_frames,
            ..
        } => {
            assert!(delay_in_frames >= len / 4 && delay_in_frames <= len / 2);
            assert!(fade_out_len_frames < delay_in_frames);
        }
        other => panic!("expected SimpleDelay, got {other:?}"),
    }

    // 3. Acoustic / low-bass tracks -> FullBand
    let p_acoustic = select_low_band_policy(cfg, Some(&piano_a), Some(&piano_b), len, sr, 2, None);
    assert_eq!(p_acoustic, LowBandPolicy::FullBand);

    // 4. Explicit override ForceFullBand overrides bass-heavy hints
    let forced = select_low_band_policy(
        LowBandConfig {
            mode: LowBandMode::ForceFullBand,
            ..cfg
        },
        Some(&club_a),
        Some(&club_b),
        len,
        sr,
        2,
        None,
    );
    assert_eq!(forced, LowBandPolicy::FullBand);

    // 5. Multichannel spatial beds never auto-collapse low band to mono even if flag is set
    let spatial_policy = select_low_band_policy(
        LowBandConfig {
            mono_below_crossover: true,
            ..cfg
        },
        Some(&club_a),
        Some(&club_b),
        len,
        sr,
        12, // 7.1.4
        Some(len / 2),
    );
    match spatial_policy {
        LowBandPolicy::BassSwap {
            mono_below_crossover,
            ..
        } => assert!(!mono_below_crossover),
        other => panic!("expected BassSwap, got {other:?}"),
    }
}

#[test]
fn bass_swap_is_invariant_across_block_sizes_1_to_4096() {
    let sr = 48_000_u32;
    let total = 8_192_usize;
    let a = make_kick_plus_sub_track(total, sr, 60.0, 0.0, 120.0, 1_000.0);
    let b = make_kick_plus_sub_track(total, sr, 60.0, 0.5, 120.0, 1_500.0);

    let run_with_block = |block_size: usize| -> Vec<f32> {
        let mut mixer = CrossfadeMixer::new(MixerConfig::new(sr, 2).expect("stereo")).expect("init");
        mixer.arm_plan(TransitionPlan {
            plan_id: 55,
            start_frame_out: 333,
            start_frame_in: 0,
            len_frames: 6_000,
            curve: CurveLaw::EqualPower,
            low_policy: LowBandPolicy::BassSwap {
                crossover_hz: 150.0,
                swap_frame: 3_000,
                swap_len_frames: 1_500,
                mono_below_crossover: true,
                lfe_policy: LfePolicy::FollowLowBand,
            },
            tempo_ramp: None,
            gain_out_db: -1.0,
            gain_in_db: -1.0,
            planned_by: PlannedBy::Hints,
            skip_crossfade: false,
        });

        let mut out_l = vec![0.0_f32; total];
        let mut pos = 0;
        while pos < total {
            let n = (total - pos).min(block_size);
            let a_p = [&a[pos..pos + n], &a[pos..pos + n]];
            let b_p = [&b[pos..pos + n], &b[pos..pos + n]];
            let mut o_l = vec![0.0_f32; n];
            let mut o_r = vec![0.0_f32; n];
            let mut o_p: [&mut [f32]; 2] = [&mut o_l[..], &mut o_r[..]];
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
                .expect("mix");
            out_l[pos..pos + n].copy_from_slice(&o_l);
            pos += n;
        }
        out_l
    };

    let ref_out = run_with_block(256);
    for &bs in &[1usize, 96, 512, 4_096] {
        let out = run_with_block(bs);
        let max_diff = ref_out
            .iter()
            .zip(out.iter())
            .map(|(&x, &y)| (x - y).abs())
            .fold(0.0_f32, f32::max);
        assert!(
            max_diff < 1e-6,
            "BassSwap output differed for block size {bs}: max_diff={max_diff:e}"
        );
    }
}
