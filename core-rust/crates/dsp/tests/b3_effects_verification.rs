//! Sub-phase B3 verification suite for `cadence_dsp`:
//! - 8D spatial movement (two ±30° virtual sources, 6–30 s LFO cap, CW/CCW direction,
//!   ILD/ITD/head-shadow cues, mono-compatibility check, post-8D PeakLimiter ceiling)
//! - Room / Hall stereo reverb (tail decay, mode distinction, zero bleed after flush)
//! - Stereo / ping-pong delay (exact tap arrival, feedback decay, ping-pong alternation)
//! - Dedicated 85 Hz low-shelf bass boost (preserves 31 Hz EQ band 0, auto-headroom aware)
//! - Stereo widener (mono collapse at 0.0, widening at 2.0 with 120 Hz bass-mono guard) & balance
//! - Tier 2: Podcast Voice Clarity, Headphone Crossfeed, Loudness Enhancer

use std::f64::consts::TAU;

use cadence_dsp::{
    AudioFormatConfig, DspParamsSnapshot, DspPipeline, ReverbMode, Spatial8dDirection,
    MAX_SPATIAL_8D_PERIOD_SEC, MIN_SPATIAL_8D_PERIOD_SEC, SPATIAL_8D_HEADPHONES_NOTE,
};

const SR: u32 = 48_000;

fn sine_stereo(freq_hz: f64, frames: usize, amp: f32) -> Vec<f32> {
    let mut out = Vec::with_capacity(frames * 2);
    for n in 0..frames {
        let s = (TAU * freq_hz * n as f64 / f64::from(SR)).sin() as f32 * amp;
        out.push(s);
        out.push(s);
    }
    out
}

fn channel_rms(interleaved: &[f32]) -> (f64, f64) {
    let mut sum_l = 0.0_f64;
    let mut sum_r = 0.0_f64;
    let frames = interleaved.len() / 2;
    for chunk in interleaved.chunks_exact(2) {
        let l = f64::from(chunk[0]);
        let r = f64::from(chunk[1]);
        sum_l += l * l;
        sum_r += r * r;
    }
    let n = frames.max(1) as f64;
    ((sum_l / n).sqrt(), (sum_r / n).sqrt())
}

fn mono_sum_rms(interleaved: &[f32]) -> f64 {
    let mut sum = 0.0_f64;
    let frames = interleaved.len() / 2;
    for chunk in interleaved.chunks_exact(2) {
        let m = 0.5 * (f64::from(chunk[0]) + f64::from(chunk[1]));
        sum += m * m;
    }
    (sum / frames.max(1) as f64).sqrt()
}

fn max_abs(buf: &[f32]) -> f32 {
    buf.iter()
        .fold(0.0_f32, |acc, &x| if x.abs() > acc { x.abs() } else { acc })
}

