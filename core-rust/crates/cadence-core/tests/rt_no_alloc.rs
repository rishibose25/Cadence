use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;

use cadence_core::crossfade::{
    new_plan_triple_buffer, CrossfadeMixer, CurveLaw, LookaheadLimiter, LowBandPolicy,
    PlanarSpscRingBuffer, PlannedBy, RtCommand, SpscCommandQueue, TransitionPlan,
};

struct CountingAllocator;

thread_local! {
    static TRACKING_ACTIVE: Cell<bool> = const { Cell::new(false) };
    static ALLOC_COUNT: Cell<usize> = const { Cell::new(0) };
    static DEALLOC_COUNT: Cell<usize> = const { Cell::new(0) };
    static REALLOC_COUNT: Cell<usize> = const { Cell::new(0) };
}

unsafe impl GlobalAlloc for CountingAllocator {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        TRACKING_ACTIVE.with(|active| {
            if active.get() {
                ALLOC_COUNT.with(|c| c.set(c.get().saturating_add(1)));
            }
        });
        unsafe { System.alloc(layout) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        TRACKING_ACTIVE.with(|active| {
            if active.get() {
                DEALLOC_COUNT.with(|c| c.set(c.get().saturating_add(1)));
            }
        });
        unsafe { System.dealloc(ptr, layout) }
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        TRACKING_ACTIVE.with(|active| {
            if active.get() {
                REALLOC_COUNT.with(|c| c.set(c.get().saturating_add(1)));
            }
        });
        unsafe { System.realloc(ptr, layout, new_size) }
    }
}

#[global_allocator]
static GLOBAL: CountingAllocator = CountingAllocator;

fn assert_zero_allocs<F: FnOnce()>(label: &str, f: F) {
    ALLOC_COUNT.with(|c| c.set(0));
    DEALLOC_COUNT.with(|c| c.set(0));
    REALLOC_COUNT.with(|c| c.set(0));
    TRACKING_ACTIVE.with(|a| a.set(true));

    f();

    TRACKING_ACTIVE.with(|a| a.set(false));
    let allocs = ALLOC_COUNT.with(|c| c.get());
    let deallocs = DEALLOC_COUNT.with(|c| c.get());
    let reallocs = REALLOC_COUNT.with(|c| c.get());
    assert_eq!(
        (allocs, deallocs, reallocs),
        (0, 0, 0),
        "Heap activity detected during RT section '{label}': alloc={allocs}, dealloc={deallocs}, realloc={reallocs}"
    );
}

#[test]
fn audio_callback_hot_path_performs_zero_heap_allocations() {
    let channels = 12usize; // 7.1.4 bed
    let max_block = 8192usize;

    // Preallocate all engine structures off the audio thread.
    let (mut plan_writer, mut plan_reader) = new_plan_triple_buffer();
    let cmd_q = SpscCommandQueue::<32>::new();
    let rb_a = PlanarSpscRingBuffer::new(channels, max_block * 2);
    let rb_b = PlanarSpscRingBuffer::new(channels, max_block * 2);

    let mut mixer = CrossfadeMixer::new(48_000, channels);
    let mut lookahead = LookaheadLimiter::new(channels, 48_000, 128, 40.0);

    let seed_a: Vec<Vec<f32>> = (0..channels).map(|_| vec![0.25f32; max_block]).collect();
    let seed_b: Vec<Vec<f32>> = (0..channels).map(|_| vec![-0.2f32; max_block]).collect();
    let seed_a_refs: Vec<&[f32]> = seed_a.iter().map(Vec::as_slice).collect();
    let seed_b_refs: Vec<&[f32]> = seed_b.iter().map(Vec::as_slice).collect();
    assert_eq!(rb_a.push_planar(&seed_a_refs, max_block), max_block);
    assert_eq!(rb_b.push_planar(&seed_b_refs, max_block), max_block);

    let mut scratch_a = vec![vec![0.0f32; max_block]; channels];
    let mut scratch_b = vec![vec![0.0f32; max_block]; channels];
    let mut scratch_out = vec![vec![0.0f32; max_block]; channels];

    plan_writer.publish(TransitionPlan {
        plan_id: 1,
        start_frame_out: 100,
        start_frame_in: 0,
        len_frames: 4000,
        curve: CurveLaw::EqualPower,
        low_policy: LowBandPolicy::FullBand,
        tempo_ramp: None,
        gain_out_db: -1.5,
        gain_in_db: -1.0,
        headroom_db: 0.0,
        planned_by: PlannedBy::Default,
        valid: true,
    });
    assert!(cmd_q.push(RtCommand::Pause));
    assert!(cmd_q.push(RtCommand::Resume));

    // Simulate Oboe callback bursts (96, 256, 512, 8192) under strict 0-allocation guard.
    for &burst in &[96usize, 256, 512, 8192] {
        // Re-fill ring buffers off RT guard.
        let _ = rb_a.push_planar(&seed_a_refs, burst);
        let _ = rb_b.push_planar(&seed_b_refs, burst);

        let mut a_mut_refs: Vec<&mut [f32]> = scratch_a
            .iter_mut()
            .map(|p| &mut p[..burst])
            .collect();
        let mut b_mut_refs: Vec<&mut [f32]> = scratch_b
            .iter_mut()
            .map(|p| &mut p[..burst])
            .collect();

        assert_zero_allocs("rt_callback_pop_and_mix", || {
            let _ = rb_a.pop_planar(&mut a_mut_refs, burst);
            let _ = rb_b.pop_planar(&mut b_mut_refs, burst);
        });

        let a_ro: Vec<&[f32]> = scratch_a.iter().map(|p| &p[..burst]).collect();
        let b_ro: Vec<&[f32]> = scratch_b.iter().map(|p| &p[..burst]).collect();
        let mut out_mut: Vec<&mut [f32]> =
            scratch_out.iter_mut().map(|p| &mut p[..burst]).collect();

        assert_zero_allocs("rt_callback_poll_mix_limit", || {
            mixer.poll_rt_inputs(&mut plan_reader, &cmd_q);
            mixer.process_planar(&a_ro, &b_ro, &mut out_mut, channels, burst);
            lookahead.process_planar(&mut out_mut, burst);
        });
    }
}
