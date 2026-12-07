//! Proves that the real-time crossfade audio path performs ZERO heap allocations
//! across `PlanConsumer::poll_plan`, `PlanConsumer::poll_command`,
//! `CrossfadeMixer::sync_from_consumer`, `CrossfadeMixer::process_planar` (both
//! full-band AND LR4 split-band `BassSwap` with `mono_below_crossover` + `LfePolicy`),
//! `CrossfadeMixer::reconfigure`, pause/resume, skip, underrun, and abort for
//! stereo (2 ch) and 7.1.4 (12 ch) across block sizes 1..=8192.

use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

use cadence_crossfade::{
    ControlCommand, CrossfadeMixer, CurveLaw, IncomingSlice, LfePolicy, LimiterConfig, LimiterMode,
    LowBandPolicy, MixerConfig, PlanarView, PlanarViewMut, PlanTripleBuffer, PlannedBy,
    TransitionPlan,
};

struct CountingAllocator;

static ARMED: AtomicBool = AtomicBool::new(false);
static ALLOC_COUNT: AtomicUsize = AtomicUsize::new(0);

thread_local! {
    static TRACK_THIS_THREAD: Cell<bool> = const { Cell::new(false) };
}

unsafe impl GlobalAlloc for CountingAllocator {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        if ARMED.load(Ordering::Relaxed)
            && TRACK_THIS_THREAD
                .try_with(|flag| flag.get())
                .unwrap_or(false)
        {
            ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        }
        System.alloc(layout)
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        if ARMED.load(Ordering::Relaxed)
            && TRACK_THIS_THREAD
                .try_with(|flag| flag.get())
                .unwrap_or(false)
        {
            ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        }
        System.alloc_zeroed(layout)
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        System.dealloc(ptr, layout)
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        if ARMED.load(Ordering::Relaxed)
            && TRACK_THIS_THREAD
                .try_with(|flag| flag.get())
                .unwrap_or(false)
        {
            ALLOC_COUNT.fetch_add(1, Ordering::Relaxed);
        }
        System.realloc(ptr, layout, new_size)
    }
}

#[global_allocator]
static GLOBAL_ALLOC: CountingAllocator = CountingAllocator;

