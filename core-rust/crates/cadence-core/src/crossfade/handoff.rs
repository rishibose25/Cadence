use std::cell::UnsafeCell;
use std::sync::atomic::{AtomicU64, AtomicU8, AtomicUsize, Ordering};
use std::sync::Arc;

use crate::crossfade::contracts::TransitionPlan;

/// Maximum channel count supported in planar PCM ring buffers.
pub const MAX_PLANAR_CHANNELS: usize = 16;

// ============================================================================
// 1. Wait-Free Triple Buffer for `TransitionPlan` Hand-Off (Planner -> RT)
// ============================================================================

struct TripleBufferShared {
    slots: [UnsafeCell<TransitionPlan>; 3],
    /// Bit layout:
    /// - bits `0..2`: `middle` slot index (`0`, `1`, or `2`)
    /// - bit `2` (`0b100`): dirty flag (`1` when writer has published unread data)
    state: AtomicU8,
}

// SAFETY: Access to each of the 3 slots is partitioned exclusively at all times:
// `(writer.write_idx, state & 0b11, reader.read_idx)` is always a permutation of `{0, 1, 2}`.
// Writer only mutates `slots[write_idx]` before `AcqRel` swap into `middle`.
// Reader only reads `slots[read_idx]` after `AcqRel` swap out of `middle`.
unsafe impl Send for TripleBufferShared {}
unsafe impl Sync for TripleBufferShared {}

/// Producer handle owned exclusively by the non-RT planner thread.
pub struct PlanTripleWriter {
    shared: Arc<TripleBufferShared>,
    write_idx: u8,
}

/// Consumer handle owned exclusively by the RT audio callback thread.
pub struct PlanTripleReader {
    shared: Arc<TripleBufferShared>,
    read_idx: u8,
    cached: TransitionPlan,
}

/// Creates a wait-free SPSC triple buffer for `TransitionPlan` hand-off.
pub fn new_plan_triple_buffer() -> (PlanTripleWriter, PlanTripleReader) {
    let shared = Arc::new(TripleBufferShared {
        slots: [
            UnsafeCell::new(TransitionPlan::default()),
            UnsafeCell::new(TransitionPlan::default()),
            UnsafeCell::new(TransitionPlan::default()),
        ],
        // middle = slot 1, dirty = 0
        state: AtomicU8::new(1),
    });

    (
        PlanTripleWriter {
            shared: Arc::clone(&shared),
            write_idx: 0,
        },
        PlanTripleReader {
            shared,
            read_idx: 2,
            cached: TransitionPlan::default(),
        },
    )
}

impl PlanTripleWriter {
    /// Wait-free, lock-free, zero-allocation publish of a new `TransitionPlan`.
    pub fn publish(&mut self, plan: TransitionPlan) {
        let idx = usize::from(self.write_idx & 0b11);
        // SAFETY: `self.write_idx` is exclusively owned by the single writer until `swap`.
        unsafe {
            *self.shared.slots[idx].get() = plan;
        }
        // Publish `write_idx` into `middle` with dirty bit `0b100` set.
        let prev = self
            .shared
            .state
            .swap(0b100 | (self.write_idx & 0b11), Ordering::AcqRel);
        self.write_idx = prev & 0b11;
    }
}

impl PlanTripleReader {
    /// Wait-free, lock-free, zero-allocation read on the audio callback thread.
    /// Returns `Some(plan)` only when a newly published plan was picked up, or `None` if unchanged.
    #[inline]
    pub fn take_latest(&mut self) -> Option<TransitionPlan> {
        let cur = self.shared.state.load(Ordering::Acquire);
        if (cur & 0b100) == 0 {
            return None;
        }
        // Dirty bit is set; single writer never clears it, so swapping in `read_idx` with
        // dirty=0 guarantees we retrieve a newly published slot and preserve index disjointness.
        let prev = self
            .shared
            .state
            .swap(self.read_idx & 0b11, Ordering::AcqRel);
        self.read_idx = prev & 0b11;
        // SAFETY: `self.read_idx` is now exclusively owned by the single reader.
        let plan = unsafe { *self.shared.slots[usize::from(self.read_idx)].get() };
        self.cached = plan;
        Some(plan)
    }

