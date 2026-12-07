//! Comprehensive DSP verification suite for `cadence_dsp`:
//! - Impulse-response DFT frequency response verification (`<= 0.1 dB`)
//! - Bit-exact bypass (`f32` & `i16`)
//! - Glitch-free bypass crossfade & preset switch discontinuity bounds
//! - NaN / Inf / denormal protection
//! - Sample-rate reconfiguration & `flush()` isolation
//! - Buffer-size invariance across `1..=8192` frames
//! - Auto-headroom + stereo-linked brickwall peak limiter ceiling
//! - Wait-free `AtomicDspParamBridge` consistency under concurrent publishing

use std::f64::consts::PI;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;

use cadence_dsp::{
    db_to_linear, AtomicDspParamBridge, AudioFormatConfig, DspError, DspParamsSnapshot,
    DspPipeline, EqBandParams, EqFilterKind, DEFAULT_BAND_Q, EQ_BAND_COUNT, EQ_BAND_FREQS_HZ,
};

/// Evaluates `|H(e^{j*2*pi*freq/sr})|` in dB directly from an impulse response via DFT.
fn impulse_response_magnitude_db(ir: &[f32], freq_hz: f64, sample_rate_hz: f64) -> f64 {
    let w = 2.0 * PI * freq_hz / sample_rate_hz;
    let mut re = 0.0_f64;
    let mut im = 0.0_f64;
    for (n, &sample) in ir.iter().enumerate() {
        let angle = w * (n as f64);
        let x = f64::from(sample);
        re += x * angle.cos();
        im -= x * angle.sin();
    }
    let mag = (re * re + im * im).sqrt().max(1e-12);
    20.0 * mag.log10()
}

#[test]
fn invalid_audio_format_returns_typed_errors() {
    assert_eq!(
        DspPipeline::new(AudioFormatConfig::new(4_000, 2)).unwrap_err(),
        DspError::InvalidSampleRate(4_000)
    );
    assert_eq!(
        DspPipeline::new(AudioFormatConfig::new(500_000, 2)).unwrap_err(),
        DspError::InvalidSampleRate(500_000)
    );
    assert_eq!(
        DspPipeline::new(AudioFormatConfig::new(48_000, 0)).unwrap_err(),
        DspError::UnsupportedChannelCount(0)
    );
    assert_eq!(
        DspPipeline::new(AudioFormatConfig::new(48_000, 6)).unwrap_err(),
        DspError::UnsupportedChannelCount(6)
    );
}

#[test]
fn eq_frequency_response_matches_analytical_within_0_1_db() {
    let cases: &[(u32, usize, EqFilterKind, f32, f32, f64)] = &[
        (48_000, 0, EqFilterKind::Peaking, 31.0, 6.0, 31.0),
        (48_000, 3, EqFilterKind::Peaking, 250.0, -6.0, 250.0),
        (48_000, 5, EqFilterKind::Peaking, 1_000.0, 9.0, 1_000.0),
        (48_000, 7, EqFilterKind::Peaking, 4_000.0, -8.5, 4_000.0),
        (48_000, 9, EqFilterKind::Peaking, 16_000.0, 5.0, 16_000.0),
        (44_100, 5, EqFilterKind::Peaking, 1_000.0, 6.0, 1_000.0),
        (48_000, 1, EqFilterKind::LowShelf, 120.0, 6.0, 25.0),
        (48_000, 8, EqFilterKind::HighShelf, 6_000.0, -6.0, 15_000.0),
    ];

    for &(sr, band_idx, kind, center_hz, gain_db, probe_hz) in cases {
        let mut pipeline =
            DspPipeline::new(AudioFormatConfig::new(sr, 1)).expect("valid mono format");
        let mut params = DspParamsSnapshot {
            effects_enabled: true,
            eq_enabled: true,
            auto_headroom_enabled: false,
            limiter_enabled: false,
            ..DspParamsSnapshot::default()
        };
        params.bands[band_idx] = EqBandParams {
            enabled: true,
            kind,
            freq_hz: center_hz,
            q: DEFAULT_BAND_Q,
            gain_db,
        };
        pipeline.apply_params_immediate(params);

        // Long impulse window ensures 31 Hz filter rings out cleanly (< -100 dB tail).
        let mut ir = vec![0.0_f32; 32_768];
        ir[0] = 1.0;
        pipeline.process_f32_interleaved(&mut ir);

        let measured_db = impulse_response_magnitude_db(&ir, probe_hz, f64::from(sr));
        let analytical_db = pipeline.target_eq_magnitude_db(probe_hz);
        let diff_analytical = (measured_db - analytical_db).abs();
        assert!(
            diff_analytical <= 0.1,
            "sr={sr} kind={kind:?} center={center_hz} probe={probe_hz}: measured={measured_db:.4} dB vs analytical={analytical_db:.4} dB (err={diff_analytical:.4} dB)"
        );

        if kind == EqFilterKind::Peaking {
            let diff_target = (measured_db - f64::from(gain_db)).abs();
            assert!(
                diff_target <= 0.1,
                "peaking center={center_hz}: measured={measured_db:.4} dB vs target={gain_db:.4} dB"
            );
        }
    }
}