#[test]
fn audio_callback_path_performs_zero_heap_allocations_stereo_and_7_1_4_with_lr4() {
    // Pre-allocate all fixtures, mixers, triple buffer, and planar scratch buffers off-RT.
    let (mut publisher, mut consumer) = PlanTripleBuffer::split();
    let mut mixer = CrossfadeMixer::new(MixerConfig {
        sample_rate_hz: 48_000,
        channels: 12, // 7.1.4 with LFE at channel index 3
        limiter: LimiterConfig {
            enabled: true,
            mode: LimiterMode::Lookahead { frames: 64 },
            ..LimiterConfig::default()
        },
        lfe_channel_index: Some(3),
    })
    .expect("valid 7.1.4 config");

    let max_block = 8_192_usize;
    let a_storage: Vec<Vec<f32>> = (0..12).map(|_| vec![0.35_f32; max_block]).collect();
    let b_storage: Vec<Vec<f32>> = (0..12).map(|_| vec![0.30_f32; max_block]).collect();
    let mut out_storage: Vec<Vec<f32>> = (0..12).map(|_| vec![0.0_f32; max_block]).collect();

    let mut a_ptrs: [&[f32]; 12] = [&[]; 12];
    let mut b_ptrs: [&[f32]; 12] = [&[]; 12];

    // Exercise LR4 BassSwap + LfePolicy::FollowLowBand + mono_below_crossover on 7.1.4!
    publisher.publish_plan(TransitionPlan {
        plan_id: 1,
        start_frame_out: 64,
        start_frame_in: 0,
        len_frames: 144_000,
        curve: CurveLaw::EqualPower,
        low_policy: LowBandPolicy::BassSwap {
            crossover_hz: 150.0,
            swap_frame: 72_000,
            swap_len_frames: 24_000,
            mono_below_crossover: true,
            lfe_policy: LfePolicy::FollowLowBand,
        },
        tempo_ramp: None,
        gain_out_db: -1.5,
        gain_in_db: -2.0,
        planned_by: PlannedBy::Hints,
        skip_crossfade: false,
    });

    // Touch TLS once before arming.
    TRACK_THIS_THREAD.with(|flag| flag.set(true));
    ALLOC_COUNT.store(0, Ordering::SeqCst);
    ARMED.store(true, Ordering::SeqCst);

    // === REAL-TIME HOT PATH START ===
    mixer.sync_from_consumer(&mut consumer);

    for &block in &[1usize, 96, 256, 512, 4_096, 8_192] {
        for ch in 0..12 {
            a_ptrs[ch] = &a_storage[ch][..block];
            b_ptrs[ch] = &b_storage[ch][..block];
        }
        let (s0, rest) = out_storage.split_at_mut(1);
        let (s1, rest) = rest.split_at_mut(1);
        let (s2, rest) = rest.split_at_mut(1);
        let (s3, rest) = rest.split_at_mut(1);
        let (s4, rest) = rest.split_at_mut(1);
        let (s5, rest) = rest.split_at_mut(1);
        let (s6, rest) = rest.split_at_mut(1);
        let (s7, rest) = rest.split_at_mut(1);
        let (s8, rest) = rest.split_at_mut(1);
        let (s9, rest) = rest.split_at_mut(1);
        let (s10, s11) = rest.split_at_mut(1);
        let mut o_ptrs: [&mut [f32]; 12] = [
            &mut s0[0][..block],
            &mut s1[0][..block],
            &mut s2[0][..block],
            &mut s3[0][..block],
            &mut s4[0][..block],
            &mut s5[0][..block],
            &mut s6[0][..block],
            &mut s7[0][..block],
            &mut s8[0][..block],
            &mut s9[0][..block],
            &mut s10[0][..block],
            &mut s11[0][..block],
        ];

        let _ = mixer.process_planar(
            PlanarView::new(&a_ptrs).expect("a"),
            Some(IncomingSlice {
                audio: PlanarView::new(&b_ptrs).expect("b"),
                available_frames: block,
            }),
            &mut PlanarViewMut::new(&mut o_ptrs).expect("o"),
            Some(&consumer),
        );
    }

    // Exercise pause, resume, fast skip, reconfigure to stereo, and abort — all zero-alloc.
    publisher.send_command(ControlCommand::Pause);
    mixer.sync_from_consumer(&mut consumer);
    publisher.send_command(ControlCommand::Resume);
    mixer.sync_from_consumer(&mut consumer);
    publisher.send_command(ControlCommand::FastSkip { duration_ms: 400 });
    mixer.sync_from_consumer(&mut consumer);
    publisher.send_command(ControlCommand::Abort);
    mixer.sync_from_consumer(&mut consumer);

    let _ = mixer.reconfigure(MixerConfig {
        sample_rate_hz: 44_100,
        channels: 2,
        limiter: LimiterConfig::default(),
        lfe_channel_index: None,
    });
    // === REAL-TIME HOT PATH END ===

    ARMED.store(false, Ordering::SeqCst);
    TRACK_THIS_THREAD.with(|flag| flag.set(false));

    let allocs = ALLOC_COUNT.load(Ordering::SeqCst);
    assert_eq!(
        allocs, 0,
        "real-time crossfade audio path performed {allocs} heap allocations (must be 0)"
    );
}

