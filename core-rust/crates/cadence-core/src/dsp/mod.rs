pub mod biquad;
pub mod dither;
pub mod dj_transition;
pub mod resampler;
pub mod spatial8d;

pub use biquad::{AtomicDspParams, EqPreset, RustDspConfig, StereoBiquadEq, EQ_BAND_FREQS_HZ};
pub use dither::{estimate_loudness_offset_db, AntiClickRamp, TpdfDither};
pub use dj_transition::{
    estimate_tempo_from_pcm, mix_dj_overlap_block, plan_dj_transition, DjTransitionMode,
    DjTransitionPlan, TempoEstimate,
};
pub use spatial8d::{Spatial8dConfig, Spatial8dProcessor};
pub use resampler::CadenceResampler;

/// Formats an honest, verifiable quality badge based on decoded container metadata,
/// resampling status, and whether Android 14+ bit-perfect USB mode is active.
pub fn format_native_quality_badge(
    codec: &str,
    bits_per_sample: u16,
    source_sample_rate_hz: u32,
    output_sample_rate_hz: u32,
    is_bit_perfect_usb: bool,
    is_lossless: bool,
) -> String {
    format_native_quality_badge_with_dsp(
        codec,
        bits_per_sample,
        source_sample_rate_hz,
        output_sample_rate_hz,
        is_bit_perfect_usb,
        is_lossless,
        false,
    )
}

/// Formats an honest quality badge enforcing strict mutual exclusion between
/// `Bit-Perfect` and `Processed` states: whenever DSP effects are active,
/// the badge reports `Processed` and never `Bit-Perfect`.
pub fn format_native_quality_badge_with_dsp(
    codec: &str,
    bits_per_sample: u16,
    source_sample_rate_hz: u32,
    output_sample_rate_hz: u32,
    is_bit_perfect_usb: bool,
    is_lossless: bool,
    is_processed: bool,
) -> String {
    let clean_codec = codec.trim().to_uppercase();
    let rate_khz = format_khz(source_sample_rate_hz);
    let bit_str = if bits_per_sample > 0 {
        format!("{bits_per_sample}/{rate_khz}")
    } else {
        format!("{rate_khz}kHz")
    };

    if !is_processed && is_lossless && is_bit_perfect_usb && source_sample_rate_hz == output_sample_rate_hz {
        return format!("{clean_codec} {bit_str} · Bit-Perfect");
    }

    let base = if source_sample_rate_hz != output_sample_rate_hz && output_sample_rate_hz > 0 {
        let out_khz = format_khz(output_sample_rate_hz);
        format!("{clean_codec} {bit_str} → Resampled {out_khz}k")
    } else if is_lossless {
        format!("{clean_codec} {bit_str} · Oboe")
    } else {
        format!("{clean_codec} {rate_khz}k · Oboe")
    };

    if is_processed {
        format!("{base} · Processed")
    } else {
        base
    }
}

fn format_khz(sample_rate_hz: u32) -> String {
    if sample_rate_hz % 1_000 == 0 {
        format!("{}", sample_rate_hz / 1_000)
    } else {
        let tenths = (sample_rate_hz as f64 / 100.0).round() / 10.0;
        format!("{tenths:.1}")
    }
}