#[test]
fn bypass_is_bit_exact_for_f32_and_i16() {
    let mut pipeline = DspPipeline::new(AudioFormatConfig::new(48_000, 2)).expect("valid stereo");
    assert!(pipeline.is_bit_exact_bypass());

    let original_f32: Vec<f32> = vec![
        0.0,
        -0.0,
        1.0,
        -1.0,
        0.123_456_79,
        -0.987_654_3,
        1e-20,
        -1e-30,
        0.5,
        -0.25,
    ];
    let mut buf_f32 = original_f32.clone();
    pipeline.process_f32_interleaved(&mut buf_f32);
    for (i, (&orig, &out)) in original_f32.iter().zip(buf_f32.iter()).enumerate() {
        assert_eq!(
            orig.to_bits(),
            out.to_bits(),
            "f32 bypass modified sample {i}: {orig} -> {out}"
        );
    }

    let original_i16: Vec<i16> = vec![i16::MIN, -12345, -1, 0, 1, 12345, i16::MAX, -42];
    let mut buf_i16 = original_i16.clone();
    pipeline.process_i16_interleaved(&mut buf_i16);
    assert_eq!(original_i16, buf_i16, "i16 bypass modified samples");
}

#[test]
fn bypass_toggle_and_preset_switch_have_no_step_clicks() {
    let sr = 48_000_u32;
    let mut pipeline = DspPipeline::new(AudioFormatConfig::new(sr, 2)).expect("valid stereo");

    // Generate continuous 440 Hz stereo sine wave (amp 0.35).
    let total_frames = 4_800; // 100 ms
    let mut samples = Vec::with_capacity(total_frames * 2);
    for n in 0..total_frames {
        let s = (0.35 * (2.0 * PI * 440.0 * (n as f64) / f64::from(sr)).sin()) as f32;
        samples.push(s);
        samples.push(s);
    }

    // Chunk 1 (0..1200): bypassed.
    pipeline.process_f32_interleaved(&mut samples[0..2400]);

    // Turn effects ON with strong +9 dB EQ at 500 Hz & 12 ms crossfade.
    let mut loud_preset = DspParamsSnapshot {
        effects_enabled: true,
        eq_enabled: true,
        auto_headroom_enabled: false,
        limiter_enabled: true,
        crossfade_ms: 12.0,
        ..DspParamsSnapshot::default()
    };
    loud_preset.bands[4].gain_db = 9.0;
    pipeline.apply_params(loud_preset);
    pipeline.process_f32_interleaved(&mut samples[2400..4800]);

    // Switch abruptly to a contrasting preset (-9 dB at 500 Hz, +9 dB at 250 Hz).
    let mut cut_preset = loud_preset;
    cut_preset.bands[3].gain_db = 9.0;
    cut_preset.bands[4].gain_db = -9.0;
    pipeline.apply_params(cut_preset);
    pipeline.process_f32_interleaved(&mut samples[4800..7200]);

    // Turn effects OFF (should smoothly ramp back to bit-exact dry).
    let mut bypass_params = cut_preset;
    bypass_params.effects_enabled = false;
    pipeline.apply_params(bypass_params);
    pipeline.process_f32_interleaved(&mut samples[7200..9600]);

    assert!(
        pipeline.is_bit_exact_bypass(),
        "pipeline should return to bit-exact bypass after 12 ms fade-out"
    );

    // Measure max frame-to-frame derivative across the entire waveform including all 3 transitions.
    // A 440 Hz sine wave at amp 1.0 has max per-sample slope ~2*pi*440/48000 = 0.0576.
    // An unsmoothed step click between dry (0.35) and +9 dB wet (~0.98) would jump > 0.50.
    let mut max_delta = 0.0_f32;
    for frame in 1..total_frames {
        let dl = (samples[frame * 2] - samples[(frame - 1) * 2]).abs();
        let dr = (samples[frame * 2 + 1] - samples[(frame - 1) * 2 + 1]).abs();
        max_delta = max_delta.max(dl).max(dr);
    }
    assert!(
        max_delta < 0.12,
        "detected audible step click during toggle/preset switch: max_delta={max_delta:.4}"
    );
}

