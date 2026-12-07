//! Automated unit & property tests for Requirement R4: Spatial audio integration,
//! channel-layout matrices, stereo-width continuity, reverb tail ring-out, and
//! endpoint spatial-cue exactness.

use std::f32::consts::FRAC_1_SQRT_2;
use std::f64::consts::PI;

use cadence_crossfade::{
    apply_mid_side_gain_in_place, build_layout_matrix, db_to_linear_f64,
    eval_stereo_width_side_gains, measure_stereo_width, select_common_layout, ChannelLayout,
    CurveLaw, IncomingSlice, LfeDownmixPolicy, LowBandPolicy, NoOpSpatialRenderer, PlanarView,
    PlanarViewMut, PlannedBy, SpatialCrossfadePipeline, SpatialOutputMode, SpatialRenderer,
    StereoWidthConfig, TransitionPlan, TransitionState,
};
use proptest::prelude::*;

const SR: u32 = 48_000;

/// Stateful mock virtualizer with a 1-pole reverb/HRTF tail and call counter.
struct StatefulTestSpatializer {
    decay: f32,
    state: Vec<f32>,
    calls: usize,
    resets: usize,
}

impl StatefulTestSpatializer {
    fn new(channels: usize, decay: f32) -> Self {
        Self {
            decay,
            state: vec![0.0_f32; channels],
            calls: 0,
            resets: 0,
        }
    }
}

impl SpatialRenderer for StatefulTestSpatializer {
    fn process_in_place(&mut self, bus: &mut PlanarViewMut<'_, '_>) {
        self.calls += 1;
        for (ch, st) in bus.planes_mut().iter_mut().zip(self.state.iter_mut()) {
            for s in ch.iter_mut() {
                let y = *s + self.decay * *st;
                *st = y;
                *s = y;
            }
        }
    }
}

#[test]
fn common_layout_selection_is_deterministic_and_respects_sink_cap() {
    assert_eq!(
        select_common_layout(ChannelLayout::Stereo, ChannelLayout::Surround51, ChannelLayout::Bed714),
        ChannelLayout::Surround51
    );
    assert_eq!(
        select_common_layout(ChannelLayout::Surround51, ChannelLayout::Bed714, ChannelLayout::Bed714),
        ChannelLayout::Bed714
    );
    assert_eq!(
        select_common_layout(ChannelLayout::Surround51, ChannelLayout::Bed714, ChannelLayout::Stereo),
        ChannelLayout::Stereo
    );
    assert_eq!(
        select_common_layout(ChannelLayout::Mono, ChannelLayout::Stereo, ChannelLayout::Bed714),
        ChannelLayout::Stereo
    );
}

#[test]
fn stereo_up_placement_never_synthesizes_fake_surround_or_heights() {
    for target in [
        ChannelLayout::Quad,
        ChannelLayout::Surround51,
        ChannelLayout::Surround71,
        ChannelLayout::Bed714,
    ] {
        let m = build_layout_matrix(ChannelLayout::Stereo, target, LfeDownmixPolicy::Exclude);
        assert_eq!(m.in_channels(), 2);
        assert_eq!(m.out_channels(), target.channels());
        assert!((m.coeff(0, 0) - 1.0).abs() < 1e-7);
        assert!((m.coeff(1, 1) - 1.0).abs() < 1e-7);
        assert!(m.coeff(0, 1).abs() < 1e-7);
        assert!(m.coeff(1, 0).abs() < 1e-7);
        for out_ch in 2..target.channels() {
            assert_eq!(
                m.coeff(out_ch, 0),
                0.0,
                "fake surround leaked from L to ch {out_ch} in {target:?}"
            );
            assert_eq!(
                m.coeff(out_ch, 1),
                0.0,
                "fake surround leaked from R to ch {out_ch} in {target:?}"
            );
        }
    }
}

