use std::collections::VecDeque;
use std::f32::consts::FRAC_PI_2;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use serde::{Deserialize, Serialize};

use cadence_dsp::{AtomicDspParamBridge, AudioFormatConfig, DspPipeline};

use crate::decoder::SymphoniaDecoder;
use crate::dsp::{
    estimate_loudness_offset_db, format_native_quality_badge_with_dsp, mix_dj_overlap_block,
    AtomicDspParams, CadenceResampler, RustDspConfig, Spatial8dConfig, Spatial8dProcessor,
};
use crate::error::CoreError;
use crate::ringbuf::SpscRingBuffer;
use crate::source::{AudioFormatMetadata, Decoder};

const PRELOAD_LEAD_MS: u64 = 5_000;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct RustEngineStatusSnapshot {
    pub is_playing: bool,
    pub is_active: bool,
    pub track_id: String,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub output_sample_rate_hz: u32,
    pub is_exclusive_mode: bool,
    pub is_bit_perfect_usb: bool,
    pub is_resampled: bool,
    pub quality_badge: String,
    pub transition_kind: String,
    pub last_error: Option<String>,
}

enum EngineCommand {
    Play {
        track_id: String,
        file_path: String,
        start_position_ms: u64,
        output_sample_rate_hz: u32,
        request_exclusive: bool,
        is_bit_perfect_usb: bool,
    },
    QueueNext {
        track_id: String,
        file_path: String,
    },
    Pause,
    Resume,
    Seek(u64),
    Stop,
    Shutdown,
}

struct ActiveDecoderState {
    track_id: String,
    decoder: SymphoniaDecoder,
    resampler: CadenceResampler,
    meta: AudioFormatMetadata,
    frames_output: u64,
    pcm_queue: VecDeque<f32>,
    eof_reached: bool,
}

impl ActiveDecoderState {
    fn open(track_id: String, file_path: String, output_rate_hz: u32) -> Result<Self, CoreError> {
        let decoder = SymphoniaDecoder::open(&file_path)?;
        let meta = decoder.metadata().clone();
        let resampler = CadenceResampler::new(meta.sample_rate_hz, output_rate_hz)?;
        Ok(Self {
            track_id,
            decoder,
            resampler,
            meta,
            frames_output: 0,
            pcm_queue: VecDeque::with_capacity(16_384),
            eof_reached: false,
        })
    }

    fn seek(&mut self, position_ms: u64, output_rate_hz: u32) -> Result<(), CoreError> {
        self.decoder.seek(position_ms)?;
        self.resampler.clear_pending();
        self.pcm_queue.clear();
        self.eof_reached = false;
        self.frames_output = (position_ms * u64::from(output_rate_hz)) / 1000;
        Ok(())
    }

    fn fill_at_least(&mut self, min_stereo_samples: usize) -> Result<(), CoreError> {
        let mut raw = Vec::new();
        let mut resampled = Vec::new();

        while self.pcm_queue.len() < min_stereo_samples && !self.eof_reached {
            match self.decoder.decode_next_stereo(&mut raw)? {
                true => {
                    self.resampler.process_interleaved(&raw, &mut resampled)?;
                    self.pcm_queue.extend(resampled.iter().copied());
                }
                false => {
                    self.resampler.flush_interleaved(&mut resampled)?;
                    self.pcm_queue.extend(resampled.iter().copied());
                    self.eof_reached = true;
                }
            }
        }
        Ok(())
    }

    fn remaining_estimated_ms(&self, output_rate_hz: u32) -> u64 {
        let played_ms = (self.frames_output * 1000) / u64::from(output_rate_hz.max(1));
        self.meta.duration_ms.saturating_sub(played_ms)
    }
}

/// Pure mixer helper handling gapless advance and equal-power crossfade overlap.
pub fn mix_crossfade_block(
    outgoing_interleaved: &[f32],
    incoming_interleaved: &[f32],
    start_progress: f32,
    end_progress: f32,
    out_interleaved: &mut Vec<f32>,
) {
    out_interleaved.clear();
    let total_samples = outgoing_interleaved.len().min(incoming_interleaved.len());
    let total_frames = total_samples / 2;
    if total_frames == 0 {
        return;
    }
    out_interleaved.reserve(total_frames * 2);

    for frame in 0..total_frames {
        let frac = if total_frames <= 1 {
            1.0
        } else {
            frame as f32 / (total_frames - 1) as f32
        };
        let p = (start_progress + (end_progress - start_progress) * frac).clamp(0.0, 1.0);
        // Equal-power fade curve: cos(p * pi/2) & sin(p * pi/2)
        let angle = p * FRAC_PI_2;
        let out_gain = angle.cos();
        let in_gain = angle.sin();

        let idx = frame * 2;
        out_interleaved.push(
            outgoing_interleaved[idx] * out_gain + incoming_interleaved[idx] * in_gain,
        );
        out_interleaved.push(
            outgoing_interleaved[idx + 1] * out_gain + incoming_interleaved[idx + 1] * in_gain,
        );
    }
}

