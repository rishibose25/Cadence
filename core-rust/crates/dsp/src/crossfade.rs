//! Smooth 5–20 ms raised-cosine crossfader for glitch-free effects bypass toggling
//! and per-frame linear gain smoothing.

use std::f64::consts::PI;

/// Smooth wet/dry crossfader operating over 5–20 ms using a raised-cosine (`0.5 - 0.5*cos(pi*t)`)
/// curve so toggling effects on or off never produces an audible click or step discontinuity.
#[derive(Debug, Clone, Copy)]
pub struct BypassCrossfader {
    position: f64,
    start_position: f64,
    target_position: f64,
    elapsed_frames: u32,
    total_frames: u32,
}

impl BypassCrossfader {
    pub fn new(initially_wet: bool) -> Self {
        let pos = if initially_wet { 1.0 } else { 0.0 };
        Self {
            position: pos,
            start_position: pos,
            target_position: pos,
            elapsed_frames: 0,
            total_frames: 0,
        }
    }

    pub fn snap(&mut self, wet: bool) {
        let pos = if wet { 1.0 } else { 0.0 };
        self.position = pos;
        self.start_position = pos;
        self.target_position = pos;
        self.elapsed_frames = 0;
        self.total_frames = 0;
    }

    pub fn set_target(&mut self, wet: bool, sample_rate_hz: u32, crossfade_ms: f32) {
        let desired = if wet { 1.0 } else { 0.0 };
        if (desired - self.target_position).abs() < 1e-9 {
            return;
        }
        let clamped_ms = if crossfade_ms.is_finite() {
            f64::from(crossfade_ms.clamp(5.0, 20.0))
        } else {
            12.0
        };
        let frames = ((f64::from(sample_rate_hz.max(8_000)) * clamped_ms) / 1000.0)
            .round()
            .max(1.0) as u32;
        self.start_position = self.position;
        self.target_position = desired;
        self.elapsed_frames = 0;
        self.total_frames = frames;
    }

    /// True ONLY when effects are fully bypassed (`wet == 0.0`) and no crossfade is in progress.
    /// Enables bit-exact pass-through with zero sample modification.
    #[inline]
    pub fn is_bit_exact_bypass(&self) -> bool {
        self.total_frames == 0 && self.position <= 0.0 && self.target_position <= 0.0
    }

    #[inline]
    pub fn is_fully_wet(&self) -> bool {
        self.total_frames == 0 && self.position >= 1.0 && self.target_position >= 1.0
    }

    #[inline]
    pub fn is_ramping(&self) -> bool {
        self.total_frames > 0
    }

    /// Advances by one audio frame and returns the wet mix factor in `[0.0, 1.0]`.
    #[inline]
    pub fn next_wet_mix(&mut self) -> f64 {
        if self.total_frames == 0 {
            return self.position;
        }
        self.elapsed_frames += 1;
        if self.elapsed_frames >= self.total_frames {
            self.position = self.target_position;
            self.total_frames = 0;
            return self.position;
        }
        let t = f64::from(self.elapsed_frames) / f64::from(self.total_frames);
        let smooth_t = 0.5 - 0.5 * (PI * t).cos();
        self.position =
            (self.start_position + (self.target_position - self.start_position) * smooth_t)
                .clamp(0.0, 1.0);
        self.position
    }
}

/// Per-frame linear gain smoother preventing clicks on preamp or auto-headroom steps.
#[derive(Debug, Clone, Copy)]
pub struct SmoothedGain {
    current: f64,
    target: f64,
    step: f64,
    remaining_frames: u32,
}

impl SmoothedGain {
    pub const fn new(initial: f64) -> Self {
        Self {
            current: initial,
            target: initial,
            step: 0.0,
            remaining_frames: 0,
        }
    }

    pub fn snap(&mut self, value: f64) {
        let safe = if value.is_finite() { value } else { 1.0 };
        self.current = safe;
        self.target = safe;
        self.step = 0.0;
        self.remaining_frames = 0;
    }

    pub fn set_target(&mut self, target: f64, ramp_frames: u32) {
        let safe = if target.is_finite() { target } else { 1.0 };
        self.target = safe;
        if ramp_frames <= 1 || (safe - self.current).abs() < 1e-12 {
            self.current = safe;
            self.step = 0.0;
            self.remaining_frames = 0;
            return;
        }
        self.step = (safe - self.current) / f64::from(ramp_frames);
        self.remaining_frames = ramp_frames;
    }

    #[inline]
    pub fn next(&mut self) -> f64 {
        if self.remaining_frames == 0 {
            return self.current;
        }
        self.remaining_frames -= 1;
        if self.remaining_frames == 0 {
            self.current = self.target;
        } else {
            self.current += self.step;
        }
        self.current
    }

    #[inline]
    pub fn current(&self) -> f64 {
        self.current
    }
}
