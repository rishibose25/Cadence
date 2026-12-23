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

use crate::crossfade::contracts::{CurveLaw, TransitionPlan};
use crate::crossfade::gains::GainLut;
use crate::crossfade::handoff::RtCommand;

/// Minimum and maximum duration for skip-during-fade fast crossfades (R5: 300..=800 ms).
pub const MIN_FAST_FADE_MS: u32 = 300;
pub const MAX_FAST_FADE_MS: u32 = 800;
pub const DEFAULT_ANTI_CLICK_MS: u32 = 8;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransitionState {
    Idle,
    Armed,
    Fading,
    Completed,
    Aborted,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum FadeSubState {
    Active,
    PausingRamp {
        elapsed: u32,
        total: u32,
    },
    PausedFrozen,
    ResumingRamp {
        elapsed: u32,
        total: u32,
    },
    FastFade {
        start_out_gain: f32,
        start_in_gain: f32,
        cursor: u64,
        len_frames: u64,
    },
    UnderrunDegraded {
        start_out_gain: f32,
        cursor: u64,
        len_frames: u64,
    },
    AbortRamp {
        elapsed: u32,
        total: u32,
    },
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct FrameMixCoeffs {
    pub out_curve_gain: f32,
    pub in_curve_gain: f32,
    pub master_ramp_gain: f32,
    pub headroom_mod_weight: f32,
    pub advance_deck_a: bool,
    pub advance_deck_b: bool,
}

/// Real-time-safe transition state machine driving `Idle -> Armed -> Fading -> Completed | Aborted`.
///
/// Zero heap allocations, zero locks, zero panics.
#[derive(Debug, Clone)]
pub struct TransitionStateMachine {
    sample_rate_hz: u32,
    state: TransitionState,
    sub_state: FadeSubState,
    plan: TransitionPlan,
    deck_a_frame: u64,
    fade_cursor: u64,
    last_out_gain: f32,
    last_in_gain: f32,
    paused: bool,
}

impl TransitionStateMachine {
    pub fn new(sample_rate_hz: u32) -> Self {
        Self {
            sample_rate_hz: sample_rate_hz.max(8_000),
            state: TransitionState::Idle,
            sub_state: FadeSubState::Active,
            plan: TransitionPlan::default(),
            deck_a_frame: 0,
            fade_cursor: 0,
            last_out_gain: 1.0,
            last_in_gain: 0.0,
            paused: false,
        }
    }

    pub fn state(&self) -> TransitionState {
        self.state
    }

    pub fn sub_state(&self) -> FadeSubState {
        self.sub_state
    }

    pub fn is_paused(&self) -> bool {
        self.paused
    }

    pub fn deck_a_frame(&self) -> u64 {
        self.deck_a_frame
    }

    pub fn fade_cursor(&self) -> u64 {
        self.fade_cursor
    }

    pub fn active_plan(&self) -> &TransitionPlan {
        &self.plan
    }

    pub fn set_deck_a_frame(&mut self, frame: u64) {
        self.deck_a_frame = frame;
    }

    /// Arms a new `TransitionPlan` received from the wait-free triple buffer.
    pub fn accept_plan(&mut self, plan: TransitionPlan) {
        if !plan.valid || plan.len_frames == 0 || plan.plan_id == 0 {
            self.plan = TransitionPlan::default();
            if self.state == TransitionState::Armed {
                self.state = TransitionState::Idle;
            }
            return;
        }
        if plan.plan_id == self.plan.plan_id {
            return;
        }
        self.plan = plan;
        if self.state == TransitionState::Idle || self.state == TransitionState::Completed {
            self.state = TransitionState::Armed;
            self.sub_state = FadeSubState::Active;
            self.fade_cursor = 0;
        }
    }

    /// Resets from `Completed` or `Aborted` back to `Idle` once deck promotion/flush is done.
    pub fn reset_to_idle(&mut self) {
        self.state = TransitionState::Idle;
        self.sub_state = FadeSubState::Active;
        self.plan = TransitionPlan::default();
        self.fade_cursor = 0;
        self.last_out_gain = 1.0;
        self.last_in_gain = 0.0;
        self.paused = false;
    }

    /// Applies an asynchronous real-time control command without allocating or blocking.
    pub fn handle_command(&mut self, cmd: RtCommand) {
        let ramp_frames = ((u64::from(self.sample_rate_hz) * u64::from(DEFAULT_ANTI_CLICK_MS))
            / 1000)
            .clamp(32, 2048) as u32;

        match cmd {
            RtCommand::None => {}
            RtCommand::Pause => {
                if !self.paused {
                    self.paused = true;
                    if self.state == TransitionState::Fading {
                        self.sub_state = FadeSubState::PausingRamp {
                            elapsed: 0,
                            total: ramp_frames,
                        };
                    } else {
                        self.sub_state = FadeSubState::PausedFrozen;
                    }
                }
            }
            RtCommand::Resume => {
                if self.paused {
                    self.paused = false;
                    if self.state == TransitionState::Fading {
                        self.sub_state = FadeSubState::ResumingRamp {
                            elapsed: 0,
                            total: ramp_frames,
                        };
                    } else {
                        self.sub_state = FadeSubState::Active;
                    }
                }
            }
            RtCommand::SeekReset => {
                self.paused = false;
                if self.state == TransitionState::Fading {
                    self.state = TransitionState::Aborted;
                    self.sub_state = FadeSubState::AbortRamp {
                        elapsed: 0,
                        total: ramp_frames,
                    };
                } else {
                    self.reset_to_idle();
                }
            }
            RtCommand::SkipFastFade { duration_frames } => {
                let min_f = (u64::from(self.sample_rate_hz) * u64::from(MIN_FAST_FADE_MS)) / 1000;
                let max_f = (u64::from(self.sample_rate_hz) * u64::from(MAX_FAST_FADE_MS)) / 1000;
                let clamped_len = duration_frames.clamp(min_f.max(1), max_f.max(1));
                self.paused = false;
                self.state = TransitionState::Fading;
                self.sub_state = FadeSubState::FastFade {
                    start_out_gain: self.last_out_gain,
                    start_in_gain: self.last_in_gain,
                    cursor: 0,
                    len_frames: clamped_len,
                };
            }
            RtCommand::AbortTransition => {
                if self.state == TransitionState::Fading || self.state == TransitionState::Armed {
                    self.state = TransitionState::Aborted;
                    self.sub_state = FadeSubState::AbortRamp {
                        elapsed: 0,
                        total: ramp_frames,
                    };
                }
            }
            RtCommand::FormatChanged {
                sample_rate_hz,
                channels: _,
            } => {
                self.sample_rate_hz = sample_rate_hz.max(8_000);
                self.state = TransitionState::Aborted;
                self.sub_state = FadeSubState::AbortRamp {
                    elapsed: 0,
                    total: ramp_frames,
                };
            }
            RtCommand::DeckAEof => {
                if self.state == TransitionState::Fading {
                    let short_len = ((u64::from(self.sample_rate_hz) * 16) / 1000).max(64);
                    self.sub_state = FadeSubState::FastFade {
                        start_out_gain: self.last_out_gain,
                        start_in_gain: self.last_in_gain,
                        cursor: 0,
                        len_frames: short_len,
                    };
                } else if self.state == TransitionState::Armed {
                    self.state = TransitionState::Completed;
                }
            }
        }
    }

    /// Invoked if the incoming decoder ring buffer underruns mid-fade.
    /// Smoothly fades outgoing Deck A down over ~150 ms rather than hard-glitching.
    pub fn notify_incoming_underrun(&mut self) {
        if self.state != TransitionState::Fading {
            return;
        }
        if matches!(self.sub_state, FadeSubState::UnderrunDegraded { .. }) {
            return;
        }
        let degrade_frames = ((u64::from(self.sample_rate_hz) * 150) / 1000).max(128);
        self.sub_state = FadeSubState::UnderrunDegraded {
            start_out_gain: self.last_out_gain,
            cursor: 0,
            len_frames: degrade_frames,
        };
    }

    /// Advances the state machine by one output frame and returns exact mixing gains.
    #[inline]
    pub fn step_frame(&mut self, lut: &GainLut) -> FrameMixCoeffs {
        if self.paused && self.state != TransitionState::Fading {
            return FrameMixCoeffs {
                out_curve_gain: 0.0,
                in_curve_gain: 0.0,
                master_ramp_gain: 0.0,
                headroom_mod_weight: 0.0,
                advance_deck_a: false,
                advance_deck_b: false,
            };
        }

        // Trigger transition at the exact planned frame (handles mid-block boundaries!).
        if self.state == TransitionState::Armed
            && self.plan.valid
            && self.deck_a_frame >= self.plan.start_frame_out
        {
            self.state = TransitionState::Fading;
            self.sub_state = FadeSubState::Active;
            self.fade_cursor = 0;
        }

        match self.state {
            TransitionState::Idle | TransitionState::Armed => {
                self.deck_a_frame = self.deck_a_frame.saturating_add(1);
                self.last_out_gain = 1.0;
                self.last_in_gain = 0.0;
                FrameMixCoeffs {
                    out_curve_gain: 1.0,
                    in_curve_gain: 0.0,
                    master_ramp_gain: 1.0,
                    headroom_mod_weight: 0.0,
                    advance_deck_a: true,
                    advance_deck_b: false,
                }
            }
            TransitionState::Completed => {
                self.last_out_gain = 0.0;
                self.last_in_gain = 1.0;
                FrameMixCoeffs {
                    out_curve_gain: 0.0,
                    in_curve_gain: 1.0,
                    master_ramp_gain: 1.0,
                    headroom_mod_weight: 0.0,
                    advance_deck_a: false,
                    advance_deck_b: true,
                }
            }
            TransitionState::Aborted => match self.sub_state {
                FadeSubState::AbortRamp { elapsed, total } => {
                    let next_e = elapsed.saturating_add(1);
                    let t = (next_e as f32 / total.max(1) as f32).clamp(0.0, 1.0);
                    let ramp = 0.5 + 0.5 * (std::f32::consts::PI * t).cos();
                    if next_e >= total {
                        self.reset_to_idle();
                    } else {
                        self.sub_state = FadeSubState::AbortRamp {
                            elapsed: next_e,
                            total,
                        };
                    }
                    FrameMixCoeffs {
                        out_curve_gain: self.last_out_gain,
                        in_curve_gain: self.last_in_gain,
                        master_ramp_gain: ramp,
                        headroom_mod_weight: 0.0,
                        advance_deck_a: true,
                        advance_deck_b: true,
                    }
                }
                _ => {
                    self.reset_to_idle();
                    FrameMixCoeffs {
                        out_curve_gain: 1.0,
                        in_curve_gain: 0.0,
                        master_ramp_gain: 0.0,
                        headroom_mod_weight: 0.0,
                        advance_deck_a: false,
                        advance_deck_b: false,
                    }
                }
            },
            TransitionState::Fading => self.step_fading(lut),
        }
    }

    #[inline]
    fn step_fading(&mut self, lut: &GainLut) -> FrameMixCoeffs {
        match self.sub_state {
            FadeSubState::PausedFrozen => FrameMixCoeffs {
                out_curve_gain: self.last_out_gain,
                in_curve_gain: self.last_in_gain,
                master_ramp_gain: 0.0,
                headroom_mod_weight: 0.0,
                advance_deck_a: false,
                advance_deck_b: false,
            },
            FadeSubState::PausingRamp { elapsed, total } => {
                let next_e = elapsed.saturating_add(1);
                let t = (next_e as f32 / total.max(1) as f32).clamp(0.0, 1.0);
                let ramp = 0.5 + 0.5 * (std::f32::consts::PI * t).cos();
                let (g_out, g_in) = self.eval_active_curve(lut);
                if next_e >= total {
                    self.sub_state = FadeSubState::PausedFrozen;
                } else {
                    self.sub_state = FadeSubState::PausingRamp {
                        elapsed: next_e,
                        total,
                    };
                }
                FrameMixCoeffs {
                    out_curve_gain: g_out,
                    in_curve_gain: g_in,
                    master_ramp_gain: ramp,
                    headroom_mod_weight: 0.0,
                    advance_deck_a: false,
                    advance_deck_b: false,
                }
            }
            FadeSubState::ResumingRamp { elapsed, total } => {
                let next_e = elapsed.saturating_add(1);
                let t = (next_e as f32 / total.max(1) as f32).clamp(0.0, 1.0);
                let ramp = 0.5 - 0.5 * (std::f32::consts::PI * t).cos();
                let coeffs = self.advance_active_fade(lut, ramp);
                if next_e >= total && self.state == TransitionState::Fading {
                    self.sub_state = FadeSubState::Active;
                } else if self.state == TransitionState::Fading {
                    self.sub_state = FadeSubState::ResumingRamp {
                        elapsed: next_e,
                        total,
                    };
                }
                coeffs
            }
            FadeSubState::FastFade {
                start_out_gain,
                start_in_gain,
                cursor,
                len_frames,
            } => {
                let len = len_frames.max(1);
                let p = (cursor as f32 / len as f32).clamp(0.0, 1.0);
                let (c_out, c_in) = lut.eval(CurveLaw::EqualPower, p);
                let g_out = start_out_gain * c_out;
                let g_in = start_in_gain + (1.0 - start_in_gain) * c_in;
                self.last_out_gain = g_out;
                self.last_in_gain = g_in;

                let next_cursor = cursor.saturating_add(1);
                if next_cursor >= len {
                    self.state = TransitionState::Completed;
                    self.sub_state = FadeSubState::Active;
                } else {
                    self.sub_state = FadeSubState::FastFade {
                        start_out_gain,
                        start_in_gain,
                        cursor: next_cursor,
                        len_frames: len,
                    };
                }
                FrameMixCoeffs {
                    out_curve_gain: g_out,
                    in_curve_gain: g_in,
                    master_ramp_gain: 1.0,
                    headroom_mod_weight: (std::f32::consts::PI * p).sin(),
                    advance_deck_a: true,
                    advance_deck_b: true,
                }
            }
            FadeSubState::UnderrunDegraded {
                start_out_gain,
                cursor,
                len_frames,
            } => {
                let len = len_frames.max(1);
                let p = (cursor as f32 / len as f32).clamp(0.0, 1.0);
                let fade = 0.5 + 0.5 * (std::f32::consts::PI * p).cos();
                let g_out = start_out_gain * fade;
                self.last_out_gain = g_out;
                self.last_in_gain = 0.0;

                let next_cursor = cursor.saturating_add(1);
                if next_cursor >= len {
                    self.state = TransitionState::Aborted;
                    self.sub_state = FadeSubState::Active;
                } else {
                    self.sub_state = FadeSubState::UnderrunDegraded {
                        start_out_gain,
                        cursor: next_cursor,
                        len_frames: len,
                    };
                }
                FrameMixCoeffs {
                    out_curve_gain: g_out,
                    in_curve_gain: 0.0,
                    master_ramp_gain: 1.0,
                    headroom_mod_weight: 0.0,
                    advance_deck_a: true,
                    advance_deck_b: false,
                }
            }
            FadeSubState::Active | FadeSubState::AbortRamp { .. } => {
                self.advance_active_fade(lut, 1.0)
            }
        }
    }

    #[inline]
    fn eval_active_curve(&self, lut: &GainLut) -> (f32, f32) {
        let len = self.plan.len_frames.max(1);
        let p = if self.fade_cursor >= len {
            1.0
        } else {
            self.fade_cursor as f32 / len as f32
        };
        lut.eval(self.plan.curve, p)
    }

    #[inline]
    fn advance_active_fade(&mut self, lut: &GainLut, master_ramp_gain: f32) -> FrameMixCoeffs {
        let len = self.plan.len_frames.max(1);
        let p = if self.fade_cursor >= len {
            1.0
        } else {
            self.fade_cursor as f32 / len as f32
        };
        let (g_out, g_in) = lut.eval(self.plan.curve, p);
        self.last_out_gain = g_out;
        self.last_in_gain = g_in;

        self.deck_a_frame = self.deck_a_frame.saturating_add(1);
        self.fade_cursor = self.fade_cursor.saturating_add(1);
        if self.fade_cursor > len {
            self.state = TransitionState::Completed;
        }

        FrameMixCoeffs {
            out_curve_gain: g_out,
            in_curve_gain: g_in,
            master_ramp_gain,
            headroom_mod_weight: (std::f32::consts::PI * p).sin(),
            advance_deck_a: true,
            advance_deck_b: true,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_plan(start_out: u64, len_frames: u64) -> TransitionPlan {
        TransitionPlan {
            plan_id: 1,
            start_frame_out: start_out,
            start_frame_in: 0,
            len_frames,
            curve: CurveLaw::EqualPower,
            valid: true,
            ..Default::default()
        }
    }

    #[test]
    fn pause_and_resume_mid_fade_freeze_cursor_and_ramp_smoothly() {
        let lut = GainLut::global();
        let mut sm = TransitionStateMachine::new(48_000);
        sm.accept_plan(test_plan(0, 48_000));

        for _ in 0..10_000 {
            let _ = sm.step_frame(lut);
        }
        assert_eq!(sm.state(), TransitionState::Fading);
        let frozen_cursor = sm.fade_cursor();

        sm.handle_command(RtCommand::Pause);
        let mut last_ramp = 1.0;
        for _ in 0..500 {
            let c = sm.step_frame(lut);
            assert!(c.master_ramp_gain <= last_ramp + 1e-6);
            last_ramp = c.master_ramp_gain;
        }
        assert_eq!(last_ramp, 0.0);
        assert_eq!(sm.fade_cursor(), frozen_cursor);

        sm.handle_command(RtCommand::Resume);
        let first = sm.step_frame(lut);
        assert!(first.master_ramp_gain < 0.05);
        for _ in 0..500 {
            let _ = sm.step_frame(lut);
        }
        let resumed = sm.step_frame(lut);
        assert!((resumed.master_ramp_gain - 1.0).abs() < 1e-5);
        assert!(sm.fade_cursor() > frozen_cursor);
    }

    #[test]
    fn skip_during_fade_uses_bounded_fast_fade_300_to_800ms() {
        let lut = GainLut::global();
        let mut sm = TransitionStateMachine::new(48_000);
        sm.accept_plan(test_plan(0, 48_000 * 6));

        for _ in 0..24_000 {
            let _ = sm.step_frame(lut);
        }
        let prev = sm.step_frame(lut);

        // Request 50 ms (below 300 ms) -> clamped to 300 ms (14,400 frames).
        sm.handle_command(RtCommand::SkipFastFade {
            duration_frames: 2400,
        });
        let after = sm.step_frame(lut);
        // No step discontinuity at skip onset!
        assert!((after.out_curve_gain - prev.out_curve_gain).abs() < 1e-4);
        assert!((after.in_curve_gain - prev.in_curve_gain).abs() < 1e-4);

        for _ in 0..14_500 {
            let _ = sm.step_frame(lut);
        }
        assert_eq!(sm.state(), TransitionState::Completed);
    }

    #[test]
    fn seek_and_underrun_degrade_click_free_without_panic() {
        let lut = GainLut::global();
        let mut sm = TransitionStateMachine::new(48_000);
        sm.accept_plan(test_plan(0, 48_000));
        for _ in 0..5_000 {
            let _ = sm.step_frame(lut);
        }

        sm.notify_incoming_underrun();
        assert!(matches!(
            sm.sub_state(),
            FadeSubState::UnderrunDegraded { .. }
        ));
        for _ in 0..8_000 {
            let _ = sm.step_frame(lut);
        }
        assert_eq!(sm.state(), TransitionState::Aborted);

        // Re-arm and test SeekReset.
        sm.reset_to_idle();
        sm.accept_plan(test_plan(0, 48_000));
        for _ in 0..1_000 {
            let _ = sm.step_frame(lut);
        }
        sm.handle_command(RtCommand::SeekReset);
        assert_eq!(sm.state(), TransitionState::Aborted);
        for _ in 0..500 {
            let _ = sm.step_frame(lut);
        }
        assert_eq!(sm.state(), TransitionState::Idle);
    }
}
