//! Proves that `DspPipeline` performs ZERO heap allocations on the real-time
//! audio path (`sync_from_atomic`, `process_f32_interleaved`, `process_i16_interleaved`,
//! `apply_params`, and `flush`).

use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

use cadence_dsp::{
    AtomicDspParamBridge, AudioFormatConfig, DspParamsSnapshot, DspPipeline, ReverbMode,
    Spatial8dDirection,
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
fn audio_thread_processing_performs_zero_heap_allocations() {
    // Pre-allocate everything before arming the allocation counter.
    let bridge = AtomicDspParamBridge::default();
    let mut pipeline = DspPipeline::new(AudioFormatConfig::new(48_000, 2)).expect("valid stereo");

    let mut active_params = DspParamsSnapshot {
        effects_enabled: true,
        eq_enabled: true,
        preamp_db: 1.5,
        auto_headroom_enabled: true,
        limiter_enabled: true,
        limiter_ceiling_db: -0.3,
        crossfade_ms: 10.0,
        bass_boost_db: 6.0,
        stereo_width: 1.4,
        balance: 0.15,
        spatial_8d_enabled: true,
        spatial_8d_period_sec: 12.0,
        spatial_8d_depth: 0.65,
        spatial_8d_direction: Spatial8dDirection::Clockwise,
        reverb_mode: ReverbMode::Hall,
        reverb_mix: 0.25,
        reverb_room_size: 0.65,
        reverb_damping: 0.4,
        delay_enabled: true,
        delay_time_ms: 220.0,
        delay_feedback: 0.35,
        delay_mix: 0.2,
        delay_ping_pong: true,
        voice_clarity_enabled: true,
        voice_clarity_amount: 0.6,
        crossfeed_enabled: false,
        crossfeed_amount: 0.5,
        loudness_enhancer_enabled: true,
        loudness_enhancer_db: 5.0,
        ..DspParamsSnapshot::default()
    };
    active_params.bands[0].gain_db = 4.5;
    active_params.bands[4].gain_db = -2.5;
    active_params.bands[8].gain_db = 3.0;
    bridge.publish(active_params);

    let mut f32_buf = vec![0.25_f32; 8_192 * 2];
    let mut i16_buf = vec![8_192_i16; 1_024 * 2];

    // Touch thread-local once before arming so TLS is guaranteed initialized.
    TRACK_THIS_THREAD.with(|flag| flag.set(true));
    ALLOC_COUNT.store(0, Ordering::SeqCst);
    ARMED.store(true, Ordering::SeqCst);

    // Real-time audio hot path begins.
    let updated = pipeline.sync_from_atomic(&bridge);
    for &frames in &[1usize, 64, 512, 4_096, 8_192] {
        pipeline.process_f32_interleaved(&mut f32_buf[..frames * 2]);
    }
    pipeline.process_i16_interleaved(&mut i16_buf);

    // Also exercise crossfeed active (with 8D off) and Room reverb on the audio thread.
    let mut crossfeed_params = active_params;
    crossfeed_params.spatial_8d_enabled = false;
    crossfeed_params.crossfeed_enabled = true;
    crossfeed_params.reverb_mode = ReverbMode::Room;
    pipeline.apply_params(crossfeed_params);
    pipeline.process_f32_interleaved(&mut f32_buf[..2_048]);

    // Toggle effects off and flush on the audio thread.
    let mut bypass_params = active_params;
    bypass_params.effects_enabled = false;
    pipeline.apply_params(bypass_params);
    pipeline.process_f32_interleaved(&mut f32_buf[..2_048]);
    pipeline.flush();
    // Real-time audio hot path ends.

    ARMED.store(false, Ordering::SeqCst);
    TRACK_THIS_THREAD.with(|flag| flag.set(false));

    let allocs = ALLOC_COUNT.load(Ordering::SeqCst);
    assert!(updated, "bridge should have delivered the published snapshot");
    assert_eq!(
        allocs, 0,
        "real-time DSP hot path performed {allocs} heap allocations (must be 0)"
    );
}