#[test]
fn nan_inf_and_denormals_are_sanitized_and_flushed() {
    let mut pipeline = DspPipeline::new(AudioFormatConfig::new(48_000, 2)).expect("valid stereo");
    let mut params = DspParamsSnapshot {
        effects_enabled: true,
        eq_enabled: true,
        limiter_enabled: true,
        ..DspParamsSnapshot::default()
    };
    params.bands[5].gain_db = 6.0;
    pipeline.apply_params_immediate(params);

    let mut samples = vec![
        f32::NAN,
        f32::INFINITY,
        f32::NEG_INFINITY,
        1e-40_f32,
        -1e-40_f32,
        0.5,
        -0.5,
        0.0,
    ];
    // Append 1024 zero frames to verify subnormal tail decays cleanly to zero.
    samples.resize(samples.len() + 2048, 0.0);

    pipeline.process_f32_interleaved(&mut samples);

    for (idx, &s) in samples.iter().enumerate() {
        assert!(s.is_finite(), "non-finite output at index {idx}: {s}");
        assert!(
            !s.is_subnormal(),
            "subnormal output leaked at index {idx}: {s:e}"
        );
    }
}

#[test]
fn sample_rate_reconfigure_and_flush_prevent_state_leakage() {
    let mut pipeline = DspPipeline::new(AudioFormatConfig::new(44_100, 2)).expect("valid stereo");
    let mut params = DspParamsSnapshot {
        effects_enabled: true,
        eq_enabled: true,
        auto_headroom_enabled: false,
        limiter_enabled: false,
        ..DspParamsSnapshot::default()
    };
    params.bands[5].gain_db = 6.0; // 1000 Hz peaking
    pipeline.apply_params_immediate(params);

    // Excite filter delay lines at 44.1 kHz.
    let mut burst = vec![0.8_f32; 256];
    pipeline.process_f32_interleaved(&mut burst);

    // Reconfigure to 96 kHz mono (recomputes coeffs & flushes state).
    pipeline
        .reconfigure(AudioFormatConfig::new(96_000, 1))
        .expect("reconfigure 96 kHz mono");

    // Silent input immediately after reconfigure must produce exact zeros (no ringing bleed).
    let mut silence = vec![0.0_f32; 256];
    pipeline.process_f32_interleaved(&mut silence);
    assert!(
        silence.iter().all(|&s| s == 0.0),
        "filter delay state leaked across reconfigure/flush"
    );

    // Verify 1 kHz peaking response at 96 kHz matches +6.0 dB within 0.1 dB.
    let mut ir = vec![0.0_f32; 16_384];
    ir[0] = 1.0;
    pipeline.process_f32_interleaved(&mut ir);
    let measured = impulse_response_magnitude_db(&ir, 1_000.0, 96_000.0);
    assert!(
        (measured - 6.0).abs() <= 0.1,
        "96 kHz 1 kHz response out of tolerance: {measured:.4} dB"
    );
}

#[test]
fn buffer_size_invariance_across_1_to_8192_frames() {
    let sr = 48_000_u32;
    let total_frames = 16_384_usize;
    let mut source = Vec::with_capacity(total_frames * 2);
    for n in 0..total_frames {
        let t = n as f64 / f64::from(sr);
        let l = (0.4 * (2.0 * PI * 220.0 * t).sin() + 0.25 * (2.0 * PI * 3_500.0 * t).sin()) as f32;
        let r = (0.35 * (2.0 * PI * 440.0 * t).cos() + 0.3 * (2.0 * PI * 1_200.0 * t).sin()) as f32;
        source.push(l);
        source.push(r);
    }

    let mut target_params = DspParamsSnapshot {
        effects_enabled: true,
        eq_enabled: true,
        preamp_db: 2.0,
        auto_headroom_enabled: true,
        limiter_enabled: true,
        limiter_ceiling_db: -0.3,
        crossfade_ms: 10.0,
        ..DspParamsSnapshot::default()
    };
    target_params.bands[1].gain_db = 5.5;
    target_params.bands[5].gain_db = -3.0;
    target_params.bands[8].gain_db = 4.5;

    // Reference: single monolithic call.
    let mut reference = source.clone();
    let mut ref_pipe = DspPipeline::new(AudioFormatConfig::new(sr, 2)).expect("valid stereo");
    ref_pipe.apply_params(target_params);
    ref_pipe.process_f32_interleaved(&mut reference);

    // Compare against arbitrary chunk sizes spanning 1..=8192 frames.
    let chunk_frame_sizes = [1usize, 2, 3, 7, 16, 64, 127, 256, 512, 1024, 4096, 8192];
    for &chunk_frames in &chunk_frame_sizes {
        let mut chunked = source.clone();
        let mut pipe = DspPipeline::new(AudioFormatConfig::new(sr, 2)).expect("valid stereo");
        pipe.apply_params(target_params);

        let chunk_samples = chunk_frames * 2;
        let mut offset = 0;
        while offset < chunked.len() {
            let end = (offset + chunk_samples).min(chunked.len());
            pipe.process_f32_interleaved(&mut chunked[offset..end]);
            offset = end;
        }

        for (i, (&exp, &got)) in reference.iter().zip(chunked.iter()).enumerate() {
            assert_eq!(
                exp.to_bits(),
                got.to_bits(),
                "buffer size {chunk_frames} diverged at sample {i}: exp={exp} got={got}"
            );
        }
    }
}

