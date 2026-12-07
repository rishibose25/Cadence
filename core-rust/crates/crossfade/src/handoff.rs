//! Lock-free, wait-free, allocation-free plan and control hand-off between
//! non-RT planner/control threads and the real-time audio callback thread.
//!
//! Implemented in 100% safe Rust (`#![forbid(unsafe_code)]`) using a classic
//! 3-slot triple buffer backed by fixed `[AtomicU64; PLAN_WORDS]` banks.

use std::sync::atomic::{AtomicU32, AtomicU64, AtomicU8, Ordering};
use std::sync::Arc;

use crate::contracts::{CurveLaw, LfePolicy, LowBandPolicy, PlannedBy, TempoRampPlan, TransitionPlan};

const PLAN_WORDS: usize = 10;
const DIRTY_BIT: u8 = 0b100;
const SLOT_MASK: u8 = 0b011;

/// Transition state machine driven on the real-time audio callback thread.
///
/// Legal lifecycle:
/// `Idle -> Armed -> Fading -> Completed -> Idle`
/// Any active state (`Armed`, `Fading`) may transition to `Aborted -> Idle`
/// on seek, stop, sample-rate/layout change, or explicit cancellation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum TransitionState {
    Idle = 0,
    Armed = 1,
    Fading = 2,
    Completed = 3,
    Aborted = 4,
}

impl TransitionState {
    #[inline]
    pub const fn from_u8(raw: u8) -> Self {
        match raw {
            1 => Self::Armed,
            2 => Self::Fading,
            3 => Self::Completed,
            4 => Self::Aborted,
            _ => Self::Idle,
        }
    }
}

/// Real-time-safe control commands pushed from UI/engine control threads to the
/// audio callback without locking.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ControlCommand {
    /// Ramp output gain smoothly to 0 and freeze crossfade progress.
    Pause,
    /// Unfreeze crossfade progress and ramp output gain smoothly back to 1.
    Resume,
    /// Ramp smoothly to 0 over ~10 ms and transition to `Aborted` (seek/stop/layout change).
    Abort,
    /// Start a fast skip crossfade (300..=800 ms) from the current mix state.
    FastSkip { duration_ms: u16 },
    /// Engine has promoted Deck B into Deck A after `Completed`; return cleanly to `Idle`.
    AcknowledgeCompleted,
}

impl ControlCommand {
    #[inline]
    fn encode(self, generation: u32) -> u64 {
        let (tag, param): (u64, u64) = match self {
            Self::Pause => (1, 0),
            Self::Resume => (2, 0),
            Self::Abort => (3, 0),
            Self::FastSkip { duration_ms } => (4, u64::from(duration_ms)),
            Self::AcknowledgeCompleted => (5, 0),
        };
        u64::from(generation) | (tag << 32) | (param << 40)
    }

    #[inline]
    fn decode(word: u64) -> (u32, Option<Self>) {
        let generation = (word & 0xFFFF_FFFF) as u32;
        let tag = ((word >> 32) & 0xFF) as u8;
        let param = ((word >> 40) & 0xFFFF) as u16;
        let cmd = match tag {
            1 => Some(Self::Pause),
            2 => Some(Self::Resume),
            3 => Some(Self::Abort),
            4 => Some(Self::FastSkip { duration_ms: param }),
            5 => Some(Self::AcknowledgeCompleted),
            _ => None,
        };
        (generation, cmd)
    }
}

/// Snapshot of real-time mixer telemetry read by non-RT diagnostics/UI threads.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RtTelemetrySnapshot {
    pub state: TransitionState,
    pub active_plan_id: u64,
    /// Fade progress in per-mille (`0..=1000`).
    pub fade_progress_milli: u32,
    pub incoming_underruns: u64,
    pub premature_outgoing_eofs: u64,
    pub non_finite_sanitized: u64,
}

fn new_atomic_bank() -> [AtomicU64; PLAN_WORDS] {
    [
        AtomicU64::new(0),
        AtomicU64::new(0),
        AtomicU64::new(0),
        AtomicU64::new(0),
        AtomicU64::new(0),
        AtomicU64::new(0),
        AtomicU64::new(0),
        AtomicU64::new(0),
        AtomicU64::new(0),
        AtomicU64::new(0),
    ]
}