    #[inline]
    pub fn current(&self) -> TransitionPlan {
        self.cached
    }
}

// ============================================================================
// 2. Lock-Free SPSC Command Queue (Control Thread -> RT Audio Thread)
// ============================================================================

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RtCommand {
    None,
    Pause,
    Resume,
    SeekReset,
    SkipFastFade { duration_frames: u64 },
    AbortTransition,
    FormatChanged { sample_rate_hz: u32, channels: u16 },
    DeckAEof,
}

/// Fixed-capacity lock-free SPSC queue for real-time control commands.
pub struct SpscCommandQueue<const CAP: usize> {
    slots: [UnsafeCell<RtCommand>; CAP],
    head: AtomicUsize,
    tail: AtomicUsize,
    dropped_count: AtomicU64,
}

// SAFETY: Single-producer (`push`) and single-consumer (`pop`) own disjoint regions
// `[head, tail)` modulo `CAP`.
unsafe impl<const CAP: usize> Send for SpscCommandQueue<CAP> {}
unsafe impl<const CAP: usize> Sync for SpscCommandQueue<CAP> {}

impl<const CAP: usize> Default for SpscCommandQueue<CAP> {
    fn default() -> Self {
        Self::new()
    }
}

impl<const CAP: usize> SpscCommandQueue<CAP> {
    pub fn new() -> Self {
        assert!(CAP >= 2, "SpscCommandQueue capacity must be >= 2");
        Self {
            slots: std::array::from_fn(|_| UnsafeCell::new(RtCommand::None)),
            head: AtomicUsize::new(0),
            tail: AtomicUsize::new(0),
            dropped_count: AtomicU64::new(0),
        }
    }

    pub fn push(&self, cmd: RtCommand) -> bool {
        let head = self.head.load(Ordering::Relaxed);
        let tail = self.tail.load(Ordering::Acquire);
        let next_head = (head + 1) % CAP;
        if next_head == tail {
            self.dropped_count.fetch_add(1, Ordering::Relaxed);
            return false;
        }
        // SAFETY: Producer exclusively owns slot `head`.
        unsafe {
            *self.slots[head].get() = cmd;
        }
        self.head.store(next_head, Ordering::Release);
        true
    }

    #[inline]
    pub fn pop(&self) -> Option<RtCommand> {
        let tail = self.tail.load(Ordering::Relaxed);
        let head = self.head.load(Ordering::Acquire);
        if tail == head {
            return None;
        }
        // SAFETY: Consumer exclusively owns slot `tail`.
        let cmd = unsafe { *self.slots[tail].get() };
        let next_tail = (tail + 1) % CAP;
        self.tail.store(next_tail, Ordering::Release);
        Some(cmd)
    }

    pub fn dropped_count(&self) -> u64 {
        self.dropped_count.load(Ordering::Relaxed)
    }
}

// ============================================================================
// 3. Preallocated Planar Lock-Free SPSC Ring Buffer (Decoder -> RT Audio)
// ============================================================================

/// Lock-free, zero-allocation SPSC ring buffer storing planar `f32` audio frames for
/// `1..=16` channels.
///
/// Memory layout: `channels` contiguous channel planes, each of stride `slot_frames`
/// (`capacity_frames + 1` sentinel slot).
pub struct PlanarSpscRingBuffer {
    storage: Box<[UnsafeCell<f32>]>,
    channels: usize,
    slot_frames: usize,
    head_frame: AtomicUsize,
    tail_frame: AtomicUsize,
}

// SAFETY: SPSC frame indices `[head_frame, tail_frame)` partition write and read regions
// across all `channels` planes identically.
unsafe impl Send for PlanarSpscRingBuffer {}
unsafe impl Sync for PlanarSpscRingBuffer {}