#[test]
fn downmix_matrices_match_itu_r_bs775_3_and_bs2051_3_coefficients() {
    // ITU-R BS.775-3 5.1 -> Stereo (LFE excluded by default).
    let m51 = build_layout_matrix(
        ChannelLayout::Surround51,
        ChannelLayout::Stereo,
        LfeDownmixPolicy::Exclude,
    );
    assert!((m51.coeff(0, 0) - 1.0).abs() < 1e-6); // L -> L
    assert!((m51.coeff(0, 2) - FRAC_1_SQRT_2).abs() < 1e-6); // C -> L (-3.01 dB)
    assert!((m51.coeff(0, 3) - 0.0).abs() < 1e-7); // LFE excluded
    assert!((m51.coeff(0, 4) - FRAC_1_SQRT_2).abs() < 1e-6); // Ls -> L (-3.01 dB)
    assert!((m51.coeff(1, 1) - 1.0).abs() < 1e-6); // R -> R
    assert!((m51.coeff(1, 2) - FRAC_1_SQRT_2).abs() < 1e-6); // C -> R (-3.01 dB)
    assert!((m51.coeff(1, 5) - FRAC_1_SQRT_2).abs() < 1e-6); // Rs -> R (-3.01 dB)

    // Explicit attenuated LFE downmix (-10 dB split -3 dB per L/R channel).
    let m51_lfe = build_layout_matrix(
        ChannelLayout::Surround51,
        ChannelLayout::Stereo,
        LfeDownmixPolicy::IncludeAttenuatedDb(-10.0),
    );
    let expected_lfe = (db_to_linear_f64(-10.0) * std::f64::consts::FRAC_1_SQRT_2) as f32;
    assert!((m51_lfe.coeff(0, 3) - expected_lfe).abs() < 1e-6);
    assert!((m51_lfe.coeff(1, 3) - expected_lfe).abs() < 1e-6);

    // ITU-R BS.2051-3 7.1.4 -> Stereo (Ltf at -3.01 dB, Ltr at -6.02 dB = 0.5).
    let m714 = build_layout_matrix(
        ChannelLayout::Bed714,
        ChannelLayout::Stereo,
        LfeDownmixPolicy::Exclude,
    );
    assert!((m714.coeff(0, 8) - FRAC_1_SQRT_2).abs() < 1e-6);
    assert!((m714.coeff(0, 10) - 0.5).abs() < 1e-6);
    assert!((m714.coeff(1, 9) - FRAC_1_SQRT_2).abs() < 1e-6);
    assert!((m714.coeff(1, 11) - 0.5).abs() < 1e-6);
}

#[test]
fn spatial_renderer_runs_once_post_mix_never_resets_and_is_bypassed_for_platform_spatializer() {
    // 1. SoftwareVirtualizer mode: renderer runs ONCE per mixed block and never resets on completion,
    // allowing Track A's spatial reverb tail to ring out smoothly into Track B.
    let renderer = StatefulTestSpatializer::new(6, 0.995);
    let mut pipe = SpatialCrossfadePipeline::new(
        SR,
        ChannelLayout::Surround51,
        SpatialOutputMode::SoftwareVirtualizer,
        LfeDownmixPolicy::Exclude,
        renderer,
    )
    .expect("valid 5.1 pipeline");

    // Mix Stereo track A into 5.1 track B on a 5.1 common bed.
    let common = pipe
        .set_track_layouts(
            ChannelLayout::Stereo,
            ChannelLayout::Surround51,
            ChannelLayout::Surround51,
        )
        .expect("layout change");
    assert_eq!(common, ChannelLayout::Surround51);

    pipe.mixer_mut().arm_plan(TransitionPlan {
        plan_id: 1,
        start_frame_out: 0,
        start_frame_in: 0,
        len_frames: 256,
        curve: CurveLaw::EqualPower,
        low_policy: LowBandPolicy::FullBand,
        tempo_ramp: None,
        gain_out_db: 0.0,
        gain_in_db: 0.0,
        planned_by: PlannedBy::Hints,
        skip_crossfade: false,
    });

    // Impulse on Track A L/R at frame 0; Track B silent so we can observe reverb tail ringing past p=1!
    let mut a_l = vec![0.0_f32; 512];
    let mut a_r = vec![0.0_f32; 512];
    a_l[0] = 0.5;
    a_r[0] = -0.5;
    let b_planes = vec![vec![0.0_f32; 512]; 6];
    let b_refs: Vec<&[f32]> = b_planes.iter().map(Vec::as_slice).collect();
    let mut out_planes = vec![vec![0.0_f32; 512]; 6];

    {
        let mut out_refs: Vec<&mut [f32]> = out_planes.iter_mut().map(Vec::as_mut_slice).collect();
        let res = pipe
            .process_planar(
                PlanarView::new(&[&a_l[..], &a_r[..]]).expect("a"),
                Some(IncomingSlice {
                    audio: PlanarView::new(&b_refs).expect("b"),
                    available_frames: 512,
                }),
                &mut PlanarViewMut::new(&mut out_refs).expect("o"),
                None,
            )
            .expect("process");
        assert!(res.fade_completed_in_block);
        assert_eq!(res.state, TransitionState::Completed);
    }

    assert_eq!(pipe.renderer().calls, 1, "renderer must run ONCE on mixed block");
    assert_eq!(pipe.renderer().resets, 0, "renderer state must never reset");
    // Reverb tail from A's frame-0 impulse must continue ringing smoothly past frame 256 (p=1)!
    assert!(
        out_planes[0][300].abs() > 0.05,
        "reverb tail should ring continuously past fade end, got {}",
        out_planes[0][300]
    );
    // Stereo track A must never have leaked into C/LFE/Ls/Rs even through the virtualizer!
    for ch in 2..6 {
        assert!(out_planes[ch].iter().all(|&s| s == 0.0));
    }

    // 2. PlatformNativeBed mode (e.g., Android Spatializer API 32+): software renderer MUST NOT run.
    let renderer2 = StatefulTestSpatializer::new(6, 0.99);
    let mut platform_pipe = SpatialCrossfadePipeline::new(
        SR,
        ChannelLayout::Surround51,
        SpatialOutputMode::PlatformNativeBed,
        LfeDownmixPolicy::Exclude,
        renderer2,
    )
    .expect("valid platform pipe");
    let a6 = vec![vec![0.25_f32; 128]; 6];
    let a6_refs: Vec<&[f32]> = a6.iter().map(Vec::as_slice).collect();
    let mut o6 = vec![vec![0.0_f32; 128]; 6];
    {
        let mut o6_refs: Vec<&mut [f32]> = o6.iter_mut().map(Vec::as_mut_slice).collect();
        platform_pipe
            .process_planar(
                PlanarView::new(&a6_refs).expect("a6"),
                None,
                &mut PlanarViewMut::new(&mut o6_refs).expect("o6"),
                None,
            )
            .expect("platform process");
    }
    assert_eq!(
        platform_pipe.renderer().calls,
        0,
        "PlatformNativeBed must NOT pre-virtualize"
    );
}