struct SharedStatus {
    is_playing: AtomicBool,
    is_active: AtomicBool,
    position_ms: AtomicU64,
    duration_ms: AtomicU64,
    output_sample_rate_hz: AtomicU32,
    is_exclusive_mode: AtomicBool,
    is_bit_perfect_usb: AtomicBool,
    is_resampled: AtomicBool,
    is_effects_processed: AtomicBool,
    track_id: Mutex<String>,
    quality_badge: Mutex<String>,
    transition_kind: Mutex<String>,
    last_error: Mutex<Option<String>>,
}

impl Default for SharedStatus {
    fn default() -> Self {
        Self {
            is_playing: AtomicBool::new(false),
            is_active: AtomicBool::new(false),
            position_ms: AtomicU64::new(0),
            duration_ms: AtomicU64::new(0),
            output_sample_rate_hz: AtomicU32::new(48_000),
            is_exclusive_mode: AtomicBool::new(false),
            is_bit_perfect_usb: AtomicBool::new(false),
            is_resampled: AtomicBool::new(false),
            is_effects_processed: AtomicBool::new(false),
            track_id: Mutex::new(String::new()),
            quality_badge: Mutex::new("Ready".to_string()),
            transition_kind: Mutex::new("Gapless".to_string()),
            last_error: Mutex::new(None),
        }
    }
}

pub struct RustAudioEngine {
    dsp_params: Arc<AtomicDspParams>,
    dsp_bridge: Arc<AtomicDspParamBridge>,
    dsp_flush_epoch: Arc<AtomicU64>,
    last_dsp_config: Arc<Mutex<RustDspConfig>>,
    ring_buffer: Arc<SpscRingBuffer>,
    status: Arc<SharedStatus>,
    command_queue: Arc<Mutex<VecDeque<EngineCommand>>>,
    worker_thread: Option<JoinHandle<()>>,
    #[cfg(target_os = "android")]
    oboe_stream: Mutex<Option<android_sink::OboeStreamHolder>>,
}

impl Default for RustAudioEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl RustAudioEngine {
    pub fn new() -> Self {
        let dsp_params = Arc::new(AtomicDspParams::default());
        let dsp_bridge = Arc::new(AtomicDspParamBridge::default());
        let dsp_flush_epoch = Arc::new(AtomicU64::new(0));
        let last_dsp_config = Arc::new(Mutex::new(RustDspConfig::default()));
        // 2 seconds of stereo f32 @ 96kHz
        let ring_buffer = Arc::new(SpscRingBuffer::with_capacity(96_000 * 2 * 2));
        let status = Arc::new(SharedStatus::default());
        let command_queue = Arc::new(Mutex::new(VecDeque::new()));

        let dsp_cloned = Arc::clone(&dsp_params);
        let bridge_cloned = Arc::clone(&dsp_bridge);
        let flush_cloned = Arc::clone(&dsp_flush_epoch);
        let cfg_cloned = Arc::clone(&last_dsp_config);
        let rb_cloned = Arc::clone(&ring_buffer);
        let status_cloned = Arc::clone(&status);
        let cmd_cloned = Arc::clone(&command_queue);

        let worker_thread = thread::Builder::new()
            .name("cadence-rust-decode".to_string())
            .spawn(move || {
                decode_worker_loop(
                    dsp_cloned,
                    bridge_cloned,
                    flush_cloned,
                    cfg_cloned,
                    rb_cloned,
                    status_cloned,
                    cmd_cloned,
                );
            })
            .ok();

        Self {
            dsp_params,
            dsp_bridge,
            dsp_flush_epoch,
            last_dsp_config,
            ring_buffer,
            status,
            command_queue,
            worker_thread,
            #[cfg(target_os = "android")]
            oboe_stream: Mutex::new(None),
        }
    }

    pub fn update_dsp_config(&self, config: &RustDspConfig) -> Result<(), CoreError> {
        if config.band_gains_db.len() != 10 {
            return Err(CoreError::InvalidDspConfig {
                detail: format!("Expected 10 EQ bands, received {}", config.band_gains_db.len()),
            });
        }
        self.dsp_params.apply_config(config);
        if let Ok(mut guard) = self.last_dsp_config.lock() {
            *guard = config.clone();
        }
        let replay_gain_db = self.dsp_params.replay_gain_mb.load(Ordering::Acquire) as f32 / 100.0;
        let snapshot = config.to_cadence_dsp_snapshot(replay_gain_db, false);
        self.dsp_bridge.publish(snapshot);

        let processed = config.has_active_dsp_processing(replay_gain_db);
        self.status
            .is_effects_processed
            .store(processed, Ordering::Release);
        if processed {
            // Strict mutual exclusion: effects processing never coexists with Bit-Perfect mode.
            self.status
                .is_bit_perfect_usb
                .store(false, Ordering::Release);
            if let Ok(mut badge_guard) = self.status.quality_badge.lock() {
                if badge_guard.contains("Bit-Perfect") {
                    *badge_guard = badge_guard.replace("Bit-Perfect", "Oboe · Processed");
                } else if !badge_guard.is_empty()
                    && *badge_guard != "Ready"
                    && !badge_guard.contains("Processed")
                {
                    *badge_guard = format!("{} · Processed", *badge_guard);
                }
            }
        }
        Ok(())
    }