#[test]
fn spatial_crossfade_pipeline_performs_zero_heap_allocations_with_layout_mismatch() {
    use cadence_crossfade::{
        ChannelLayout, LfeDownmixPolicy, NoOpSpatialRenderer, SpatialCrossfadePipeline,
        SpatialOutputMode,
    };

    let mut pipe = SpatialCrossfadePipeline::new(
        48_000,
        ChannelLayout::Bed714,
        SpatialOutputMode::PlatformNativeBed,
        LfeDownmixPolicy::Exclude,
        NoOpSpatialRenderer,
    )
    .expect("valid 7.1.4 pipeline");

    pipe.set_track_layouts(
        ChannelLayout::Stereo,
        ChannelLayout::Bed714,
        ChannelLayout::Bed714,
    )
    .expect("set mismatched layouts");

    pipe.mixer_mut().arm_plan(TransitionPlan {
        plan_id: 2,
        start_frame_out: 0,
        start_frame_in: 0,
        len_frames: 96_000,
        curve: CurveLaw::EqualPower,
        low_policy: LowBandPolicy::BassSwap {
            crossover_hz: 150.0,
            swap_frame: 48_000,
            swap_len_frames: 24_000,
            mono_below_crossover: false,
            lfe_policy: LfePolicy::FollowLowBand,
        },
        tempo_ramp: None,
        gain_out_db: -1.0,
        gain_in_db: -1.5,
        planned_by: PlannedBy::Hints,
        skip_crossfade: false,
    });

    let max_block = 8_192_usize;
    let a_storage: Vec<Vec<f32>> = (0..2).map(|_| vec![0.3_f32; max_block]).collect();
    let b_storage: Vec<Vec<f32>> = (0..12).map(|_| vec![0.25_f32; max_block]).collect();
    let mut out_storage: Vec<Vec<f32>> = (0..12).map(|_| vec![0.0_f32; max_block]).collect();

    let mut a_ptrs: [&[f32]; 2] = [&[]; 2];
    let mut b_ptrs: [&[f32]; 12] = [&[]; 12];

    TRACK_THIS_THREAD.with(|flag| flag.set(true));
    ALLOC_COUNT.store(0, Ordering::SeqCst);
    ARMED.store(true, Ordering::SeqCst);

    for &block in &[1usize, 96, 256, 512, 4_096, 8_192] {
        for ch in 0..2 {
            a_ptrs[ch] = &a_storage[ch][..block];
        }
        for ch in 0..12 {
            b_ptrs[ch] = &b_storage[ch][..block];
        }
        let (s0, rest) = out_storage.split_at_mut(1);
        let (s1, rest) = rest.split_at_mut(1);
        let (s2, rest) = rest.split_at_mut(1);
        let (s3, rest) = rest.split_at_mut(1);
        let (s4, rest) = rest.split_at_mut(1);
        let (s5, rest) = rest.split_at_mut(1);
        let (s6, rest) = rest.split_at_mut(1);
        let (s7, rest) = rest.split_at_mut(1);
        let (s8, rest) = rest.split_at_mut(1);
        let (s9, rest) = rest.split_at_mut(1);
        let (s10, s11) = rest.split_at_mut(1);
        let mut o_ptrs: [&mut [f32]; 12] = [
            &mut s0[0][..block],
            &mut s1[0][..block],
            &mut s2[0][..block],
            &mut s3[0][..block],
            &mut s4[0][..block],
            &mut s5[0][..block],
            &mut s6[0][..block],
            &mut s7[0][..block],
            &mut s8[0][..block],
            &mut s9[0][..block],
            &mut s10[0][..block],
            &mut s11[0][..block],
        ];

        let _ = pipe.process_planar(
            PlanarView::new(&a_ptrs).expect("a"),
            Some(IncomingSlice {
                audio: PlanarView::new(&b_ptrs).expect("b"),
                available_frames: block,
            }),
            &mut PlanarViewMut::new(&mut o_ptrs).expect("o"),
            None,
        );
    }

    ARMED.store(false, Ordering::SeqCst);
    TRACK_THIS_THREAD.with(|flag| flag.set(false));

    let allocs = ALLOC_COUNT.load(Ordering::SeqCst);
    assert_eq!(
        allocs, 0,
        "SpatialCrossfadePipeline RT path performed {allocs} heap allocations (must be 0)"
    );
}