#[test]
fn stereo_width_continuity_measures_accurately_and_leaves_endpoints_exact() {
    let n = 4096usize;
    let mut s1 = vec![0.0_f32; n];
    let mut s2 = vec![0.0_f32; n];
    for i in 0..n {
        let t = (i as f64) / f64::from(SR);
        s1[i] = 0.5 * (2.0 * PI * 330.0 * t).sin() as f32;
        s2[i] = 0.5 * (2.0 * PI * 523.25 * t).sin() as f32;
    }

    let mono_est = measure_stereo_width(&s1, &s1);
    assert!(mono_est.valid);
    assert!((mono_est.correlation - 1.0).abs() < 1e-4);
    assert!(mono_est.width < 1e-4);

    let wide_est = measure_stereo_width(&s1, &s2);
    assert!(wide_est.valid);
    assert!(wide_est.correlation.abs() < 0.05);
    assert!((wide_est.width - 0.5).abs() < 0.05);

    let cfg = StereoWidthConfig {
        enabled: true,
        ..StereoWidthConfig::default()
    };
    // Exact unity endpoints at p=0 and p=1.
    assert_eq!(eval_stereo_width_side_gains(cfg, wide_est, mono_est, 0.0), (1.0, 1.0));
    assert_eq!(eval_stereo_width_side_gains(cfg, wide_est, mono_est, 1.0), (1.0, 1.0));

    // At p=0.5 transitioning from wide A to narrow B: A gently narrows (< 1.0), B gently widens (> 1.0).
    let (ga_mid, gb_mid) = eval_stereo_width_side_gains(cfg, wide_est, mono_est, 0.5);
    assert!(ga_mid < 1.0 && ga_mid >= cfg.min_side_cut);
    assert!(gb_mid > 1.0 && gb_mid <= cfg.max_side_boost);

    // Mid/Side unity no-op check.
    let mut l_copy = s1.clone();
    let mut r_copy = s2.clone();
    apply_mid_side_gain_in_place(&mut l_copy, &mut r_copy, 1.0);
    assert_eq!(l_copy, s1);
    assert_eq!(r_copy, s2);
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(32))]

    /// R4 Property Test: When one track's gain is 0 (p=0 or p=1), the output across
    /// every channel equals the single active track (after its normalization gain)
    /// within 1e-6 — proving spatial inter-channel level and phase cues are untouched.
    #[test]
    fn endpoint_spatial_cues_exact_within_1e6_across_layouts(
        layout_idx in 0usize..6,
        gain_a_db in -12.0_f32..-1.0,
        gain_b_db in -12.0_f32..-1.0,
        fade_len in 64u64..1024,
        block_size in 1usize..512,
    ) {
        let layout = match layout_idx {
            0 => ChannelLayout::Mono,
            1 => ChannelLayout::Stereo,
            2 => ChannelLayout::Quad,
            3 => ChannelLayout::Surround51,
            4 => ChannelLayout::Surround71,
            _ => ChannelLayout::Bed714,
        };
        let ch = layout.channels();
        let total = (fade_len as usize) + 64;

        let mut pipe = SpatialCrossfadePipeline::new(
            SR,
            layout,
            SpatialOutputMode::PlatformNativeBed,
            LfeDownmixPolicy::Exclude,
            NoOpSpatialRenderer,
        ).expect("pipeline");

        // Snap outgoing loudness so gain_a_db is already settled at frame 0.
        pipe.mixer_mut().set_outgoing_loudness_db(gain_a_db, true);
        pipe.mixer_mut().arm_plan(TransitionPlan {
            plan_id: 7,
            start_frame_out: 16,
            start_frame_in: 0,
            len_frames: fade_len,
            curve: CurveLaw::EqualPower,
            low_policy: LowBandPolicy::FullBand,
            tempo_ramp: None,
            gain_out_db: gain_a_db,
            gain_in_db: gain_b_db,
            planned_by: PlannedBy::Hints,
            skip_crossfade: false,
        });

        // Synthesize distinct per-channel amplitude (ILD) and phase offset (ITD) for A and B.
        let mut a_full = vec![vec![0.0_f32; total]; ch];
        let mut b_full = vec![vec![0.0_f32; total]; ch];
        for c in 0..ch {
            let amp_a = 0.25 * (1.0 - 0.05 * (c as f32));
            let amp_b = 0.22 * (0.5 + 0.04 * (c as f32));
            let phase_a = (c as f64) * 0.37;
            let phase_b = (c as f64) * 0.61 + 1.1;
            for i in 0..total {
                let t = (i as f64) / f64::from(SR);
                a_full[c][i] = amp_a * (2.0 * PI * 310.0 * t + phase_a).sin() as f32;
                b_full[c][i] = amp_b * (2.0 * PI * 470.0 * t + phase_b).sin() as f32;
            }
        }

        let mut out_full = vec![vec![0.0_f32; total]; ch];
        let mut pos = 0usize;
        let mut in_cursor = 0usize;
        while pos < total {
            let blk = (total - pos).min(block_size);
            let demand = pipe.mixer().incoming_frames_needed(blk);
            let mut b_blk = vec![vec![0.0_f32; blk]; ch];
            let avail = demand.frames_needed.min(total.saturating_sub(in_cursor));
            if avail > 0 {
                for c in 0..ch {
                    for j in 0..avail {
                        b_blk[c][demand.block_offset + j] = b_full[c][in_cursor + j];
                    }
                }
            }
            let a_refs: Vec<&[f32]> = a_full.iter().map(|p| &p[pos..pos + blk]).collect();
            let b_refs: Vec<&[f32]> = b_blk.iter().map(Vec::as_slice).collect();
            let mut o_blk = vec![vec![0.0_f32; blk]; ch];
            {
                let mut o_refs: Vec<&mut [f32]> = o_blk.iter_mut().map(Vec::as_mut_slice).collect();
                let res = pipe.process_planar(
                    PlanarView::new(&a_refs).expect("a"),
                    if demand.frames_needed > 0 {
                        Some(IncomingSlice {
                            audio: PlanarView::new(&b_refs).expect("b"),
                            available_frames: avail,
                        })
                    } else {
                        None
                    },
                    &mut PlanarViewMut::new(&mut o_refs).expect("o"),
                    None,
                ).expect("process");
                prop_assert_eq!(res.frames_processed, blk);
                prop_assert!(!res.incoming_underrun_detected);
                in_cursor += avail;
            }
            for c in 0..ch {
                out_full[c][pos..pos + blk].copy_from_slice(&o_blk[c]);
            }
            pos += blk;
        }

        let norm_a = db_to_linear_f64(f64::from(gain_a_db)) as f32;
        let norm_b = db_to_linear_f64(f64::from(gain_b_db)) as f32;

        // Endpoint p = 0 (frame 16): exact match to Track A * norm_a within 1e-6 on EVERY channel.
        for c in 0..ch {
            let expected = a_full[c][16] * norm_a;
            let got = out_full[c][16];
            prop_assert!(
                (got - expected).abs() <= 1e-6,
                "p=0 spatial cue error on ch {}: got {}, expected {}",
                c, got, expected
            );
        }

        // Endpoint p = 1 (frame 16 + fade_len - 1): exact match to Track B * norm_b within 1e-6 on EVERY channel.
        let end_frame = 16 + (fade_len as usize) - 1;
        let b_idx = (fade_len as usize) - 1;
        for c in 0..ch {
            let expected = b_full[c][b_idx] * norm_b;
            let got = out_full[c][end_frame];
            prop_assert!(
                (got - expected).abs() <= 1e-6,
                "p=1 spatial cue error on ch {}: got {}, expected {}",
                c, got, expected
            );
        }
    }
}