    pub fn play_file(
        &self,
        track_id: String,
        file_path: String,
        start_position_ms: u64,
        preferred_sample_rate_hz: u32,
        request_exclusive: bool,
        is_bit_perfect_usb: bool,
    ) -> Result<RustEngineStatusSnapshot, CoreError> {
        let meta = SymphoniaDecoder::probe_metadata(&file_path)?;
        let requested_rate = if preferred_sample_rate_hz > 0 {
            preferred_sample_rate_hz
        } else {
            meta.sample_rate_hz
        };

        #[cfg(target_os = "android")]
        let (actual_rate, actual_exclusive) = {
            let mut guard = self.oboe_stream.lock().map_err(|_| CoreError::AudioOutputError {
                detail: "Oboe stream lock poisoned".to_string(),
            })?;
            *guard = None;
            let holder = android_sink::OboeStreamHolder::open_and_start(
                Arc::clone(&self.ring_buffer),
                Arc::clone(&self.status),
                Arc::clone(&self.dsp_bridge),
                Arc::clone(&self.dsp_flush_epoch),
                requested_rate,
                request_exclusive,
            )?;
            let rate = holder.actual_sample_rate_hz;
            let excl = holder.actual_exclusive;
            *guard = Some(holder);
            (rate, excl)
        };

        #[cfg(not(target_os = "android"))]
        let (actual_rate, actual_exclusive) = (requested_rate, request_exclusive);

        let processed_active = self.status.is_effects_processed.load(Ordering::Acquire);
        let effective_bit_perfect =
            is_bit_perfect_usb && !processed_active && actual_rate == meta.sample_rate_hz;

        self.status
            .output_sample_rate_hz
            .store(actual_rate, Ordering::Release);
        self.status
            .is_exclusive_mode
            .store(actual_exclusive, Ordering::Release);
        self.status
            .is_bit_perfect_usb
            .store(effective_bit_perfect, Ordering::Release);

        self.push_command(EngineCommand::Play {
            track_id,
            file_path,
            start_position_ms,
            output_sample_rate_hz: actual_rate,
            request_exclusive: actual_exclusive,
            is_bit_perfect_usb: effective_bit_perfect,
        })?;

        Ok(self.status_snapshot())
    }

    pub fn queue_next_file(&self, track_id: String, file_path: String) -> Result<(), CoreError> {
        let _ = SymphoniaDecoder::probe_metadata(&file_path)?;
        self.push_command(EngineCommand::QueueNext {
            track_id,
            file_path,
        })
    }

    pub fn pause(&self) -> Result<RustEngineStatusSnapshot, CoreError> {
        self.push_command(EngineCommand::Pause)?;
        Ok(self.status_snapshot())
    }

    pub fn resume(&self) -> Result<RustEngineStatusSnapshot, CoreError> {
        self.push_command(EngineCommand::Resume)?;
        Ok(self.status_snapshot())
    }

    pub fn seek(&self, position_ms: u64) -> Result<RustEngineStatusSnapshot, CoreError> {
        self.push_command(EngineCommand::Seek(position_ms))?;
        Ok(self.status_snapshot())
    }

    pub fn stop(&self) -> Result<RustEngineStatusSnapshot, CoreError> {
        #[cfg(target_os = "android")]
        if let Ok(mut guard) = self.oboe_stream.lock() {
            *guard = None;
        }
        self.push_command(EngineCommand::Stop)?;
        Ok(self.status_snapshot())
    }

    pub fn status_snapshot(&self) -> RustEngineStatusSnapshot {
        let track_id = self
            .status
            .track_id
            .lock()
            .map(|g| g.clone())
            .unwrap_or_default();
        let quality_badge = self
            .status
            .quality_badge
            .lock()
            .map(|g| g.clone())
            .unwrap_or_else(|_| "Oboe".to_string());
        let transition_kind = self
            .status
            .transition_kind
            .lock()
            .map(|g| g.clone())
            .unwrap_or_else(|_| "Gapless".to_string());
        let last_error = self
            .status
            .last_error
            .lock()
            .map(|g| g.clone())
            .unwrap_or(None);

        RustEngineStatusSnapshot {
            is_playing: self.status.is_playing.load(Ordering::Acquire),
            is_active: self.status.is_active.load(Ordering::Acquire),
            track_id,
            position_ms: self.status.position_ms.load(Ordering::Acquire),
            duration_ms: self.status.duration_ms.load(Ordering::Acquire),
            output_sample_rate_hz: self.status.output_sample_rate_hz.load(Ordering::Acquire),
            is_exclusive_mode: self.status.is_exclusive_mode.load(Ordering::Acquire),
            is_bit_perfect_usb: self.status.is_bit_perfect_usb.load(Ordering::Acquire),
            is_resampled: self.status.is_resampled.load(Ordering::Acquire),
            quality_badge,
            transition_kind,
            last_error,
        }
    }