impl PlanarSpscRingBuffer {
    pub fn new(channels: usize, capacity_frames: usize) -> Self {
        let ch = channels.clamp(1, MAX_PLANAR_CHANNELS);
        let cap = capacity_frames.max(64);
        let slot_frames = cap + 1;
        let total = ch * slot_frames;
        let mut vec = Vec::with_capacity(total);
        for _ in 0..total {
            vec.push(UnsafeCell::new(0.0f32));
        }
        Self {
            storage: vec.into_boxed_slice(),
            channels: ch,
            slot_frames,
            head_frame: AtomicUsize::new(0),
            tail_frame: AtomicUsize::new(0),
        }
    }

    #[inline]
    pub fn channels(&self) -> usize {
        self.channels
    }

    #[inline]
    pub fn capacity_frames(&self) -> usize {
        self.slot_frames - 1
    }

    /// Resets buffer indices. Call only when consumer/producer are quiescent (e.g. stopped/seek).
    pub fn clear(&self) {
        let head = self.head_frame.load(Ordering::Acquire);
        self.tail_frame.store(head, Ordering::Release);
    }

    #[inline]
    pub fn available_read_frames(&self) -> usize {
        let head = self.head_frame.load(Ordering::Acquire);
        let tail = self.tail_frame.load(Ordering::Acquire);
        if head >= tail {
            head - tail
        } else {
            self.slot_frames - (tail - head)
        }
    }

    #[inline]
    pub fn available_write_frames(&self) -> usize {
        self.capacity_frames()
            .saturating_sub(self.available_read_frames())
    }

    /// Producer-only planar push. Returns frames written without blocking.
    pub fn push_planar(&self, planes: &[&[f32]], frames: usize) -> usize {
        let head = self.head_frame.load(Ordering::Relaxed);
        let tail = self.tail_frame.load(Ordering::Acquire);

        let free = if head >= tail {
            (self.slot_frames - 1) - (head - tail)
        } else {
            (tail - head) - 1
        };

        let active_ch = self.channels.min(planes.len());
        let mut to_write = frames.min(free);
        for plane in planes.iter().take(active_ch) {
            to_write = to_write.min(plane.len());
        }
        if to_write == 0 || active_ch == 0 {
            return 0;
        }

        let first = to_write.min(self.slot_frames - head);
        let second = to_write - first;

        for (ch, plane) in planes.iter().enumerate().take(active_ch) {
            let base = ch * self.slot_frames;
            for (i, &sample) in plane[..first].iter().enumerate() {
                // SAFETY: Producer owns frame slots `[head, head + first)` in plane `ch`.
                unsafe {
                    *self.storage[base + head + i].get() = sample;
                }
            }
            for (i, &sample) in plane[first..first + second].iter().enumerate() {
                // SAFETY: Producer owns wrapped frame slots `[0, second)` in plane `ch`.
                unsafe {
                    *self.storage[base + i].get() = sample;
                }
            }
        }

        let next_head = (head + to_write) % self.slot_frames;
        self.head_frame.store(next_head, Ordering::Release);
        to_write
    }