struct TripleBufferInner {
    slot0: [AtomicU64; PLAN_WORDS],
    slot1: [AtomicU64; PLAN_WORDS],
    slot2: [AtomicU64; PLAN_WORDS],
    /// Holds `(DIRTY_BIT if unpublished plan waiting) | middle_slot_idx (0..=2)`.
    middle: AtomicU8,
    /// Latest control command word `(param << 40) | (tag << 32) | generation`.
    control_word: AtomicU64,
    rt_state: AtomicU8,
    rt_active_plan_id: AtomicU64,
    rt_fade_progress_milli: AtomicU32,
    rt_incoming_underruns: AtomicU64,
    rt_premature_outgoing_eofs: AtomicU64,
    rt_non_finite_sanitized: AtomicU64,
}

impl TripleBufferInner {
    #[inline]
    fn bank(&self, idx: u8) -> &[AtomicU64; PLAN_WORDS] {
        match idx & SLOT_MASK {
            0 => &self.slot0,
            1 => &self.slot1,
            _ => &self.slot2,
        }
    }
}

/// Factory for a wait-free planner-to-RT triple buffer pair.
pub struct PlanTripleBuffer;

impl PlanTripleBuffer {
    /// Allocates the shared 3-slot atomic bridge once off the audio thread and
    /// splits it into single-writer [`PlanPublisher`] and single-reader [`PlanConsumer`].
    pub fn split() -> (PlanPublisher, PlanConsumer) {
        let inner = Arc::new(TripleBufferInner {
            slot0: new_atomic_bank(),
            slot1: new_atomic_bank(),
            slot2: new_atomic_bank(),
            // Initial ownership partition: consumer=0, middle=1 (clean), publisher=2.
            middle: AtomicU8::new(1),
            control_word: AtomicU64::new(0),
            rt_state: AtomicU8::new(TransitionState::Idle as u8),
            rt_active_plan_id: AtomicU64::new(0),
            rt_fade_progress_milli: AtomicU32::new(0),
            rt_incoming_underruns: AtomicU64::new(0),
            rt_premature_outgoing_eofs: AtomicU64::new(0),
            rt_non_finite_sanitized: AtomicU64::new(0),
        });
        (
            PlanPublisher {
                inner: Arc::clone(&inner),
                back_idx: 2,
                next_cmd_gen: 1,
            },
            PlanConsumer {
                inner,
                front_idx: 0,
                last_cmd_gen: 0,
            },
        )
    }
}

/// Non-RT planner/control endpoint. Wait-free publish of [`TransitionPlan`] and
/// [`ControlCommand`], plus non-blocking telemetry reads.
pub struct PlanPublisher {
    inner: Arc<TripleBufferInner>,
    back_idx: u8,
    next_cmd_gen: u32,
}

impl PlanPublisher {
    /// Publishes a new [`TransitionPlan`] to the audio callback thread.
    /// Wait-free, O(1), zero allocations. If the audio thread has not yet consumed
    /// a previous plan, it is cleanly overwritten without blocking.
    pub fn publish_plan(&mut self, plan: TransitionPlan) {
        let words = pack_plan(plan);
        let bank = self.inner.bank(self.back_idx);
        for (dst, &val) in bank.iter().zip(words.iter()) {
            dst.store(val, Ordering::Relaxed);
        }
        // Release publishes all word stores before exposing `back_idx` in `middle`;
        // Acquire synchronizes with the consumer's prior release of the slot we receive back.
        let prev = self
            .inner
            .middle
            .swap(DIRTY_BIT | (self.back_idx & SLOT_MASK), Ordering::AcqRel);
        self.back_idx = prev & SLOT_MASK;
    }

    /// Sends a control command (pause, resume, abort, fast skip, ack) to the audio thread.
    pub fn send_command(&mut self, cmd: ControlCommand) {
        let generation = self.next_cmd_gen;
        self.next_cmd_gen = self.next_cmd_gen.wrapping_add(1).max(1);
        let word = cmd.encode(generation);
        self.inner.control_word.store(word, Ordering::Release);
    }

