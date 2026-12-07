//! Automated acceptance tests for Requirement R2: Rust musical crossfade planner
//! and optional off-RT bounded WSOLA tempo ramp.

use std::f32::consts::PI;

use cadence_crossfade::{
    clamp_tempo_ramp, estimate_input_frames_for_ramp, plan_transition, AnalysisMeta, BassHints,
    BeatHints, CrossfadeSettings, CurveLaw, EnergyHints, IntroHints, IntroKind, LoudnessHints,
    LowBandPolicy, OutroHints, OutroKind, PlanRequest, PlannedBy, PlannerConfig, SkipReason,
    TempoCandidate, TempoHints, TempoRampPlan, TempoSection, TrackFrameInfo, TransitionHints,
    TrimHints, WsolaTimeStretcher, MAX_CROSSFADE_S, MAX_TEMPO_RAMP_DEVIATION, MIN_CROSSFADE_S,
    TRANSITION_HINTS_SCHEMA_VERSION,
};

const SR: u32 = 48_000;

fn synthetic_downbeats(bpm: f64, start_s: f64, end_s: f64, beats_per_bar: u8) -> Vec<f64> {
    let bar_s = (60.0 / bpm) * f64::from(beats_per_bar);
    let mut out = Vec::new();
    let mut t = start_s;
    while t <= end_s {
        out.push(t);
        t += bar_s;
    }
    out
}

fn make_click_hints(
    content_id: &str,
    duration_s: f64,
    bpm: f64,
    confidence: f64,
    intro_kind: IntroKind,
    outro_kind: OutroKind,
) -> TransitionHints {
    let tail_start = (duration_s - 30.0).max(0.0);
    let head_db = synthetic_downbeats(bpm, 0.25, 30.0_f64.min(duration_s), 4);
    let tail_db = synthetic_downbeats(bpm, tail_start + 0.25, duration_s - 0.5, 4);

    // Declining outro RMS (from -12 dB down to -28 dB over last 12 s) and rising intro RMS.
    let n_hops = 120usize; // 30 s @ 0.25 s hop
    let mut head_rms = Vec::with_capacity(n_hops);
    let mut tail_rms = Vec::with_capacity(n_hops);
    for i in 0..n_hops {
        let t = (i as f64) * 0.25;
        let h_db = if t < 8.0 {
            -26.0 + (t / 8.0) * 14.0
        } else {
            -12.0
        };
        let t_db = if t < 18.0 {
            -12.0
        } else {
            -12.0 - ((t - 18.0) / 12.0) * 16.0
        };
        head_rms.push(h_db);
        tail_rms.push(t_db);
    }

    TransitionHints {
        schema_version: TRANSITION_HINTS_SCHEMA_VERSION,
        content_id: content_id.to_string(),
        sample_rate: SR,
        duration_s,
        loudness: LoudnessHints {
            integrated_lufs: -14.0,
            true_peak_dbtp: -1.0,
        },
        trim: TrimHints {
            lead_in_s: 0.25,
            lead_out_s: 0.50,
            threshold_dbfs: -60.0,
        },
        tempo: TempoHints {
            head: TempoSection {
                bpm,
                confidence,
                candidates: vec![TempoCandidate { bpm, confidence }],
            },
            tail: TempoSection {
                bpm,
                confidence,
                candidates: vec![TempoCandidate { bpm, confidence }],
            },
        },
        beats: BeatHints {
            beats_per_bar: 4,
            head_downbeats_s: head_db,
            tail_downbeats_s: tail_db,
        },
        energy: EnergyHints {
            hop_s: 0.25,
            head_rms_db: head_rms,
            tail_rms_db: tail_rms,
        },
        bass: BassHints {
            low_band_energy_ratio: 0.40,
            kick_dominant: true,
        },
        intro: IntroHints {
            end_s: 8.0,
            kind: intro_kind,
        },
        outro: OutroHints {
            start_s: (duration_s - 12.0).max(0.0),
            kind: outro_kind,
        },
        analysis: AnalysisMeta {
            version: "1.0.0".to_string(),
            method: "synthetic_test".to_string(),
            overall_confidence: confidence,
        },
        gapless_group_id: None,
        is_continuous_mix: false,
    }
}