#[test]
fn auto_headroom_and_limiter_prevent_clipping_under_overlapping_boosts() {
    let sr = 48_000_u32;
    let mut pipeline = DspPipeline::new(AudioFormatConfig::new(sr, 2)).expect("valid stereo");
    let mut params = DspParamsSnapshot {
        effects_enabled: true,
        eq_enabled: true,
        preamp_db: 6.0,
        auto_headroom_enabled: true,
        limiter_enabled: true,
        limiter_ceiling_db: -0.3,
        limiter_release_ms: 40.0,
        ..DspParamsSnapshot::default()
    };
    // Overlapping adjacent bass boosts sum above +8 dB.
    params.bands[1].gain_db = 8.0; // 62 Hz
    params.bands[2].gain_db = 8.0; // 125 Hz
    pipeline.apply_params_immediate(params);

    assert!(
        pipeline.current_auto_headroom_db() < -8.0,
        "auto-headroom should compensate summed overlapping boosts, got {} dB",
        pipeline.current_auto_headroom_db()
    );

    // Feed a hot 0 dBFS stereo 90 Hz sine wave (falls directly in the overlapping boost zone).
    let mut buf = Vec::with_capacity(4_800 * 2);
    for n in 0..4_800 {
        let s = (2.0 * PI * 90.0 * (n as f64) / f64::from(sr)).sin() as f32;
        buf.push(s);
        buf.push(-s);
    }
    pipeline.process_f32_interleaved(&mut buf);

    let ceiling = db_to_linear(-0.3) as f32;
    let max_peak = buf.iter().map(|s| s.abs()).fold(0.0_f32, f32::max);
    assert!(
        max_peak <= ceiling + 1e-5,
        "limiter exceeded ceiling: peak={max_peak:.6} > ceiling={ceiling:.6}"
    );
}

#[test]
fn atomic_param_bridge_delivers_tear_free_updates_concurrently() {
    let bridge = Arc::new(AtomicDspParamBridge::default());
    let stop = Arc::new(AtomicBool::new(false));

    let writer_bridge = Arc::clone(&bridge);
    let writer_stop = Arc::clone(&stop);
    let writer = thread::spawn(move || {
        for step in 0..500_u32 {
            let mut snap = DspParamsSnapshot::default();
            let active = step % 2 == 0;
            snap.effects_enabled = active;
            snap.eq_enabled = active;
            let uniform_gain = if active { 4.0 } else { -4.0 };
            snap.preamp_db = uniform_gain;
            for i in 0..EQ_BAND_COUNT {
                snap.bands[i] = EqBandParams::peaking(EQ_BAND_FREQS_HZ[i], DEFAULT_BAND_Q, uniform_gain);
            }
            writer_bridge.publish(snap);
        }
        writer_stop.store(true, Ordering::Release);
    });

    let mut last_seq = 0_u64;
    let mut observed_updates = 0_u32;
    while !stop.load(Ordering::Acquire) {
        if let Some(snap) = bridge.try_read_if_newer(&mut last_seq) {
            observed_updates += 1;
            // Tear-free invariant: all 10 bands must match preamp_db and effects_enabled.
            let expected_gain = if snap.effects_enabled { 4.0 } else { -4.0 };
            assert_eq!(snap.eq_enabled, snap.effects_enabled);
            assert!(
                (snap.preamp_db - expected_gain).abs() < 1e-5,
                "torn snapshot: effects_enabled={} preamp_db={}",
                snap.effects_enabled,
                snap.preamp_db
            );
            for band in &snap.bands {
                assert!(
                    (band.gain_db - expected_gain).abs() < 1e-5,
                    "torn band gain: got {} expected {}",
                    band.gain_db,
                    expected_gain
                );
            }
        }
    }

    writer.join().expect("writer thread completed");
    // Final read must observe the latest published snapshot cleanly.
    let _ = bridge.try_read_if_newer(&mut last_seq);
    assert!(
        observed_updates > 0 || last_seq > 1,
        "reader never observed published parameter updates"
    );
}