    fn push_command(&self, cmd: EngineCommand) -> Result<(), CoreError> {
        let mut queue = self
            .command_queue
            .lock()
            .map_err(|_| CoreError::AudioOutputError {
                detail: "Command queue lock poisoned".to_string(),
            })?;
        queue.push_back(cmd);
        Ok(())
    }
}

impl Drop for RustAudioEngine {
    fn drop(&mut self) {
        let _ = self.push_command(EngineCommand::Shutdown);
        if let Some(handle) = self.worker_thread.take() {
            let _ = handle.join();
        }
    }
}

fn publish_track_replay_gain_to_bridge(
    last_dsp_config: &Mutex<RustDspConfig>,
    dsp_bridge: &AtomicDspParamBridge,
    status: &SharedStatus,
    replay_gain_db: Option<f32>,
) {
    let rg = replay_gain_db.unwrap_or(0.0);
    if let Ok(cfg) = last_dsp_config.lock() {
        let snapshot = cfg.to_cadence_dsp_snapshot(rg, false);
        dsp_bridge.publish(snapshot);
        let processed = cfg.has_active_dsp_processing(rg);
        status.is_effects_processed.store(processed, Ordering::Release);
    }
}

fn decode_worker_loop(
    dsp_params: Arc<AtomicDspParams>,
    dsp_bridge: Arc<AtomicDspParamBridge>,
    dsp_flush_epoch: Arc<AtomicU64>,
    last_dsp_config: Arc<Mutex<RustDspConfig>>,
    ring_buffer: Arc<SpscRingBuffer>,
    status: Arc<SharedStatus>,
    command_queue: Arc<Mutex<VecDeque<EngineCommand>>>,
) {
    let mut active: Option<ActiveDecoderState> = None;
    let mut queued_next: Option<(String, String)> = None;
    let mut preopened_next: Option<ActiveDecoderState> = None;
    let mut crossfade_active = false;
    let mut bit_perfect_usb_requested = false;
    let mut crossfade_frames_elapsed: u64 = 0;
    let mut crossfade_total_frames: u64 = 0;
    #[cfg(not(target_os = "android"))]
    let mut host_dsp = DspPipeline::new(AudioFormatConfig::new(48_000, 2)).ok();
    let mut spatial8d = Spatial8dProcessor::new(48_000);
    let mut work_block = Vec::<f32>::with_capacity(2048);
    let mut next_block = Vec::<f32>::with_capacity(2048);
    let mut mixed_block = Vec::<f32>::with_capacity(2048);
    let mut scratch_block = Vec::<f32>::with_capacity(2048);

    loop {
        let pending_cmds: Vec<EngineCommand> = if let Ok(mut guard) = command_queue.lock() {
            guard.drain(..).collect()
        } else {
            Vec::new()
        };

        for cmd in pending_cmds {
            match cmd {
                EngineCommand::Shutdown => return,
                EngineCommand::Stop => {
                    active = None;
                    queued_next = None;
                    preopened_next = None;
                    crossfade_active = false;
                    bit_perfect_usb_requested = false;
                    spatial8d.reset();
                    #[cfg(not(target_os = "android"))]
                    if let Some(dsp) = host_dsp.as_mut() {
                        dsp.flush();
                    }
                    dsp_flush_epoch.fetch_add(1, Ordering::Release);
                    ring_buffer.clear();
                    status.is_playing.store(false, Ordering::Release);
                    status.is_active.store(false, Ordering::Release);
                    status.position_ms.store(0, Ordering::Release);
                }
                EngineCommand::Pause => {
                    crossfade_active = false;
                    status.is_playing.store(false, Ordering::Release);
                }
                EngineCommand::Resume => {
                    if active.is_some() {
                        status.is_playing.store(true, Ordering::Release);
                    }
                }
                EngineCommand::Seek(pos_ms) => {
                    let out_rate = status.output_sample_rate_hz.load(Ordering::Acquire);
                    if let Some(cur) = active.as_mut() {
                        ring_buffer.clear();
                        crossfade_active = false;
                        spatial8d.reset();
                        #[cfg(not(target_os = "android"))]
                        if let Some(dsp) = host_dsp.as_mut() {
                            dsp.flush();
                        }
                        dsp_flush_epoch.fetch_add(1, Ordering::Release);
                        if let Err(err) = cur.seek(pos_ms, out_rate) {
                            set_last_error(&status, Some(err.to_string()));
                        } else {
                            status.position_ms.store(pos_ms, Ordering::Release);
                        }
                    }
                }
                EngineCommand::QueueNext {
                    track_id,
                    file_path,
                } => {
                    queued_next = Some((track_id, file_path));
                    preopened_next = None;
                }
                EngineCommand::Play {
                    track_id,
                    file_path,
                    start_position_ms,
                    output_sample_rate_hz,
                    request_exclusive,
                    is_bit_perfect_usb,
                } => {
                    ring_buffer.clear();
                    #[cfg(not(target_os = "android"))]
                    if let Some(dsp) = host_dsp.as_mut() {
                        let _ = dsp.reconfigure(AudioFormatConfig::new(output_sample_rate_hz, 2));
                    }
                    dsp_flush_epoch.fetch_add(1, Ordering::Release);
                    spatial8d.set_sample_rate(output_sample_rate_hz);
                    spatial8d.reset();
                    crossfade_active = false;
                    bit_perfect_usb_requested = is_bit_perfect_usb;
                    preopened_next = None;

                    match ActiveDecoderState::open(track_id.clone(), file_path, output_sample_rate_hz) {
                        Ok(mut state) => {
                            if start_position_ms > 0 {
                                let _ = state.seek(start_position_ms, output_sample_rate_hz);
                            }
                            let _ = state.fill_at_least(1024);
                            let rg_or_r128 = state.meta.replay_gain_db.or_else(|| {
                                let slice: Vec<f32> = state.pcm_queue.iter().copied().collect();
                                estimate_loudness_offset_db(&slice)
                            });
                            dsp_params.set_track_replay_gain(rg_or_r128);
                            publish_track_replay_gain_to_bridge(
                                &last_dsp_config,
                                &dsp_bridge,
                                &status,
                                rg_or_r128,
                            );
                            set_transition_kind(
                                &status,
                                if request_exclusive { "Exclusive Fade" } else { "Gapless" },
                            );
                            update_status_for_active(
                                &status,
                                &state,
                                output_sample_rate_hz,
                                is_bit_perfect_usb,
                            );
                            status.is_active.store(true, Ordering::Release);
                            status.is_playing.store(true, Ordering::Release);
                            set_last_error(&status, None);
                            active = Some(state);
                        }
                        Err(err) => {
                            active = None;
                            status.is_playing.store(false, Ordering::Release);
                            status.is_active.store(false, Ordering::Release);
                            set_last_error(&status, Some(err.to_string()));
                        }
                    }
                }
            }
        }

        if !status.is_playing.load(Ordering::Acquire) {
            thread::sleep(Duration::from_millis(12));
            continue;
        }

        let Some(cur) = active.as_mut() else {
            thread::sleep(Duration::from_millis(12));
            continue;
        };

        let out_rate = status.output_sample_rate_hz.load(Ordering::Acquire).max(8_000);
        if ring_buffer.available_write() < 2048 {
            thread::sleep(Duration::from_millis(4));
            continue;
        }

        let block_frames = 512usize;
        let block_samples = block_frames * 2;
        if let Err(err) = cur.fill_at_least(block_samples) {
            set_last_error(&status, Some(err.to_string()));
            status.is_playing.store(false, Ordering::Release);
            continue;
        }

        let dj_mode = dsp_params.dj_mode_enabled.load(Ordering::Relaxed);
        let crossfade_ms = if dj_mode {
            u64::from(dsp_params.dj_transition_ms.load(Ordering::Relaxed)).clamp(2_000, 12_000)
        } else {
            u64::from(dsp_params.crossfade_ms.load(Ordering::Relaxed))
        };
        let gapless = dsp_params.gapless_enabled.load(Ordering::Relaxed);
        let remaining_ms = cur.remaining_estimated_ms(out_rate);

        // Pre-open and demux next track at least 5s before end.
        if preopened_next.is_none()
            && queued_next.is_some()
            && (remaining_ms <= crossfade_ms.max(PRELOAD_LEAD_MS) || cur.eof_reached)
        {
            if let Some((next_id, next_path)) = queued_next.take() {
                if let Ok(mut next_state) = ActiveDecoderState::open(next_id, next_path, out_rate) {
                    let _ = next_state.fill_at_least(block_samples * 4);
                    preopened_next = Some(next_state);
                }
            }
        }

        if !crossfade_active
            && crossfade_ms > 0
            && preopened_next.is_some()
            && remaining_ms <= crossfade_ms
            && cur.meta.duration_ms > crossfade_ms * 2
        {
            crossfade_active = true;
            crossfade_frames_elapsed = 0;
            crossfade_total_frames = ((crossfade_ms * u64::from(out_rate)) / 1000).max(512);
            set_transition_kind(&status, if dj_mode { "DJ Crossfade" } else { "Crossfade" });
        }

        if cur.pcm_queue.is_empty() && cur.eof_reached {
            if let Some(next_state) = preopened_next.take() {
                if gapless || crossfade_ms > 0 {
                    let rg_or_r128 = next_state.meta.replay_gain_db.or_else(|| {
                        let slice: Vec<f32> = next_state.pcm_queue.iter().copied().collect();
                        estimate_loudness_offset_db(&slice)
                    });
                    dsp_params.set_track_replay_gain(rg_or_r128);
                    publish_track_replay_gain_to_bridge(
                        &last_dsp_config,
                        &dsp_bridge,
                        &status,
                        rg_or_r128,
                    );
                    dsp_flush_epoch.fetch_add(1, Ordering::Release);
                    set_transition_kind(&status, "Gapless");
                    update_status_for_active(
                        &status,
                        &next_state,
                        out_rate,
                        bit_perfect_usb_requested,
                    );
                    active = Some(next_state);
                    crossfade_active = false;
                    continue;
                }
            }
            status.is_playing.store(false, Ordering::Release);
            active = None;
            continue;
        }

        work_block.clear();
        let take_count = block_samples.min(cur.pcm_queue.len());
        for _ in 0..take_count {
            if let Some(s) = cur.pcm_queue.pop_front() {
                work_block.push(s);
            }
        }
        cur.frames_output += (work_block.len() / 2) as u64;
        status.position_ms.store(
            (cur.frames_output * 1000) / u64::from(out_rate),
            Ordering::Release,
        );

        let final_block: &[f32] = if crossfade_active {
            if let Some(next_state) = preopened_next.as_mut() {
                let _ = next_state.fill_at_least(work_block.len());
                next_block.clear();
                let next_take = work_block.len().min(next_state.pcm_queue.len());
                for _ in 0..next_take {
                    if let Some(s) = next_state.pcm_queue.pop_front() {
                        next_block.push(s);
                    }
                }
                next_state.frames_output += (next_block.len() / 2) as u64;
                let frames_here = (work_block.len().min(next_block.len()) / 2) as u64;
                let start_p = crossfade_frames_elapsed as f32 / crossfade_total_frames as f32;
                crossfade_frames_elapsed += frames_here;
                let end_p = crossfade_frames_elapsed as f32 / crossfade_total_frames as f32;

                if dj_mode {
                    mix_dj_overlap_block(&work_block, &next_block, start_p, end_p, &mut mixed_block);
                } else {
                    mix_crossfade_block(&work_block, &next_block, start_p, end_p, &mut mixed_block);
                }
                if crossfade_frames_elapsed >= crossfade_total_frames {
                    if let Some(promoted) = preopened_next.take() {
                        let rg_or_r128 = promoted.meta.replay_gain_db.or_else(|| {
                            let slice: Vec<f32> = promoted.pcm_queue.iter().copied().collect();
                            estimate_loudness_offset_db(&slice)
                        });
                        dsp_params.set_track_replay_gain(rg_or_r128);
                        publish_track_replay_gain_to_bridge(
                            &last_dsp_config,
                            &dsp_bridge,
                            &status,
                            rg_or_r128,
                        );
                        update_status_for_active(
                            &status,
                            &promoted,
                            out_rate,
                            bit_perfect_usb_requested,
                        );
                        active = Some(promoted);
                        crossfade_active = false;
                    }
                }
                &mixed_block
            } else {
                &work_block
            }
        } else {
            &work_block
        };

        scratch_block.clear();
        scratch_block.extend_from_slice(final_block);

        #[cfg(not(target_os = "android"))]
        if let Some(dsp) = host_dsp.as_mut() {
            dsp.sync_from_atomic(&dsp_bridge);
            dsp.process_f32_interleaved(&mut scratch_block);
        }

        let spatial_cfg = Spatial8dConfig {
            enabled: !bit_perfect_usb_requested
                && dsp_params.spatial_8d_enabled.load(Ordering::Relaxed),
            intensity: dsp_params.spatial_8d_intensity_milli.load(Ordering::Relaxed) as f32 / 1000.0,
            speed_hz: dsp_params.spatial_8d_speed_mhz.load(Ordering::Relaxed) as f32 / 1000.0,
            mono_output: false,
        };
        spatial8d.update_config(spatial_cfg);
        spatial8d.process_interleaved_stereo(&mut scratch_block);

        let mut offset = 0usize;
        while offset < scratch_block.len() {
            let written = ring_buffer.push_slice(&scratch_block[offset..]);
            if written == 0 {
                thread::sleep(Duration::from_millis(2));
            } else {
                offset += written;
            }
        }
    }
}