    /// Consumer-only planar pop. Zero heap allocations, zero locks.
    /// Returns frames popped; does not zero-fill unread tail of `planes`.
    #[inline]
    pub fn pop_planar(&self, planes: &mut [&mut [f32]], frames: usize) -> usize {
        let tail = self.tail_frame.load(Ordering::Relaxed);
        let head = self.head_frame.load(Ordering::Acquire);

        let available = if head >= tail {
            head - tail
        } else {
            self.slot_frames - (tail - head)
        };

        let active_ch = self.channels.min(planes.len());
        let mut to_read = frames.min(available);
        for plane in planes.iter().take(active_ch) {
            to_read = to_read.min(plane.len());
        }
        if to_read == 0 || active_ch == 0 {
            return 0;
        }

        let first = to_read.min(self.slot_frames - tail);
        let second = to_read - first;

        for (ch, plane) in planes.iter_mut().enumerate().take(active_ch) {
            let base = ch * self.slot_frames;
            for (i, dst) in plane[..first].iter_mut().enumerate() {
                // SAFETY: Consumer owns frame slots `[tail, tail + first)` in plane `ch`.
                *dst = unsafe { *self.storage[base + tail + i].get() };
            }
            for (i, dst) in plane[first..first + second].iter_mut().enumerate() {
                // SAFETY: Consumer owns wrapped frame slots `[0, second)` in plane `ch`.
                *dst = unsafe { *self.storage[base + i].get() };
            }
        }

        let next_tail = (tail + to_read) % self.slot_frames;
        self.tail_frame.store(next_tail, Ordering::Release);
        to_read
    }
}

#[cfg(test)]
mod tests {
    use std::thread;

    use super::*;
    use crate::crossfade::contracts::CurveLaw;

    #[test]
    fn triple_buffer_transfers_latest_plan_without_tearing() {
        let (mut writer, mut reader) = new_plan_triple_buffer();
        assert!(reader.take_latest().is_none());

        let handle = thread::spawn(move || {
            for id in 1u64..=10_000 {
                writer.publish(TransitionPlan {
                    plan_id: id,
                    start_frame_out: id * 10,
                    start_frame_in: id,
                    len_frames: 48_000 * 6,
                    curve: CurveLaw::EqualPower,
                    valid: true,
                    ..Default::default()
                });
            }
        });

        let mut last_seen = 0u64;
        while last_seen < 10_000 {
            if let Some(plan) = reader.take_latest() {
                assert!(plan.plan_id > last_seen, "plan_id must be strictly monotonic");
                assert_eq!(plan.start_frame_out, plan.plan_id * 10);
                assert_eq!(plan.start_frame_in, plan.plan_id);
                last_seen = plan.plan_id;
            } else {
                thread::yield_now();
            }
        }
        handle.join().expect("writer thread");
        assert_eq!(last_seen, 10_000);
    }

    #[test]
    fn planar_spsc_wraps_and_preserves_multichannel_alignment() {
        let rb = PlanarSpscRingBuffer::new(12, 256);
        let in_planes: Vec<Vec<f32>> = (0..12)
            .map(|ch| (0..200).map(|f| (ch as f32) * 1000.0 + f as f32).collect())
            .collect();
        let in_refs: Vec<&[f32]> = in_planes.iter().map(Vec::as_slice).collect();
        assert_eq!(rb.push_planar(&in_refs, 200), 200);

        let mut out_planes = vec![vec![0.0f32; 150]; 12];
        let mut out_refs: Vec<&mut [f32]> = out_planes.iter_mut().map(Vec::as_mut_slice).collect();
        assert_eq!(rb.pop_planar(&mut out_refs, 150), 150);
        for ch in 0..12 {
            assert_eq!(out_planes[ch][0], ch as f32 * 1000.0);
            assert_eq!(out_planes[ch][149], ch as f32 * 1000.0 + 149.0);
        }

        // Second write wraps across end of ring buffer.
        assert_eq!(rb.push_planar(&in_refs, 180), 180);
        let mut out_planes2 = vec![vec![0.0f32; 230]; 12];
        let mut out_refs2: Vec<&mut [f32]> = out_planes2.iter_mut().map(Vec::as_mut_slice).collect();
        assert_eq!(rb.pop_planar(&mut out_refs2, 230), 230);
        for ch in 0..12 {
            assert_eq!(out_planes2[ch][0], ch as f32 * 1000.0 + 150.0);
            assert_eq!(out_planes2[ch][49], ch as f32 * 1000.0 + 199.0);
            assert_eq!(out_planes2[ch][50], ch as f32 * 1000.0);
            assert_eq!(out_planes2[ch][229], ch as f32 * 1000.0 + 179.0);
        }
    }
}