fn track_info(duration_s: f64, channels: usize) -> TrackFrameInfo {
    TrackFrameInfo {
        total_frames: (duration_s * f64::from(SR)).round() as u64,
        sample_rate_hz: SR,
        channels,
        is_continuous_mix: false,
    }
}

#[test]
fn beat_alignment_120_and_124_bpm_phase_error_under_10ms_and_low_conf_fallback() {
    let hints_a = make_click_hints("click-120", 180.0, 120.0, 0.92, IntroKind::Sparse, OutroKind::Fade);
    let hints_b = make_click_hints("click-124", 180.0, 124.0, 0.90, IntroKind::Sparse, OutroKind::Fade);

    let outcome = plan_transition(PlanRequest {
        plan_id: 1,
        out_track: track_info(180.0, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&hints_a),
        hints_in: Some(&hints_b),
        settings: CrossfadeSettings {
            duration_s: 8.0,
            ..CrossfadeSettings::default()
        },
        config: PlannerConfig::default(),
    });

    assert!(!outcome.plan.skip_crossfade);
    assert_eq!(outcome.plan.planned_by, PlannedBy::Hints);
    assert!(outcome.diagnostics.beat_aligned);
    let phase_err_ms = outcome
        .diagnostics
        .anchor_phase_error_ms
        .expect("beat-aligned plan must report anchor_phase_error_ms");
    assert!(
        phase_err_ms < 10.0,
        "Expected beat-phase error < 10 ms for 120 vs 124 BPM, got {phase_err_ms:.3} ms"
    );
    // Tempo ramp is off by default.
    assert!(outcome.plan.tempo_ramp.is_none());
    // Bass-heavy + confident tempo selects BassSwap.
    assert!(matches!(outcome.plan.low_policy, LowBandPolicy::BassSwap { .. }));

    // Low confidence -> must NOT beat-align, falls back cleanly to plain energy-aware equal-power.
    let low_conf_b = make_click_hints("click-124-low", 180.0, 124.0, 0.30, IntroKind::Sparse, OutroKind::Fade);
    let fallback = plan_transition(PlanRequest {
        plan_id: 2,
        out_track: track_info(180.0, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&hints_a),
        hints_in: Some(&low_conf_b),
        settings: CrossfadeSettings {
            duration_s: 8.0,
            ..CrossfadeSettings::default()
        },
        config: PlannerConfig::default(),
    });
    assert!(!fallback.plan.skip_crossfade);
    assert_eq!(fallback.plan.planned_by, PlannedBy::Hints);
    assert!(!fallback.diagnostics.beat_aligned);
    assert!(fallback.diagnostics.anchor_phase_error_ms.is_none());
    assert!(matches!(fallback.plan.low_policy, LowBandPolicy::SimpleDelay { .. }));
}

#[test]
fn large_tempo_difference_falls_back_without_beat_alignment() {
    let hints_a = make_click_hints("slow-90", 180.0, 90.0, 0.95, IntroKind::Instrumental, OutroKind::Fade);
    let hints_b = make_click_hints("fast-132", 180.0, 132.0, 0.95, IntroKind::Instrumental, OutroKind::Fade);

    let outcome = plan_transition(PlanRequest {
        plan_id: 3,
        out_track: track_info(180.0, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&hints_a),
        hints_in: Some(&hints_b),
        settings: CrossfadeSettings::default(),
        config: PlannerConfig::default(),
    });

    assert!(!outcome.plan.skip_crossfade);
    assert!(!outcome.diagnostics.beat_aligned);
    assert!(outcome.plan.tempo_ramp.is_none());
}