fn update_status_for_active(
    status: &SharedStatus,
    state: &ActiveDecoderState,
    output_sample_rate_hz: u32,
    is_bit_perfect_usb: bool,
) {
    let is_processed = status.is_effects_processed.load(Ordering::Acquire);
    let effective_bit_perfect =
        is_bit_perfect_usb && !is_processed && state.meta.sample_rate_hz == output_sample_rate_hz;
    if let Ok(mut guard) = status.track_id.lock() {
        *guard = state.track_id.clone();
    }
    status
        .duration_ms
        .store(state.meta.duration_ms, Ordering::Release);
    status
        .is_bit_perfect_usb
        .store(effective_bit_perfect, Ordering::Release);
    status.is_resampled.store(
        state.meta.sample_rate_hz != output_sample_rate_hz,
        Ordering::Release,
    );
    let badge = format_native_quality_badge_with_dsp(
        &state.meta.codec,
        state.meta.bits_per_sample,
        state.meta.sample_rate_hz,
        output_sample_rate_hz,
        effective_bit_perfect,
        state.meta.is_lossless,
        is_processed,
    );
    if let Ok(mut guard) = status.quality_badge.lock() {
        *guard = badge;
    }
}

fn set_last_error(status: &SharedStatus, err: Option<String>) {
    if let Ok(mut guard) = status.last_error.lock() {
        *guard = err;
    }
}