    /// Reads the latest real-time mixer telemetry snapshot without locking.
    pub fn telemetry(&self) -> RtTelemetrySnapshot {
        RtTelemetrySnapshot {
            state: TransitionState::from_u8(self.inner.rt_state.load(Ordering::Acquire)),
            active_plan_id: self.inner.rt_active_plan_id.load(Ordering::Relaxed),
            fade_progress_milli: self.inner.rt_fade_progress_milli.load(Ordering::Relaxed),
            incoming_underruns: self.inner.rt_incoming_underruns.load(Ordering::Relaxed),
            premature_outgoing_eofs: self
                .inner
                .rt_premature_outgoing_eofs
                .load(Ordering::Relaxed),
            non_finite_sanitized: self.inner.rt_non_finite_sanitized.load(Ordering::Relaxed),
        }
    }
}

/// Real-time audio callback endpoint. Strictly wait-free, lock-free, and zero-allocation.
pub struct PlanConsumer {
    inner: Arc<TripleBufferInner>,
    front_idx: u8,
    last_cmd_gen: u32,
}

impl PlanConsumer {
    /// Polls for a newly published [`TransitionPlan`].
    /// Returns `Some(plan)` at most once per publication; `None` if nothing new arrived.
    #[inline]
    pub fn poll_plan(&mut self) -> Option<TransitionPlan> {
        let middle = self.inner.middle.load(Ordering::Relaxed);
        if (middle & DIRTY_BIT) == 0 {
            return None;
        }
        // Acquire synchronizes with publisher's Release swap; Release returns our old front_idx.
        let prev = self
            .inner
            .middle
            .swap(self.front_idx & SLOT_MASK, Ordering::AcqRel);
        self.front_idx = prev & SLOT_MASK;

        let bank = self.inner.bank(self.front_idx);
        let mut words = [0_u64; PLAN_WORDS];
        for (dst, src) in words.iter_mut().zip(bank.iter()) {
            *dst = src.load(Ordering::Relaxed);
        }
        Some(unpack_plan(words))
    }

    /// Polls for a newly published [`ControlCommand`].
    #[inline]
    pub fn poll_command(&mut self) -> Option<ControlCommand> {
        let word = self.inner.control_word.load(Ordering::Acquire);
        let (generation, cmd) = ControlCommand::decode(word);
        if generation == 0 || generation == self.last_cmd_gen {
            return None;
        }
        self.last_cmd_gen = generation;
        cmd
    }

    /// Publishes lightweight mixer telemetry from the audio callback thread.
    #[inline]
    pub fn publish_telemetry(&self, state: TransitionState, plan_id: u64, progress_milli: u32) {
        self.inner
            .rt_active_plan_id
            .store(plan_id, Ordering::Relaxed);
        self.inner
            .rt_fade_progress_milli
            .store(progress_milli.min(1_000), Ordering::Relaxed);
        self.inner.rt_state.store(state as u8, Ordering::Release);
    }

    #[inline]
    pub fn record_incoming_underrun(&self) {
        self.inner
            .rt_incoming_underruns
            .fetch_add(1, Ordering::Relaxed);
    }

    #[inline]
    pub fn record_premature_outgoing_eof(&self) {
        self.inner
            .rt_premature_outgoing_eofs
            .fetch_add(1, Ordering::Relaxed);
    }

    #[inline]
    pub fn record_non_finite_sanitized(&self, count: u64) {
        if count > 0 {
            self.inner
                .rt_non_finite_sanitized
                .fetch_add(count, Ordering::Relaxed);
        }
    }
}