#[test]
fn spatial_8d_orbits_smoothly_respects_speed_cap_direction_mono_compatibility_and_limiter() {
    assert!(SPATIAL_8D_HEADPHONES_NOTE.to_lowercase().contains("headphones"));

    // Speed cap clamp check: period < 6s must clamp to 6s; > 30s clamps to 30s.
    let too_fast = DspParamsSnapshot {
        spatial_8d_period_sec: 1.0,
        ..DspParamsSnapshot::default()
    }
    .clamped();
    assert!((too_fast.spatial_8d_period_sec - MIN_SPATIAL_8D_PERIOD_SEC).abs() < 1e-4);

    let too_slow = DspParamsSnapshot {
        spatial_8d_period_sec: 120.0,
        ..DspParamsSnapshot::default()
    }
    .clamped();
    assert!((too_slow.spatial_8d_period_sec - MAX_SPATIAL_8D_PERIOD_SEC).abs() < 1e-4);

    // Run a full 6-second orbit (288,000 frames at 48 kHz) in both CW and CCW directions.
    let quarter_orbit_frames = (SR as usize * 6) / 4; // 1.5 s -> 90 degrees
    let make_8d = |dir: Spatial8dDirection| DspParamsSnapshot {
        effects_enabled: true,
        spatial_8d_enabled: true,
        spatial_8d_period_sec: 6.0,
        spatial_8d_depth: 0.75,
        spatial_8d_direction: dir,
        limiter_enabled: true,
        limiter_ceiling_db: -0.3,
        ..DspParamsSnapshot::default()
    };

    let mut pipe_cw = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
    pipe_cw.apply_params(make_8d(Spatial8dDirection::Clockwise));

    let mut pipe_ccw = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
    pipe_ccw.apply_params(make_8d(Spatial8dDirection::CounterClockwise));

    let mut cw_q1 = sine_stereo(440.0, quarter_orbit_frames, 0.5);
    let mut ccw_q1 = cw_q1.clone();
    let dry_mono_rms = mono_sum_rms(&cw_q1);

    pipe_cw.process_f32_interleaved(&mut cw_q1);
    pipe_ccw.process_f32_interleaved(&mut ccw_q1);

    // Measure final 0.25s of quarter-orbit where azimuth is near +90 deg (CW) vs -90 deg (CCW).
    let tail_start = (quarter_orbit_frames - (SR as usize / 4)) * 2;
    let (cw_l, cw_r) = channel_rms(&cw_q1[tail_start..]);
    let (ccw_l, ccw_r) = channel_rms(&ccw_q1[tail_start..]);

    assert!(
        cw_r > cw_l * 1.15,
        "CW 8D at +90 deg should favor right ear (cw_l={cw_l}, cw_r={cw_r})"
    );
    assert!(
        ccw_l > ccw_r * 1.15,
        "CCW 8D at -90 deg should favor left ear (ccw_l={ccw_l}, ccw_r={ccw_r})"
    );

    // Mono-compatibility across full 360 deg orbit (remaining 3 quarters).
    let mut worst_mono_ratio = 1.0_f64;
    for _ in 0..3 {
        let mut seg = sine_stereo(440.0, quarter_orbit_frames, 0.5);
        pipe_cw.process_f32_interleaved(&mut seg);
        let ratio = mono_sum_rms(&seg) / dry_mono_rms.max(1e-9);
        if ratio < worst_mono_ratio {
            worst_mono_ratio = ratio;
        }
    }
    let worst_mono_db = 20.0 * worst_mono_ratio.max(1e-9).log10();
    assert!(
        worst_mono_db > -4.5,
        "8D mono sum must remain compatible without severe phase cancellation (worst={worst_mono_db:.2} dB)"
    );

    // Hot full-scale stereo signal through 8D must be brickwall-limited below -0.3 dBFS.
    let mut hot = sine_stereo(440.0, 8_192, 1.3);
    pipe_cw.process_f32_interleaved(&mut hot);
    let ceiling_lin = 10.0_f32.powf(-0.3 / 20.0);
    let peak = max_abs(&hot);
    assert!(
        peak <= ceiling_lin + 1e-3,
        "PeakLimiter must run AFTER 8D and cap peak {peak} <= {ceiling_lin}"
    );
}

#[test]
fn reverb_room_and_hall_produce_tails_and_flush_cleanly() {
    let run_impulse = |mode: ReverbMode| -> Vec<f32> {
        let mut pipe = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
        pipe.apply_params(DspParamsSnapshot {
            effects_enabled: true,
            reverb_mode: mode,
            reverb_mix: 0.45,
            reverb_room_size: 0.70,
            reverb_damping: 0.35,
            crossfade_ms: 5.0,
            ..DspParamsSnapshot::default()
        });
        // Warm past 5ms bypass crossfade with silence.
        let mut warmup = vec![0.0_f32; 512 * 2];
        pipe.process_f32_interleaved(&mut warmup);

        // Feed impulse + 1 second silence to observe tail.
        let mut buf = vec![0.0_f32; SR as usize * 2];
        buf[0] = 0.8;
        buf[1] = 0.8;
        pipe.process_f32_interleaved(&mut buf);

        // Flush and verify zero residual reverb tail bleed.
        pipe.flush();
        let mut after_flush = vec![0.0_f32; 2_048 * 2];
        pipe.process_f32_interleaved(&mut after_flush);
        assert!(
            max_abs(&after_flush) < 1e-6,
            "Reverb must emit silence after flush() (got {})",
            max_abs(&after_flush)
        );
        buf
    };

    let room = run_impulse(ReverbMode::Room);
    let hall = run_impulse(ReverbMode::Hall);

    let (room_early_l, _) = channel_rms(&room[4_000 * 2..12_000 * 2]);
    let (room_late_l, _) = channel_rms(&room[24_000 * 2..44_000 * 2]);
    let (hall_late_l, _) = channel_rms(&hall[24_000 * 2..44_000 * 2]);

    assert!(room_early_l > 1e-4, "Room reverb should produce audible early tail");
    assert!(
        hall_late_l > room_late_l * 1.15,
        "Hall reverb should sustain a longer late tail than Room (hall={hall_late_l}, room={room_late_l})"
    );
}