fn set_transition_kind(status: &SharedStatus, kind: &str) {
    if let Ok(mut guard) = status.transition_kind.lock() {
        *guard = kind.to_string();
    }
}

#[cfg(target_os = "android")]
mod android_sink {
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::sync::Arc;

    use cadence_dsp::{AtomicDspParamBridge, AudioFormatConfig, DspPipeline};
    use oboe::{
        AudioOutputCallback, AudioOutputStreamSafe, AudioStream, AudioStreamBase,
        AudioStreamBuilder, ContentType, DataCallbackResult, Output, PerformanceMode, SharingMode,
        Usage,
    };

    use super::SharedStatus;
    use crate::error::CoreError;
    use crate::ringbuf::SpscRingBuffer;

    struct CallbackData {
        ring_buffer: Arc<SpscRingBuffer>,
        status: Arc<SharedStatus>,
        dsp_bridge: Arc<AtomicDspParamBridge>,
        dsp_flush_epoch: Arc<AtomicU64>,
        last_flush_epoch: u64,
        dsp_pipeline: DspPipeline,
    }

    impl AudioOutputCallback for CallbackData {
        type FrameType = (f32, oboe::Stereo);

        /// Strictly lock-free, wait-free, and allocation-free audio callback running
        /// `cadence_dsp::DspPipeline` directly at hardware buffer latency!
        fn on_audio_ready(
            &mut self,
            stream: &mut dyn AudioOutputStreamSafe,
            frames: &mut [(f32, f32)],
        ) -> DataCallbackResult {
            let playing = self.status.is_playing.load(Ordering::Acquire);
            if !playing {
                for frame in frames.iter_mut() {
                    *frame = (0.0, 0.0);
                }
                return DataCallbackResult::Continue;
            }

            let actual_sr = stream.get_sample_rate().max(8_000) as u32;
            if self.dsp_pipeline.sample_rate_hz() != actual_sr {
                let _ = self
                    .dsp_pipeline
                    .reconfigure(AudioFormatConfig::new(actual_sr, 2));
            }

            let epoch = self.dsp_flush_epoch.load(Ordering::Acquire);
            if epoch != self.last_flush_epoch {
                self.last_flush_epoch = epoch;
                self.dsp_pipeline.flush();
            }

            // Wait-free atomic parameter poll (zero locks, zero allocations).
            self.dsp_pipeline.sync_from_atomic(&self.dsp_bridge);

            // Read interleaved stereo PCM into fixed stack chunk, process in-place via
            // `cadence_dsp::DspPipeline` (bit-exact no-op when bypassed), and write frames.
            let mut chunk = [0.0f32; 512];
            let mut frame_offset = 0usize;
            while frame_offset < frames.len() {
                let batch_frames = (frames.len() - frame_offset).min(256);
                let sample_count = batch_frames * 2;
                let read = self.ring_buffer.pop_slice(&mut chunk[..sample_count]);
                for s in &mut chunk[read..sample_count] {
                    *s = 0.0;
                }
                self.dsp_pipeline
                    .process_f32_interleaved(&mut chunk[..sample_count]);
                for i in 0..batch_frames {
                    frames[frame_offset + i] = (chunk[i * 2], chunk[i * 2 + 1]);
                }
                frame_offset += batch_frames;
            }

            DataCallbackResult::Continue
        }
    }