fn pack_plan(plan: TransitionPlan) -> [u64; PLAN_WORDS] {
    let (low_tag, crossover_hz, low_a, low_b, mono_low, lfe_policy) = match plan.low_policy {
        LowBandPolicy::FullBand => (0_u64, 150.0_f32, 0_u64, 0_u64, false, LfePolicy::FollowCurve),
        LowBandPolicy::BassSwap {
            crossover_hz,
            swap_frame,
            swap_len_frames,
            mono_below_crossover,
            lfe_policy,
        } => (
            1_u64,
            crossover_hz,
            swap_frame,
            swap_len_frames,
            mono_below_crossover,
            lfe_policy,
        ),
        LowBandPolicy::SimpleDelay {
            crossover_hz,
            delay_in_frames,
            fade_out_len_frames,
            mono_below_crossover,
            lfe_policy,
        } => (
            2_u64,
            crossover_hz,
            delay_in_frames,
            fade_out_len_frames,
            mono_below_crossover,
            lfe_policy,
        ),
    };

    let (has_ramp, ramp_start, ramp_end, ramp_max_dev) = match plan.tempo_ramp {
        Some(r) => (true, r.start_ratio, r.end_ratio, r.max_deviation_ratio),
        None => (false, 1.0_f32, 1.0_f32, 0.0_f32),
    };

    let flags: u64 = u64::from(plan.curve.to_u8())
        | (low_tag << 8)
        | (u64::from(lfe_policy.to_u8()) << 16)
        | (u64::from(plan.planned_by.to_u8()) << 24)
        | (u64::from(mono_low) << 32)
        | (u64::from(has_ramp) << 33)
        | (u64::from(plan.skip_crossfade) << 34);

    let gains_packed =
        u64::from(plan.gain_out_db.to_bits()) | (u64::from(plan.gain_in_db.to_bits()) << 32);
    let crossover_and_start =
        u64::from(crossover_hz.to_bits()) | (u64::from(ramp_start.to_bits()) << 32);
    let end_and_max_dev =
        u64::from(ramp_end.to_bits()) | (u64::from(ramp_max_dev.to_bits()) << 32);

    [
        plan.plan_id,
        plan.start_frame_out,
        plan.start_frame_in,
        plan.len_frames,
        flags,
        gains_packed,
        low_a,
        low_b,
        crossover_and_start,
        end_and_max_dev,
    ]
}

fn unpack_plan(words: [u64; PLAN_WORDS]) -> TransitionPlan {
    let [
        plan_id,
        start_frame_out,
        start_frame_in,
        len_frames,
        flags,
        gains_packed,
        low_a,
        low_b,
        crossover_and_start,
        end_and_max_dev,
    ] = words;

    let curve = CurveLaw::from_u8((flags & 0xFF) as u8);
    let low_tag = ((flags >> 8) & 0xFF) as u8;
    let lfe_policy = LfePolicy::from_u8(((flags >> 16) & 0xFF) as u8);
    let planned_by = PlannedBy::from_u8(((flags >> 24) & 0xFF) as u8);
    let mono_below_crossover = ((flags >> 32) & 1) != 0;
    let has_ramp = ((flags >> 33) & 1) != 0;
    let skip_crossfade = ((flags >> 34) & 1) != 0;

    let gain_out_db = f32::from_bits((gains_packed & 0xFFFF_FFFF) as u32);
    let gain_in_db = f32::from_bits((gains_packed >> 32) as u32);

    let crossover_hz = f32::from_bits((crossover_and_start & 0xFFFF_FFFF) as u32);
    let start_ratio = f32::from_bits((crossover_and_start >> 32) as u32);
    let end_ratio = f32::from_bits((end_and_max_dev & 0xFFFF_FFFF) as u32);
    let max_deviation_ratio = f32::from_bits((end_and_max_dev >> 32) as u32);

    let low_policy = match low_tag {
        1 => LowBandPolicy::BassSwap {
            crossover_hz,
            swap_frame: low_a,
            swap_len_frames: low_b,
            mono_below_crossover,
            lfe_policy,
        },
        2 => LowBandPolicy::SimpleDelay {
            crossover_hz,
            delay_in_frames: low_a,
            fade_out_len_frames: low_b,
            mono_below_crossover,
            lfe_policy,
        },
        _ => LowBandPolicy::FullBand,
    };

    let tempo_ramp = if has_ramp {
        Some(TempoRampPlan {
            start_ratio,
            end_ratio,
            max_deviation_ratio,
        })
    } else {
        None
    };

    TransitionPlan {
        plan_id,
        start_frame_out,
        start_frame_in,
        len_frames,
        curve,
        low_policy,
        tempo_ramp,
        gain_out_db,
        gain_in_db,
        planned_by,
        skip_crossfade,
    }
}
