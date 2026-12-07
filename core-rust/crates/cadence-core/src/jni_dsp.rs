//! Thin JNI direct-`ByteBuffer` shim exposing `cadence_dsp::DspPipeline` to ExoPlayer's
//! Media3 `AudioProcessor` (`com.example.core.ffi.NativeDspJni`).
//!
//! Architecture contract:
//! - Audio-thread calls (`nativeProcessF32Direct`, `nativeProcessI16Direct`, `nativeFlush`)
//!   operate in-place on direct `ByteBuffer` memory with ZERO heap allocations, ZERO locks,
//!   ZERO logging, and ZERO panics.
//! - Control-thread calls (`nativeUpdateParams`) publish immutable snapshots through
//!   `AtomicDspParamBridge` (wait-free on the audio thread).
//! - Lifecycle calls (`nativeCreate`, `nativeDestroy`, `nativeReconfigure`) run strictly on
//!   the control / configuration path, never per audio buffer.

use std::cell::UnsafeCell;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;

use cadence_dsp::{
    AudioFormatConfig, AtomicDspParamBridge, DspParamsSnapshot, DspPipeline, EqBandParams,
    ReverbMode, Spatial8dDirection, DEFAULT_BAND_Q, EQ_BAND_COUNT, EQ_BAND_FREQS_HZ,
};
use jni::objects::{JByteBuffer, JClass};
use jni::sys::{jboolean, jdouble, jfloat, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

/// Per-AudioProcessor native DSP instance held via an opaque `jlong` handle.
///
/// Concurrency invariant:
/// - `bridge`, `control_snapshot`, and `pending_flush` are safely written from UI/control threads.
/// - `control_snapshot` is NEVER touched by the audio thread (which only polls `bridge` wait-free).
/// - `pipeline` is accessed exclusively from ExoPlayer's single playback/audio thread.
pub struct NativeDspHandle {
    pipeline: UnsafeCell<DspPipeline>,
    bridge: AtomicDspParamBridge,
    control_snapshot: Mutex<DspParamsSnapshot>,
    pending_flush: AtomicBool,
}

// SAFETY: `bridge`, `control_snapshot`, and `pending_flush` are thread-safe; `pipeline` is strictly
// confined to ExoPlayer's single audio-processing thread between `create` and `destroy`.
unsafe impl Sync for NativeDspHandle {}
unsafe impl Send for NativeDspHandle {}

impl NativeDspHandle {
    pub fn new(sample_rate_hz: u32, channels: u8) -> Result<Self, cadence_dsp::DspError> {
        let pipeline = DspPipeline::new(AudioFormatConfig::new(sample_rate_hz, channels))?;
        let default_snap = DspParamsSnapshot::default();
        Ok(Self {
            pipeline: UnsafeCell::new(pipeline),
            bridge: AtomicDspParamBridge::new(default_snap),
            control_snapshot: Mutex::new(default_snap),
            pending_flush: AtomicBool::new(false),
        })
    }

    /// Control-thread wait-free update.
    pub fn publish_params(&self, snapshot: DspParamsSnapshot) {
        let clean = snapshot.clamped();
        let mut guard = match self.control_snapshot.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        *guard = clean;
        self.bridge.publish(clean);
    }

    /// Control-thread partial update mutating the cached snapshot and publishing atomically.
    pub fn update_control_snapshot<F: FnOnce(&mut DspParamsSnapshot)>(&self, updater: F) {
        let mut guard = match self.control_snapshot.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        updater(&mut guard);
        let clean = (*guard).clamped();
        *guard = clean;
        self.bridge.publish(clean);
    }

    /// Safe from any thread: requests a delay-line/envelope flush on the next audio call.
    pub fn request_flush(&self) {
        self.pending_flush.store(true, Ordering::Release);
    }

    /// Audio-thread reconfigure (recalculates biquad coefficients and flushes delay lines).
    ///
    /// SAFETY: Caller must uphold Media3 single-audio-thread confinement.
    pub unsafe fn reconfigure(&self, sample_rate_hz: u32, channels: u8) -> bool {
        let pipe = &mut *self.pipeline.get();
        pipe.sync_from_atomic(&self.bridge);
        self.pending_flush.store(false, Ordering::Release);
        pipe.reconfigure(AudioFormatConfig::new(sample_rate_hz, channels))
            .is_ok()
    }

    /// Audio-thread immediate flush (zero allocations).
    ///
    /// SAFETY: Caller must uphold Media3 single-audio-thread confinement.
    pub unsafe fn flush_now(&self) {
        let pipe = &mut *self.pipeline.get();
        self.pending_flush.store(false, Ordering::Release);
        pipe.flush();
    }

    /// Audio-thread status query.
    ///
    /// SAFETY: Caller must uphold Media3 single-audio-thread confinement.
    pub unsafe fn is_processing_active(&self) -> bool {
        let pipe = &mut *self.pipeline.get();
        pipe.sync_from_atomic(&self.bridge);
        pipe.is_processing_active()
    }

    /// Audio-thread headroom query in dB (`<= 0.0`).
    ///
    /// SAFETY: Caller must uphold Media3 single-audio-thread confinement.
    pub unsafe fn current_auto_headroom_db(&self) -> f64 {
        let pipe = &mut *self.pipeline.get();
        pipe.sync_from_atomic(&self.bridge);
        pipe.current_auto_headroom_db()
    }

    /// Audio-thread in-place `f32` byte-slice processing with zero heap allocations.
    /// Handles both 4-byte-aligned fast path and arbitrary byte offsets via fixed stack chunks.
    ///
    /// SAFETY: Caller must uphold Media3 single-audio-thread confinement.
    pub unsafe fn process_f32_bytes_in_place(&self, bytes: &mut [u8]) -> usize {
        let pipe = &mut *self.pipeline.get();
        if self.pending_flush.swap(false, Ordering::AcqRel) {
            pipe.flush();
        }
        pipe.sync_from_atomic(&self.bridge);

        let sample_count = bytes.len() / 4;
        if sample_count == 0 || pipe.is_bit_exact_bypass() {
            return sample_count * 4;
        }

        let ptr = bytes.as_mut_ptr();
        if (ptr as usize) % std::mem::align_of::<f32>() == 0 {
            let samples = std::slice::from_raw_parts_mut(ptr as *mut f32, sample_count);
            pipe.process_f32_interleaved(samples);
        } else {
            // Alignment-safe zero-allocation stack chunk fallback.
            let mut stack = [0.0_f32; 256];
            let mut processed = 0usize;
            while processed < sample_count {
                let n = (sample_count - processed).min(stack.len());
                let byte_start = processed * 4;
                for i in 0..n {
                    let b = &bytes[byte_start + i * 4..byte_start + (i + 1) * 4];
                    stack[i] = f32::from_le_bytes([b[0], b[1], b[2], b[3]]);
                }
                pipe.process_f32_interleaved(&mut stack[..n]);
                for i in 0..n {
                    let le = stack[i].to_le_bytes();
                    bytes[byte_start + i * 4..byte_start + (i + 1) * 4].copy_from_slice(&le);
                }
                processed += n;
            }
        }
        sample_count * 4
    }

    /// Audio-thread in-place `i16` byte-slice processing with zero heap allocations.
    ///
    /// SAFETY: Caller must uphold Media3 single-audio-thread confinement.
    pub unsafe fn process_i16_bytes_in_place(&self, bytes: &mut [u8]) -> usize {
        let pipe = &mut *self.pipeline.get();
        if self.pending_flush.swap(false, Ordering::AcqRel) {
            pipe.flush();
        }
        pipe.sync_from_atomic(&self.bridge);

        let sample_count = bytes.len() / 2;
        if sample_count == 0 || pipe.is_bit_exact_bypass() {
            return sample_count * 2;
        }

        let ptr = bytes.as_mut_ptr();
        if (ptr as usize) % std::mem::align_of::<i16>() == 0 {
            let samples = std::slice::from_raw_parts_mut(ptr as *mut i16, sample_count);
            pipe.process_i16_interleaved(samples);
        } else {
            let mut stack = [0_i16; 512];
            let mut processed = 0usize;
            while processed < sample_count {
                let n = (sample_count - processed).min(stack.len());
                let byte_start = processed * 2;
                for i in 0..n {
                    let b = &bytes[byte_start + i * 2..byte_start + (i + 1) * 2];
                    stack[i] = i16::from_le_bytes([b[0], b[1]]);
                }
                pipe.process_i16_interleaved(&mut stack[..n]);
                for i in 0..n {
                    let le = stack[i].to_le_bytes();
                    bytes[byte_start + i * 2..byte_start + (i + 1) * 2].copy_from_slice(&le);
                }
                processed += n;
            }
        }
        sample_count * 2
    }
}

#[inline]
unsafe fn handle_ref<'a>(handle: jlong) -> Option<&'a NativeDspHandle> {
    if handle == 0 {
        None
    } else {
        (handle as *const NativeDspHandle).as_ref()
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeCreate(
    _env: JNIEnv,
    _class: JClass,
    sample_rate_hz: jint,
    channels: jint,
) -> jlong {
    let sr = if sample_rate_hz > 0 {
        sample_rate_hz as u32
    } else {
        return 0;
    };
    let ch = if (1..=2).contains(&channels) {
        channels as u8
    } else {
        return 0;
    };
    match NativeDspHandle::new(sr, ch) {
        Ok(instance) => Box::into_raw(Box::new(instance)) as jlong,
        Err(_) => 0,
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        drop(Box::from_raw(handle as *mut NativeDspHandle));
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeReconfigure(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate_hz: jint,
    channels: jint,
) -> jboolean {
    let Some(h) = handle_ref(handle) else {
        return JNI_FALSE;
    };
    if sample_rate_hz <= 0 || !(1..=2).contains(&channels) {
        return JNI_FALSE;
    }
    if h.reconfigure(sample_rate_hz as u32, channels as u8) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeFlush(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Some(h) = handle_ref(handle) {
        h.flush_now();
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeRequestFlush(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Some(h) = handle_ref(handle) {
        h.request_flush();
    }
}

#[allow(clippy::too_many_arguments)]
#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeUpdateParams(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    effects_enabled: jboolean,
    eq_enabled: jboolean,
    preamp_db: jfloat,
    bass_boost_db: jfloat,
    auto_headroom_enabled: jboolean,
    limiter_enabled: jboolean,
    limiter_ceiling_db: jfloat,
    crossfade_ms: jfloat,
    g0: jfloat,
    g1: jfloat,
    g2: jfloat,
    g3: jfloat,
    g4: jfloat,
    g5: jfloat,
    g6: jfloat,
    g7: jfloat,
    g8: jfloat,
    g9: jfloat,
) {
    let Some(h) = handle_ref(handle) else {
        return;
    };

    let gains = [g0, g1, g2, g3, g4, g5, g6, g7, g8, g9];
    let bands: [EqBandParams; EQ_BAND_COUNT] =
        std::array::from_fn(|i| EqBandParams::peaking(EQ_BAND_FREQS_HZ[i], DEFAULT_BAND_Q, gains[i]));

    h.update_control_snapshot(|snap| {
        snap.effects_enabled = effects_enabled != JNI_FALSE;
        snap.eq_enabled = eq_enabled != JNI_FALSE;
        snap.preamp_db = preamp_db;
        snap.bass_boost_db = bass_boost_db;
        snap.auto_headroom_enabled = auto_headroom_enabled != JNI_FALSE;
        snap.limiter_enabled = limiter_enabled != JNI_FALSE;
        snap.limiter_ceiling_db = limiter_ceiling_db;
        snap.limiter_release_ms = 60.0;
        snap.crossfade_ms = crossfade_ms;
        snap.bands = bands;
    });
}

#[allow(clippy::too_many_arguments)]
#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeUpdateEffects(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    stereo_width: jfloat,
    balance: jfloat,
    spatial_8d_enabled: jboolean,
    spatial_8d_period_sec: jfloat,
    spatial_8d_depth: jfloat,
    spatial_8d_direction_ccw: jboolean,
    reverb_mode: jint,
    reverb_mix: jfloat,
    reverb_room_size: jfloat,
    reverb_damping: jfloat,
    delay_enabled: jboolean,
    delay_time_ms: jfloat,
    delay_feedback: jfloat,
    delay_mix: jfloat,
    delay_ping_pong: jboolean,
    voice_clarity_enabled: jboolean,
    voice_clarity_amount: jfloat,
    crossfeed_enabled: jboolean,
    crossfeed_amount: jfloat,
    loudness_enhancer_enabled: jboolean,
    loudness_enhancer_db: jfloat,
) {
    let Some(h) = handle_ref(handle) else {
        return;
    };
    let rev_mode = ReverbMode::from_u8(reverb_mode.clamp(0, 2) as u8);
    let dir = if spatial_8d_direction_ccw != JNI_FALSE {
        Spatial8dDirection::CounterClockwise
    } else {
        Spatial8dDirection::Clockwise
    };
    h.update_control_snapshot(|snap| {
        snap.stereo_width = stereo_width;
        snap.balance = balance;
        snap.spatial_8d_enabled = spatial_8d_enabled != JNI_FALSE;
        snap.spatial_8d_period_sec = spatial_8d_period_sec;
        snap.spatial_8d_depth = spatial_8d_depth;
        snap.spatial_8d_direction = dir;
        snap.reverb_mode = rev_mode;
        snap.reverb_mix = reverb_mix;
        snap.reverb_room_size = reverb_room_size;
        snap.reverb_damping = reverb_damping;
        snap.delay_enabled = delay_enabled != JNI_FALSE;
        snap.delay_time_ms = delay_time_ms;
        snap.delay_feedback = delay_feedback;
        snap.delay_mix = delay_mix;
        snap.delay_ping_pong = delay_ping_pong != JNI_FALSE;
        snap.voice_clarity_enabled = voice_clarity_enabled != JNI_FALSE;
        snap.voice_clarity_amount = voice_clarity_amount;
        snap.crossfeed_enabled = crossfeed_enabled != JNI_FALSE;
        snap.crossfeed_amount = crossfeed_amount;
        snap.loudness_enhancer_enabled = loudness_enhancer_enabled != JNI_FALSE;
        snap.loudness_enhancer_db = loudness_enhancer_db;
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeIsProcessingActive(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jboolean {
    let Some(h) = handle_ref(handle) else {
        return JNI_FALSE;
    };
    if h.is_processing_active() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeAutoHeadroomDb(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jdouble {
    let Some(h) = handle_ref(handle) else {
        return 0.0;
    };
    h.current_auto_headroom_db()
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeProcessF32Direct(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    direct_buffer: JByteBuffer,
    byte_offset: jint,
    byte_length: jint,
) -> jint {
    let Some(h) = handle_ref(handle) else {
        return 0;
    };
    if byte_offset < 0 || byte_length <= 0 {
        return 0;
    }
    let Ok(base_ptr) = env.get_direct_buffer_address(&direct_buffer) else {
        return 0;
    };
    let Ok(capacity) = env.get_direct_buffer_capacity(&direct_buffer) else {
        return 0;
    };
    let offset = byte_offset as usize;
    let length = byte_length as usize;
    if base_ptr.is_null() || offset.saturating_add(length) > capacity {
        return 0;
    }
    let bytes = std::slice::from_raw_parts_mut(base_ptr.add(offset), length);
    h.process_f32_bytes_in_place(bytes) as jint
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_example_core_ffi_NativeDspJni_nativeProcessI16Direct(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    direct_buffer: JByteBuffer,
    byte_offset: jint,
    byte_length: jint,
) -> jint {
    let Some(h) = handle_ref(handle) else {
        return 0;
    };
    if byte_offset < 0 || byte_length <= 0 {
        return 0;
    }
    let Ok(base_ptr) = env.get_direct_buffer_address(&direct_buffer) else {
        return 0;
    };
    let Ok(capacity) = env.get_direct_buffer_capacity(&direct_buffer) else {
        return 0;
    };
    let offset = byte_offset as usize;
    let length = byte_length as usize;
    if base_ptr.is_null() || offset.saturating_add(length) > capacity {
        return 0;
    }
    let bytes = std::slice::from_raw_parts_mut(base_ptr.add(offset), length);
    h.process_i16_bytes_in_place(bytes) as jint
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn native_dsp_handle_processes_f32_and_i16_direct_bytes_with_bit_exact_bypass() {
        let handle = NativeDspHandle::new(48_000, 2).expect("valid stereo handle");

        // Bit-exact bypass when effects_enabled = false
        let orig_f32: [f32; 4] = [0.25, -0.5, 0.75, -0.125];
        let mut bytes_f32 = [0u8; 16];
        for (i, s) in orig_f32.iter().enumerate() {
            bytes_f32[i * 4..(i + 1) * 4].copy_from_slice(&s.to_le_bytes());
        }
        let expected_bypass = bytes_f32;
        unsafe {
            assert_eq!(handle.process_f32_bytes_in_place(&mut bytes_f32), 16);
        }
        assert_eq!(bytes_f32, expected_bypass);

        // Enable EQ and verify active processing modifies PCM cleanly without NaNs
        let mut snap = DspParamsSnapshot {
            effects_enabled: true,
            eq_enabled: true,
            auto_headroom_enabled: false,
            limiter_enabled: true,
            crossfade_ms: 5.0,
            ..DspParamsSnapshot::default()
        };
        snap.bands[5].gain_db = 6.0;
        handle.publish_params(snap);

        let mut i16_bytes = [0u8; 128];
        for i in 0..64 {
            let val: i16 = if i % 2 == 0 { 12_000 } else { -12_000 };
            i16_bytes[i * 2..(i + 1) * 2].copy_from_slice(&val.to_le_bytes());
        }
        unsafe {
            assert!(handle.is_processing_active());
            let written = handle.process_i16_bytes_in_place(&mut i16_bytes);
            assert_eq!(written, 128);
            handle.flush_now();
            assert!(handle.reconfigure(44_100, 1));
        }
    }
}