    pub struct OboeStreamHolder {
        stream: oboe::AudioStreamAsync<Output, CallbackData>,
        pub actual_sample_rate_hz: u32,
        pub actual_exclusive: bool,
    }

    impl OboeStreamHolder {
        pub fn open_and_start(
            ring_buffer: Arc<SpscRingBuffer>,
            status: Arc<SharedStatus>,
            dsp_bridge: Arc<AtomicDspParamBridge>,
            dsp_flush_epoch: Arc<AtomicU64>,
            preferred_sample_rate_hz: u32,
            request_exclusive: bool,
        ) -> Result<Self, CoreError> {
            let sharing = if request_exclusive {
                SharingMode::Exclusive
            } else {
                SharingMode::Shared
            };

            let initial_rate = preferred_sample_rate_hz.clamp(8_000, 384_000);
            let make_callback = || -> Result<CallbackData, CoreError> {
                let mut pipeline = DspPipeline::new(AudioFormatConfig::new(initial_rate, 2))
                    .map_err(|err| CoreError::InvalidDspConfig {
                        detail: err.to_string(),
                    })?;
                pipeline.sync_from_atomic(&dsp_bridge);
                let current_epoch = dsp_flush_epoch.load(Ordering::Acquire);
                Ok(CallbackData {
                    ring_buffer: Arc::clone(&ring_buffer),
                    status: Arc::clone(&status),
                    dsp_bridge: Arc::clone(&dsp_bridge),
                    dsp_flush_epoch: Arc::clone(&dsp_flush_epoch),
                    last_flush_epoch: current_epoch,
                    dsp_pipeline: pipeline,
                })
            };

            let build_attempt = AudioStreamBuilder::default()
                .set_direction::<Output>()
                .set_performance_mode(PerformanceMode::LowLatency)
                .set_sharing_mode(sharing)
                .set_usage(Usage::Media)
                .set_content_type(ContentType::Music)
                .set_channel_count::<oboe::Stereo>()
                .set_format::<f32>()
                .set_sample_rate(initial_rate as i32)
                .set_callback(make_callback()?)
                .open_stream();

            let mut stream = match build_attempt {
                Ok(s) => s,
                Err(_) if request_exclusive => {
                    // Graceful fallback to shared mode / OpenSL ES per Android 9+ spec
                    AudioStreamBuilder::default()
                        .set_direction::<Output>()
                        .set_performance_mode(PerformanceMode::LowLatency)
                        .set_sharing_mode(SharingMode::Shared)
                        .set_usage(Usage::Media)
                        .set_content_type(ContentType::Music)
                        .set_channel_count::<oboe::Stereo>()
                        .set_format::<f32>()
                        .set_sample_rate(initial_rate as i32)
                        .set_callback(make_callback()?)
                        .open_stream()
                        .map_err(|err| CoreError::AudioOutputError {
                            detail: format!("Oboe shared stream open failed: {err:?}"),
                        })?
                }
                Err(err) => {
                    return Err(CoreError::AudioOutputError {
                        detail: format!("Oboe stream open failed: {err:?}"),
                    });
                }
            };

            let actual_rate = stream.get_sample_rate().max(8_000) as u32;
            let actual_exclusive = stream.get_sharing_mode() == SharingMode::Exclusive;

            stream.start().map_err(|err| CoreError::AudioOutputError {
                detail: format!("Oboe stream start failed: {err:?}"),
            })?;

            Ok(Self {
                stream,
                actual_sample_rate_hz: actual_rate,
                actual_exclusive,
            })
        }
    }