#[test]
fn duration_adapts_within_25_percent_and_clamps_to_3_to_12_seconds() {
    let hints_a = make_click_hints("a", 200.0, 120.0, 0.9, IntroKind::Sparse, OutroKind::Fade);
    let hints_b = make_click_hints("b", 200.0, 120.0, 0.9, IntroKind::Sparse, OutroKind::Fade);

    for user_s in [3.0_f64, 6.0, 12.0] {
        let outcome = plan_transition(PlanRequest {
            plan_id: 10,
            out_track: track_info(200.0, 2),
            in_track: track_info(200.0, 2),
            hints_out: Some(&hints_a),
            hints_in: Some(&hints_b),
            settings: CrossfadeSettings {
                duration_s: user_s,
                ..CrossfadeSettings::default()
            },
            config: PlannerConfig::default(),
        });

        let actual_s = (outcome.plan.len_frames as f64) / f64::from(SR);
        assert!(!outcome.diagnostics.duration_shrunk_for_short_track);
        assert!(
            (MIN_CROSSFADE_S - 0.01..=MAX_CROSSFADE_S + 0.01).contains(&actual_s),
            "duration {actual_s:.3}s outside 3..=12s"
        );
        assert!(
            actual_s >= (user_s * 0.75).max(MIN_CROSSFADE_S) - 0.01
                && actual_s <= (user_s * 1.25).min(MAX_CROSSFADE_S) + 0.01,
            "duration {actual_s:.3}s exceeded ±25% of user {user_s:.1}s"
        );
    }
}

#[test]
fn gapless_continuous_and_short_tracks_behave_per_spec() {
    let mut hints_a = make_click_hints("live-1", 180.0, 120.0, 0.9, IntroKind::Full, OutroKind::Hard);
    let mut hints_b = make_click_hints("live-2", 180.0, 120.0, 0.9, IntroKind::Full, OutroKind::Hard);
    hints_a.gapless_group_id = Some("album-live-01".to_string());
    hints_b.gapless_group_id = Some("album-live-01".to_string());

    let gapless = plan_transition(PlanRequest {
        plan_id: 20,
        out_track: track_info(180.0, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&hints_a),
        hints_in: Some(&hints_b),
        settings: CrossfadeSettings::default(),
        config: PlannerConfig::default(),
    });
    assert!(gapless.plan.skip_crossfade);
    assert_eq!(gapless.plan.len_frames, 0);
    assert_eq!(
        gapless.diagnostics.skip_reason,
        Some(SkipReason::GaplessOrContinuousMix)
    );

    // Very short track (3.5 s) -> skip crossfade.
    let short_hints = make_click_hints("interlude", 3.5, 120.0, 0.5, IntroKind::Sparse, OutroKind::Fade);
    let very_short = plan_transition(PlanRequest {
        plan_id: 21,
        out_track: track_info(3.5, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&short_hints),
        hints_in: Some(&make_click_hints("next", 180.0, 120.0, 0.8, IntroKind::Sparse, OutroKind::Fade)),
        settings: CrossfadeSettings {
            duration_s: 8.0,
            ..CrossfadeSettings::default()
        },
        config: PlannerConfig::default(),
    });
    assert!(very_short.plan.skip_crossfade);
    assert_eq!(
        very_short.diagnostics.skip_reason,
        Some(SkipReason::TrackTooShort)
    );

    // Moderately short track (9 s with 8 s requested) -> shrinks cleanly and flags diagnostic.
    let med_short_hints = make_click_hints("skit-9s", 9.0, 120.0, 0.4, IntroKind::Sparse, OutroKind::Fade);
    let shrunk = plan_transition(PlanRequest {
        plan_id: 22,
        out_track: track_info(9.0, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&med_short_hints),
        hints_in: Some(&make_click_hints("next2", 180.0, 120.0, 0.8, IntroKind::Sparse, OutroKind::Fade)),
        settings: CrossfadeSettings {
            duration_s: 8.0,
            ..CrossfadeSettings::default()
        },
        config: PlannerConfig::default(),
    });
    assert!(!shrunk.plan.skip_crossfade);
    assert!(shrunk.diagnostics.duration_shrunk_for_short_track);
    let shrunk_s = (shrunk.plan.len_frames as f64) / f64::from(SR);
    assert!(shrunk_s < 4.0 && shrunk_s >= 0.75);
}

