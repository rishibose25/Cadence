/// Smooth 5–10ms (or <=30ms exclusive reopen) anti-click gain ramp eliminating pops on
/// pause, resume, seek, track change, and stream reopen transitions.
#[derive(Debug, Clone)]
pub struct AntiClickRamp {
    current_gain: f32,
    start_gain: f32,
    target_gain: f32,
    total_frames: u32,
    elapsed_frames: u32,
}

impl Default for AntiClickRamp {
    fn default() -> Self {
        Self {
            current_gain: 1.0,
            start_gain: 1.0,
            target_gain: 1.0,
            total_frames: 0,
            elapsed_frames: 0,
        }
    }
}

impl AntiClickRamp {
    pub fn trigger_fade_in(&mut self, sample_rate_hz: u32, duration_ms: u32) {
        let clamped_ms = duration_ms.clamp(5, 30);
        let frames = ((u64::from(sample_rate_hz.max(8_000)) * u64::from(clamped_ms)) / 1000).max(32);
        self.start_gain = 0.0;
        self.current_gain = 0.0;
        self.target_gain = 1.0;
        self.total_frames = frames as u32;
        self.elapsed_frames = 0;
    }

    pub fn trigger_gain_step(&mut self, target_gain: f32, sample_rate_hz: u32, duration_ms: u32) {
        let clamped_ms = duration_ms.clamp(5, 30);
        let frames = ((u64::from(sample_rate_hz.max(8_000)) * u64::from(clamped_ms)) / 1000).max(32);
        self.start_gain = self.current_gain;
        self.target_gain = target_gain;
        self.total_frames = frames as u32;
        self.elapsed_frames = 0;
    }

    #[inline]
    pub fn next_gain(&mut self) -> f32 {
        if self.elapsed_frames >= self.total_frames || self.total_frames == 0 {
            self.current_gain = self.target_gain;
            return self.target_gain;
        }
        self.elapsed_frames += 1;
        let t = self.elapsed_frames as f32 / self.total_frames as f32;
        // Raised-cosine S-curve minimizes spectral splatter compared to linear steps.
        let smooth = 0.5 - 0.5 * (std::f32::consts::PI * t).cos();
        self.current_gain = self.start_gain + (self.target_gain - self.start_gain) * smooth;
        self.current_gain
    }

    pub fn is_ramping(&self) -> bool {
        self.elapsed_frames < self.total_frames && self.total_frames > 0
    }
}

/// Triangular Probability Density Function (TPDF) dither for 16-bit and 24-bit integer
/// quantization so low-level truncation distortion is replaced by benign white noise floor.
#[derive(Debug, Clone)]
pub struct TpdfDither {
    state: u64,
}

impl Default for TpdfDither {
    fn default() -> Self {
        Self {
            state: 0x9E37_79B9_7F4A_7C15,
        }
    }
}

impl TpdfDither {
    pub fn new(seed: u64) -> Self {
        Self {
            state: if seed == 0 { 0x9E37_79B9_7F4A_7C15 } else { seed },
        }
    }

    #[inline]
    fn next_uniform(&mut self) -> f32 {
        let mut x = self.state;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.state = x;
        // Map top 24 bits into [0.0, 1.0)
        ((x >> 40) as f32) / 16_777_216.0
    }

    /// Returns triangular PDF noise in [-1 LSB, +1 LSB] scaled for `bit_depth` (16 or 24).
    #[inline]
    pub fn next_lsb(&mut self, bit_depth: u16) -> f32 {
        let lsb = match bit_depth {
            24 => 1.0 / 8_388_608.0,
            _ => 1.0 / 32_768.0,
        };
        (self.next_uniform() - self.next_uniform()) * lsb
    }

    pub fn quantize_i16(&mut self, sample: f32) -> i16 {
        let dithered = (sample + self.next_lsb(16)).clamp(-1.0, 1.0);
        (dithered * 32_767.0).round() as i16
    }

    pub fn quantize_i24(&mut self, sample: f32) -> i32 {
        let dithered = (sample + self.next_lsb(24)).clamp(-1.0, 1.0);
        (dithered * 8_388_607.0).round() as i32
    }
}

/// Estimates fallback loudness adjustment (dB) toward -14 LUFS target when explicit
/// ReplayGain or stream `loudness_db` metadata is unavailable.
pub fn estimate_loudness_offset_db(interleaved_stereo: &[f32]) -> Option<f32> {
    if interleaved_stereo.is_empty() {
        return None;
    }
    let sum_sq: f64 = interleaved_stereo
        .iter()
        .map(|&s| {
            let v = if s.is_finite() { s as f64 } else { 0.0 };
            v * v
        })
        .sum();
    let mean_sq = sum_sq / interleaved_stereo.len() as f64;
    if mean_sq <= 1e-9 {
        return None;
    }
    let rms_db = 10.0 * mean_sq.log10();
    // Target -14.0 dBFS integrated baseline, clamped safely to avoid excessive gain boost.
    let adjustment = (-14.0 - rms_db) as f32;
    Some(adjustment.clamp(-12.0, 6.0))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn anti_click_ramp_smoothly_reaches_unity() {
        let mut ramp = AntiClickRamp::default();
        ramp.trigger_fade_in(48_000, 8);
        assert!(ramp.is_ramping());
        assert_eq!(ramp.next_gain().round(), 0.0);
        let mut last = 0.0;
        for _ in 0..400 {
            last = ramp.next_gain();
        }
        assert!(!ramp.is_ramping());
        assert!((last - 1.0).abs() < 1e-4);
    }

    #[test]
    fn tpdf_dither_bounds_and_quantization() {
        let mut dither = TpdfDither::default();
        for _ in 0..1024 {
            let v16 = dither.next_lsb(16);
            assert!(v16.abs() <= (1.0 / 32_768.0) + 1e-7);
            let q = dither.quantize_i16(0.5);
            assert!(q > 16_000 && q < 16_700);
        }
    }

    #[test]
    fn loudness_fallback_estimates_attenuation_for_hot_signal() {
        let hot = vec![0.8f32; 2048];
        let offset = estimate_loudness_offset_db(&hot).expect("non-silent");
        assert!(offset < 0.0, "hot 0.8 RMS signal should attenuate");
    }
}