    impl Drop for OboeStreamHolder {
        fn drop(&mut self) {
            let _ = self.stream.stop();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crossfade_mixer_produces_smooth_equal_power_overlap() {
        let out_sig = vec![1.0f32; 8]; // 4 frames
        let in_sig = vec![1.0f32; 8];
        let mut mixed = Vec::new();
        mix_crossfade_block(&out_sig, &in_sig, 0.0, 1.0, &mut mixed);
        assert_eq!(mixed.len(), 8);
        // At start p=0 => 1.0, at midpoint p=0.5 => sqrt(2) ~= 1.414, at end p=1 => 1.0
        assert!((mixed[0] - 1.0).abs() < 0.01);
        assert!((mixed[6] - 1.0).abs() < 0.01);
        assert!(mixed.iter().all(|s| s.is_finite()));
    }

    #[test]
    fn engine_status_snapshot_and_dsp_validation() {
        let engine = RustAudioEngine::new();
        let err = engine
            .update_dsp_config(&RustDspConfig {
                band_gains_db: vec![0.0; 5],
                ..Default::default()
            })
            .expect_err("must reject wrong band count");
        assert!(matches!(err, CoreError::InvalidDspConfig { .. }));

        engine
            .update_dsp_config(&RustDspConfig::default())
            .expect("valid 10-band config");
        let snap = engine.status_snapshot();
        assert!(!snap.is_playing);
    }

    #[test]
    fn update_status_clears_bit_perfect_when_next_track_requires_resampling() {
        let dir = std::env::temp_dir();
        let wav_path = dir.join("cadence_rate_mismatch_status.wav");
        crate::decoder::test_helpers::write_test_wav(&wav_path, 44_100, 100, 440.0);

        let state = ActiveDecoderState::open(
            "local:44k".to_string(),
            wav_path.to_string_lossy().to_string(),
            96_000,
        )
        .expect("open 44.1k wav targeting 96k output");

        let status = SharedStatus::default();
        update_status_for_active(&status, &state, 96_000, true);
        assert!(!status.is_bit_perfect_usb.load(Ordering::Acquire));
        assert!(status.is_resampled.load(Ordering::Acquire));

        let native_state = ActiveDecoderState::open(
            "local:44k_native".to_string(),
            wav_path.to_string_lossy().to_string(),
            44_100,
        )
        .expect("open 44.1k wav targeting 44.1k output");
        update_status_for_active(&status, &native_state, 44_100, true);
        let _ = std::fs::remove_file(&wav_path);

        assert!(status.is_bit_perfect_usb.load(Ordering::Acquire));
        assert!(!status.is_resampled.load(Ordering::Acquire));
    }
}