#[test]
fn missing_hints_never_block_and_return_default_plan() {
    let outcome = plan_transition(PlanRequest {
        plan_id: 30,
        out_track: track_info(180.0, 2),
        in_track: track_info(200.0, 2),
        hints_out: None,
        hints_in: None,
        settings: CrossfadeSettings {
            duration_s: 6.0,
            ..CrossfadeSettings::default()
        },
        config: PlannerConfig::default(),
    });

    assert!(!outcome.plan.skip_crossfade);
    assert_eq!(outcome.plan.planned_by, PlannedBy::Default);
    assert_eq!(outcome.plan.curve, CurveLaw::EqualPower);
    assert_eq!(outcome.plan.len_frames, 6 * u64::from(SR));
}

#[test]
fn vocal_overlap_penalty_shortens_overlap_and_repeat_one_uses_equal_gain() {
    let mut loud_out = make_click_hints("a-loud", 180.0, 120.0, 0.4, IntroKind::Full, OutroKind::Hard);
    // Keep A loud all the way to the end.
    loud_out.energy.tail_rms_db = vec![-10.0; 120];
    let vocal_in = make_click_hints("b-vocal", 180.0, 120.0, 0.4, IntroKind::Vocal, OutroKind::Fade);
    let sparse_in = make_click_hints("b-sparse", 180.0, 120.0, 0.4, IntroKind::Sparse, OutroKind::Fade);

    let vocal_plan = plan_transition(PlanRequest {
        plan_id: 40,
        out_track: track_info(180.0, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&loud_out),
        hints_in: Some(&vocal_in),
        settings: CrossfadeSettings {
            duration_s: 8.0,
            ..CrossfadeSettings::default()
        },
        config: PlannerConfig::default(),
    });
    let sparse_plan = plan_transition(PlanRequest {
        plan_id: 41,
        out_track: track_info(180.0, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&loud_out),
        hints_in: Some(&sparse_in),
        settings: CrossfadeSettings {
            duration_s: 8.0,
            ..CrossfadeSettings::default()
        },
        config: PlannerConfig::default(),
    });

    assert!(
        vocal_plan.plan.len_frames <= sparse_plan.plan.len_frames,
        "vocal overlap should prefer equal or shorter crossfade duration"
    );

    // Repeat-one (same content_id) automatically chooses EqualGain (linear) for correlated material.
    let repeat_plan = plan_transition(PlanRequest {
        plan_id: 42,
        out_track: track_info(180.0, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&sparse_in),
        hints_in: Some(&sparse_in),
        settings: CrossfadeSettings::default(),
        config: PlannerConfig::default(),
    });
    assert_eq!(repeat_plan.plan.curve, CurveLaw::EqualGain);
}