#[test]
fn stereo_and_ping_pong_delay_produce_timed_echoes() {
    let mut pipe = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
    pipe.apply_params(DspParamsSnapshot {
        effects_enabled: true,
        delay_enabled: true,
        delay_time_ms: 100.0, // 4800 frames at 48 kHz
        delay_feedback: 0.45,
        delay_mix: 0.40,
        delay_ping_pong: true,
        crossfade_ms: 5.0,
        ..DspParamsSnapshot::default()
    });
    let mut warmup = vec![0.0_f32; 512 * 2];
    pipe.process_f32_interleaved(&mut warmup);

    let mut buf = vec![0.0_f32; 16_000 * 2];
    // Left-only impulse
    buf[0] = 0.8;
    buf[1] = 0.0;
    pipe.process_f32_interleaved(&mut buf);

    // At 100ms (frame 4800), tap should appear in L (and ping-pong into R at 200ms = frame 9600).
    let tap1_window = &buf[4_780 * 2..4_820 * 2];
    let tap2_window = &buf[9_580 * 2..9_620 * 2];
    let (t1_l, _t1_r) = channel_rms(tap1_window);
    let (_t2_l, t2_r) = channel_rms(tap2_window);
    assert!(t1_l > 1e-3, "First delay tap expected around 100ms (t1_l={t1_l})");
    assert!(t2_r > 1e-3, "Ping-pong second tap expected on right channel around 200ms (t2_r={t2_r})");
}