#[test]
fn ring_outro_preserves_reverb_tail_and_optional_tempo_ramp_respects_6_percent_bound() {
    let mut ring_a = make_click_hints("ring-a", 180.0, 120.0, 0.92, IntroKind::Sparse, OutroKind::Ring);
    ring_a.trim.lead_out_s = 2.5;
    let hints_b = make_click_hints("in-b", 180.0, 124.0, 0.92, IntroKind::Sparse, OutroKind::Fade);

    let cfg = PlannerConfig {
        enable_tempo_ramp: true,
        ..PlannerConfig::default()
    };

    let outcome = plan_transition(PlanRequest {
        plan_id: 50,
        out_track: track_info(180.0, 12),
        in_track: track_info(180.0, 12),
        hints_out: Some(&ring_a),
        hints_in: Some(&hints_b),
        settings: CrossfadeSettings {
            duration_s: 6.0,
            ..CrossfadeSettings::default()
        },
        config: cfg,
    });

    assert!(outcome.diagnostics.ring_tail_preserved);
    let ramp = outcome
        .plan
        .tempo_ramp
        .expect("tempo ramp should engage when explicitly enabled for 120->124 BPM");
    assert!((ramp.start_ratio - (120.0 / 124.0) as f32).abs() < 1e-4);
    assert!((ramp.end_ratio - 1.0).abs() < 1e-6);
    assert!(ramp.max_deviation_ratio <= MAX_TEMPO_RAMP_DEVIATION + 1e-6);

    // Out-of-bounds tempo ramp clamps strictly to ±6%.
    let clamped = clamp_tempo_ramp(TempoRampPlan {
        start_ratio: 1.25,
        end_ratio: 0.70,
        max_deviation_ratio: 0.20,
    });
    assert!((clamped.start_ratio - 1.06).abs() < 1e-6);
    assert!((clamped.end_ratio - 0.94).abs() < 1e-6);

    // Verify off-RT WSOLA preserves 12-channel (7.1.4) inter-channel gain ratios & stays NaN-free.
    let output_frames = SR as usize; // 1.0 s
    let in_frames = estimate_input_frames_for_ramp(output_frames, ramp) + 2048;
    let mut base = vec![0.0_f32; in_frames];
    for (i, s) in base.iter_mut().enumerate() {
        let t = (i as f32) / (SR as f32);
        *s = 0.5 * (2.0 * PI * 220.0 * t).sin();
    }
    let ch_scales: [f32; 12] = [1.0, 0.8, 0.6, 0.3, 0.5, 0.4, 0.35, 0.25, 0.2, 0.15, 0.1, 0.05];
    let planes_owned: Vec<Vec<f32>> = ch_scales
        .iter()
        .map(|&g| base.iter().map(|&s| s * g).collect())
        .collect();
    let plane_refs: Vec<&[f32]> = planes_owned.iter().map(Vec::as_slice).collect();

    let stretcher = WsolaTimeStretcher::for_sample_rate(SR);
    let stretched = stretcher.stretch_planar(&plane_refs, output_frames, ramp);
    assert_eq!(stretched.len(), 12);
    for (ch_idx, ch) in stretched.iter().enumerate() {
        assert_eq!(ch.len(), output_frames);
        for &v in ch {
            assert!(v.is_finite());
        }
        // Every channel must remain strictly proportional to channel 0 (spatial ILD/phase invariant).
        let scale = ch_scales[ch_idx];
        for (i, (&s0, &sc)) in stretched[0].iter().zip(ch.iter()).enumerate() {
            assert!(
                (sc - s0 * scale).abs() < 1e-5,
                "WSOLA broke inter-channel proportionality on ch {ch_idx} sample {i}"
            );
        }
    }
}

#[test]
fn octave_candidate_resolves_half_time_track_against_double_time_partner() {
    let mut half_a = make_click_hints("half-60", 180.0, 60.0, 0.85, IntroKind::Sparse, OutroKind::Fade);
    half_a.tempo.tail.candidates = vec![
        TempoCandidate {
            bpm: 60.0,
            confidence: 0.85,
        },
        TempoCandidate {
            bpm: 120.0,
            confidence: 0.72,
        },
    ];
    let full_b = make_click_hints("full-122", 180.0, 122.0, 0.90, IntroKind::Sparse, OutroKind::Fade);

    let outcome = plan_transition(PlanRequest {
        plan_id: 60,
        out_track: track_info(180.0, 2),
        in_track: track_info(180.0, 2),
        hints_out: Some(&half_a),
        hints_in: Some(&full_b),
        settings: CrossfadeSettings::default(),
        config: PlannerConfig::default(),
    });

    assert!(outcome.diagnostics.beat_aligned);
    assert_eq!(outcome.diagnostics.matched_bpm_out, Some(120.0));
    assert_eq!(outcome.diagnostics.matched_bpm_in, Some(122.0));
    assert!(outcome.diagnostics.anchor_phase_error_ms.unwrap_or(99.0) < 10.0);
}