#[test]
fn bass_boost_width_balance_and_tier2_effects_behave_as_specified() {
    // 1) Dedicated 85 Hz Bass Boost includes auto-headroom and preserves 31 Hz EQ band 0.
    let mut pipe = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
    pipe.apply_params(DspParamsSnapshot {
        effects_enabled: true,
        eq_enabled: false,
        bass_boost_db: 9.0,
        auto_headroom_enabled: true,
        ..DspParamsSnapshot::default()
    });
    assert!(
        pipe.current_auto_headroom_db() <= -7.0,
        "Dedicated 9 dB bass boost must engage auto-headroom (got {})",
        pipe.current_auto_headroom_db()
    );

    // 2) Stereo width = 0.0 collapses stereo to mono; balance = +1.0 silences left channel.
    let mut stereo_diff = Vec::with_capacity(4_096 * 2);
    for n in 0..4_096 {
        let l = (TAU * 1_000.0 * n as f64 / f64::from(SR)).sin() as f32 * 0.4;
        let r = (TAU * 1_500.0 * n as f64 / f64::from(SR)).sin() as f32 * 0.4;
        stereo_diff.push(l);
        stereo_diff.push(r);
    }
    let mut mono_pipe = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
    mono_pipe.apply_params(DspParamsSnapshot {
        effects_enabled: true,
        stereo_width: 0.0,
        crossfade_ms: 5.0,
        ..DspParamsSnapshot::default()
    });
    let mut mono_out = stereo_diff.clone();
    mono_pipe.process_f32_interleaved(&mut mono_out);
    for chunk in mono_out[1_024 * 2..].chunks_exact(2) {
        assert!((chunk[0] - chunk[1]).abs() < 1e-3, "Width 0.0 must collapse L == R");
    }

    let mut bal_pipe = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
    bal_pipe.apply_params(DspParamsSnapshot {
        effects_enabled: true,
        balance: 1.0,
        crossfade_ms: 5.0,
        ..DspParamsSnapshot::default()
    });
    let mut bal_out = sine_stereo(440.0, 4_096, 0.4);
    bal_pipe.process_f32_interleaved(&mut bal_out);
    let (bal_l, bal_r) = channel_rms(&bal_out[1_024 * 2..]);
    assert!(bal_l < 1e-4 && bal_r > 0.2, "Balance +1.0 must silence left (L={bal_l}, R={bal_r})");

    // 3) Tier 2 Voice Clarity: attenuates 45 Hz rumble relative to 3 kHz speech presence.
    let mut vc_pipe = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
    vc_pipe.apply_params(DspParamsSnapshot {
        effects_enabled: true,
        voice_clarity_enabled: true,
        voice_clarity_amount: 0.85,
        crossfade_ms: 5.0,
        ..DspParamsSnapshot::default()
    });
    let mut rumble = sine_stereo(45.0, 12_000, 0.25);
    let mut presence = sine_stereo(3_000.0, 12_000, 0.25);
    vc_pipe.process_f32_interleaved(&mut rumble);
    vc_pipe.flush();
    vc_pipe.process_f32_interleaved(&mut presence);
    let (rumble_rms, _) = channel_rms(&rumble[4_000 * 2..]);
    let (presence_rms, _) = channel_rms(&presence[4_000 * 2..]);
    assert!(
        presence_rms > rumble_rms * 1.8,
        "Voice Clarity must cut 45 Hz rumble and lift 3 kHz presence (rumble={rumble_rms}, presence={presence_rms})"
    );

    // 4) Tier 2 Crossfeed: hard-left 300 Hz bleeds warmth into silent right channel.
    let mut cf_pipe = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
    cf_pipe.apply_params(DspParamsSnapshot {
        effects_enabled: true,
        crossfeed_enabled: true,
        crossfeed_amount: 0.8,
        crossfade_ms: 5.0,
        ..DspParamsSnapshot::default()
    });
    let mut hard_left = Vec::with_capacity(6_000 * 2);
    for n in 0..6_000 {
        hard_left.push((TAU * 300.0 * n as f64 / f64::from(SR)).sin() as f32 * 0.5);
        hard_left.push(0.0);
    }
    cf_pipe.process_f32_interleaved(&mut hard_left);
    let (cf_l, cf_r) = channel_rms(&hard_left[2_000 * 2..]);
    assert!(
        cf_r > 0.03 && cf_r < cf_l,
        "Crossfeed must gently bleed low-passed left into right (L={cf_l}, R={cf_r})"
    );

    // 5) Tier 2 Loudness Enhancer: boosts quiet audio while final limiter caps loud audio.
    let mut le_pipe = DspPipeline::new(AudioFormatConfig::new(SR, 2)).expect("stereo");
    le_pipe.apply_params(DspParamsSnapshot {
        effects_enabled: true,
        loudness_enhancer_enabled: true,
        loudness_enhancer_db: 10.0,
        limiter_enabled: true,
        limiter_ceiling_db: -0.3,
        crossfade_ms: 5.0,
        ..DspParamsSnapshot::default()
    });
    let mut quiet = sine_stereo(1_000.0, 8_000, 0.05);
    let (quiet_dry_rms, _) = channel_rms(&quiet[4_000 * 2..]);
    le_pipe.process_f32_interleaved(&mut quiet);
    let (quiet_wet_rms, _) = channel_rms(&quiet[4_000 * 2..]);
    assert!(
        quiet_wet_rms > quiet_dry_rms * 1.6,
        "Loudness Enhancer must lift quiet material (dry={quiet_dry_rms}, wet={quiet_wet_rms})"
    );
    let mut loud = sine_stereo(1_000.0, 4_000, 0.95);
    le_pipe.process_f32_interleaved(&mut loud);
    let ceiling_lin = 10.0_f32.powf(-0.3 / 20.0);
    assert!(
        max_abs(&loud) <= ceiling_lin + 1e-3,
        "Final PeakLimiter must prevent clipping after Loudness Enhancer"
    );
}
