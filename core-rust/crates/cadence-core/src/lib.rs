pub mod contracts;
pub mod crossfade_bridge;
pub mod decoder;
pub mod dsp;
pub mod engine;
pub mod error;
pub mod jni_dsp;
pub mod lyrics;
pub mod playlist;
pub mod ringbuf;
pub mod scrobble;
pub mod source;

use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::sync::OnceLock;

use serde::{Deserialize, Serialize};

pub use contracts::{DataApiHealthStatus, DataApiQuotaEstimate, HealthResponseContract};
pub use crossfade_bridge::{
    FfiCrossfadeControl, FfiCrossfadeSettings, FfiCrossfadeTelemetry, FfiSpatialBusConfig,
    FfiTransitionPlanRequest, FfiTransitionPlanSummary,
};
pub use dsp::{
    DjTransitionMode, DjTransitionPlan, EqPreset, RustDspConfig, Spatial8dConfig, TempoEstimate,
};
pub use engine::{RustAudioEngine, RustEngineStatusSnapshot};
pub use error::CoreError;
pub use lyrics::{
    find_active_line_index, LrcLyricsParser, LyricsDocument, LyricsProvider, SyncedLyricLine,
};
pub use playlist::{
    jaro_winkler_similarity, normalize_match_title, ParsedPlaylist, PlaylistExporter,
    PlaylistImporter, PlaylistTrackEntry, StandardPlaylistPortability,
};
pub use scrobble::{
    evaluate_scrobble_eligibility, InMemoryScrobbler, ScrobbleDecision, ScrobbleTrack, Scrobbler,
};
pub use source::AudioFormatMetadata;

uniffi::setup_scaffolding!();

pub const PAGE_ALIGNMENT_BYTES: u64 = 16_384;

static ENGINE_SINGLETON: OnceLock<RustAudioEngine> = OnceLock::new();

fn global_engine() -> &'static RustAudioEngine {
    ENGINE_SINGLETON.get_or_init(RustAudioEngine::new)
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, uniffi::Record)]
pub struct EngineHandshake {
    pub engine_name: String,
    pub engine_version: String,
    pub target_arch: String,
    pub page_alignment_bytes: u64,
    pub greeting: String,
}

#[uniffi::export]
pub fn core_page_alignment_bytes() -> u64 {
    PAGE_ALIGNMENT_BYTES
}

#[uniffi::export]
pub fn hello_rust_core(caller: String) -> Result<EngineHandshake, CoreError> {
    let trimmed = caller.trim();
    if trimmed.is_empty() {
        return Err(CoreError::EmptyCaller);
    }

    tracing::info!(caller = trimmed, "Rust audio core handshake requested");

    Ok(EngineHandshake {
        engine_name: "cadence-core".to_string(),
        engine_version: env!("CARGO_PKG_VERSION").to_string(),
        target_arch: std::env::consts::ARCH.to_string(),
        page_alignment_bytes: PAGE_ALIGNMENT_BYTES,
        greeting: format!("Hello from Rust cadence-core, {trimmed}!"),
    })
}

#[uniffi::export]
pub fn rust_compiled_codecs() -> Vec<String> {
    decoder::symphonia_compiled_codecs()
}

#[uniffi::export]
pub fn probe_audio_file(file_path: String) -> Result<AudioFormatMetadata, CoreError> {
    decoder::SymphoniaDecoder::probe_metadata(&file_path)
}

#[uniffi::export]
pub fn engine_play_file(
    track_id: String,
    file_path: String,
    start_position_ms: u64,
    preferred_sample_rate_hz: u32,
    request_exclusive: bool,
    is_bit_perfect_usb: bool,
) -> Result<RustEngineStatusSnapshot, CoreError> {
    global_engine().play_file(
        track_id,
        file_path,
        start_position_ms,
        preferred_sample_rate_hz,
        request_exclusive,
        is_bit_perfect_usb,
    )
}

#[uniffi::export]
pub fn engine_queue_next_file(track_id: String, file_path: String) -> Result<(), CoreError> {
    global_engine().queue_next_file(track_id, file_path)
}

#[uniffi::export]
pub fn engine_pause() -> Result<RustEngineStatusSnapshot, CoreError> {
    global_engine().pause()
}

#[uniffi::export]
pub fn engine_resume() -> Result<RustEngineStatusSnapshot, CoreError> {
    global_engine().resume()
}

#[uniffi::export]
pub fn engine_seek(position_ms: u64) -> Result<RustEngineStatusSnapshot, CoreError> {
    global_engine().seek(position_ms)
}

#[uniffi::export]
pub fn engine_stop() -> Result<RustEngineStatusSnapshot, CoreError> {
    global_engine().stop()
}

#[uniffi::export]
pub fn engine_update_dsp(config: RustDspConfig) -> Result<(), CoreError> {
    global_engine().update_dsp_config(&config)
}

#[uniffi::export]
pub fn dsp_compute_auto_headroom_db(config: RustDspConfig, sample_rate_hz: u32) -> f64 {
    let sr = f64::from(sample_rate_hz.clamp(8_000, 384_000));
    let snapshot = config.to_cadence_dsp_snapshot(0.0, false);
    let coeffs = snapshot.design_eq_coeffs(sr);
    snapshot.compute_auto_headroom_db(&coeffs, sr)
}

#[uniffi::export]
pub fn engine_status() -> RustEngineStatusSnapshot {
    global_engine().status_snapshot()
}

#[uniffi::export]
pub fn parse_m3u_playlist(raw: String, default_title: String) -> Result<ParsedPlaylist, CoreError> {
    StandardPlaylistPortability.import_m3u(&raw, &default_title)
}

#[uniffi::export]
pub fn parse_json_playlist(raw: String, default_title: String) -> Result<ParsedPlaylist, CoreError> {
    StandardPlaylistPortability.import_json(&raw, &default_title)
}

#[uniffi::export]
pub fn export_m3u_playlist(playlist: ParsedPlaylist) -> Result<String, CoreError> {
    StandardPlaylistPortability.export_m3u(&playlist)
}

#[uniffi::export]
pub fn export_json_playlist(playlist: ParsedPlaylist) -> Result<String, CoreError> {
    StandardPlaylistPortability.export_json(&playlist)
}

#[uniffi::export]
pub fn rust_normalize_match_title(raw: String) -> String {
    normalize_match_title(&raw)
}

#[uniffi::export]
pub fn rust_jaro_winkler_similarity(left: String, right: String) -> f64 {
    jaro_winkler_similarity(&left, &right)
}

#[uniffi::export]
pub fn parse_lrc_lyrics(raw: String) -> Result<LyricsDocument, CoreError> {
    LrcLyricsParser.parse(&raw)
}

#[uniffi::export]
pub fn active_lyric_line_index(lines: Vec<SyncedLyricLine>, position_ms: i64) -> i32 {
    find_active_line_index(&lines, position_ms)
}

#[uniffi::export]
pub fn rust_evaluate_scrobble(duration_seconds: u32, listened_ms: u64) -> ScrobbleDecision {
    evaluate_scrobble_eligibility(duration_seconds, listened_ms)
}

#[uniffi::export]
pub fn rust_redact_stream_url(raw_url: String) -> String {
    extractor::redact_stream_url(&raw_url)
}

#[uniffi::export]
pub fn rust_validate_playback_uri(
    raw_uri: String,
    allowed_hosts: Vec<String>,
) -> Result<String, CoreError> {
    extractor::validate_https_playback_uri(&raw_uri, &allowed_hosts)
        .map_err(|err| CoreError::EngineState(err.to_string()))
}

#[uniffi::export]
pub fn rust_verify_profile_pack_json(
    raw_json: String,
    min_pack_version: u32,
    now_epoch_sec: u64,
) -> Result<bool, CoreError> {
    let validator = extractor::ProfilePackValidator {
        min_accepted_pack_version: min_pack_version,
    };
    validator
        .verify_json(&raw_json, now_epoch_sec)
        .map(|_| true)
        .map_err(|err| CoreError::EngineState(err.to_string()))
}

#[uniffi::export]
pub fn rust_plan_dj_transition(
    requested_mode: DjTransitionMode,
    duration_ms: u32,
    outgoing_tempo: Option<TempoEstimate>,
    incoming_tempo: Option<TempoEstimate>,
) -> DjTransitionPlan {
    dsp::plan_dj_transition(requested_mode, duration_ms, outgoing_tempo, incoming_tempo)
}

#[uniffi::export]
pub fn crossfade_update_settings(settings: FfiCrossfadeSettings) -> Result<(), CoreError> {
    crossfade_bridge::global_crossfade_controller().update_settings(settings)
}

#[uniffi::export]
pub fn crossfade_configure_spatial_bus(config: FfiSpatialBusConfig) -> Result<(), CoreError> {
    crossfade_bridge::global_crossfade_controller().configure_spatial_bus(config)
}

#[uniffi::export]
pub fn crossfade_submit_transition_hints_json(hints_json: String) -> Result<String, CoreError> {
    crossfade_bridge::global_crossfade_controller().submit_hints_json(&hints_json)
}

#[uniffi::export]
pub fn crossfade_plan_and_arm_transition(
    request: FfiTransitionPlanRequest,
) -> Result<FfiTransitionPlanSummary, CoreError> {
    crossfade_bridge::global_crossfade_controller().plan_and_arm_transition(request)
}

#[uniffi::export]
pub fn crossfade_send_control(
    command: FfiCrossfadeControl,
) -> Result<FfiCrossfadeTelemetry, CoreError> {
    crossfade_bridge::global_crossfade_controller().send_control(command)
}

#[uniffi::export]
pub fn crossfade_telemetry() -> Result<FfiCrossfadeTelemetry, CoreError> {
    crossfade_bridge::global_crossfade_controller().telemetry()
}

#[derive(Debug, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
enum CAbiCommand {
    Play {
        track_id: String,
        file_path: String,
        start_position_ms: u64,
        preferred_sample_rate_hz: u32,
        request_exclusive: bool,
        is_bit_perfect_usb: bool,
    },
    QueueNext {
        track_id: String,
        file_path: String,
    },
    Pause,
    Resume,
    Seek {
        position_ms: u64,
    },
    Stop,
    UpdateDsp {
        config: RustDspConfig,
    },
    Status,
}

/// Optional C-ABI entrypoint returning a JSON-serialized `EngineHandshake`
/// for diagnostics before generated UniFFI bindings are refreshed.
/// Caller must release non-null pointers via `cadence_free_c_string`.
#[no_mangle]
pub unsafe extern "C" fn cadence_hello_json(caller_ptr: *const c_char) -> *mut c_char {
    let caller = match cstr_to_string(caller_ptr) {
        Ok(s) => s,
        Err(err_json) => return to_raw_c_string(err_json),
    };

    let json = match hello_rust_core(caller) {
        Ok(handshake) => serialize_or_error(&handshake),
        Err(err) => error_json("core_error", &err.to_string()),
    };
    to_raw_c_string(json)
}

#[no_mangle]
pub unsafe extern "C" fn cadence_probe_audio_json(path_ptr: *const c_char) -> *mut c_char {
    let path = match cstr_to_string(path_ptr) {
        Ok(s) => s,
        Err(err_json) => return to_raw_c_string(err_json),
    };
    let json = match probe_audio_file(path) {
        Ok(meta) => serialize_or_error(&meta),
        Err(err) => error_json("probe_error", &err.to_string()),
    };
    to_raw_c_string(json)
}

#[no_mangle]
pub unsafe extern "C" fn cadence_redact_url_json(url_ptr: *const c_char) -> *mut c_char {
    let url = match cstr_to_string(url_ptr) {
        Ok(s) => s,
        Err(err_json) => return to_raw_c_string(err_json),
    };
    let redacted = rust_redact_stream_url(url);
    to_raw_c_string(serde_json::json!({ "redacted_url": redacted }).to_string())
}

#[no_mangle]
pub unsafe extern "C" fn cadence_verify_profile_pack_json(
    pack_json_ptr: *const c_char,
    min_pack_version: u32,
    now_epoch_sec: u64,
) -> *mut c_char {
    let raw = match cstr_to_string(pack_json_ptr) {
        Ok(s) => s,
        Err(err_json) => return to_raw_c_string(err_json),
    };
    let json = match rust_verify_profile_pack_json(raw, min_pack_version, now_epoch_sec) {
        Ok(valid) => serde_json::json!({ "valid": valid }).to_string(),
        Err(err) => error_json("invalid_profile_pack", &err.to_string()),
    };
    to_raw_c_string(json)
}

#[no_mangle]
pub unsafe extern "C" fn cadence_engine_command_json(cmd_json_ptr: *const c_char) -> *mut c_char {
    let raw_cmd = match cstr_to_string(cmd_json_ptr) {
        Ok(s) => s,
        Err(err_json) => return to_raw_c_string(err_json),
    };

    let parsed: CAbiCommand = match serde_json::from_str(&raw_cmd) {
        Ok(c) => c,
        Err(err) => return to_raw_c_string(error_json("invalid_command", &err.to_string())),
    };

    let result = match parsed {
        CAbiCommand::Play {
            track_id,
            file_path,
            start_position_ms,
            preferred_sample_rate_hz,
            request_exclusive,
            is_bit_perfect_usb,
        } => engine_play_file(
            track_id,
            file_path,
            start_position_ms,
            preferred_sample_rate_hz,
            request_exclusive,
            is_bit_perfect_usb,
        ),
        CAbiCommand::QueueNext {
            track_id,
            file_path,
        } => match engine_queue_next_file(track_id, file_path) {
            Ok(()) => Ok(engine_status()),
            Err(err) => Err(err),
        },
        CAbiCommand::Pause => engine_pause(),
        CAbiCommand::Resume => engine_resume(),
        CAbiCommand::Seek { position_ms } => engine_seek(position_ms),
        CAbiCommand::Stop => engine_stop(),
        CAbiCommand::UpdateDsp { config } => match engine_update_dsp(config) {
            Ok(()) => Ok(engine_status()),
            Err(err) => Err(err),
        },
        CAbiCommand::Status => Ok(engine_status()),
    };

    let json = match result {
        Ok(snap) => serialize_or_error(&snap),
        Err(err) => error_json("engine_error", &err.to_string()),
    };
    to_raw_c_string(json)
}

#[derive(Debug, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
enum CrossfadeCAbiCommand {
    UpdateSettings { settings: FfiCrossfadeSettings },
    ConfigureSpatialBus { config: FfiSpatialBusConfig },
    SubmitHints { hints_json: String },
    PlanAndArm { request: FfiTransitionPlanRequest },
    Control { command: FfiCrossfadeControl },
    Telemetry,
}

/// C-ABI JSON fallback entrypoint for Studio Crossfade control-plane operations.
/// Caller must release non-null pointers via `cadence_free_c_string`.
#[no_mangle]
pub unsafe extern "C" fn cadence_crossfade_command_json(
    cmd_json_ptr: *const c_char,
) -> *mut c_char {
    let raw_cmd = match cstr_to_string(cmd_json_ptr) {
        Ok(s) => s,
        Err(err_json) => return to_raw_c_string(err_json),
    };
    let parsed: CrossfadeCAbiCommand = match serde_json::from_str(&raw_cmd) {
        Ok(c) => c,
        Err(err) => {
            return to_raw_c_string(error_json("invalid_crossfade_command", &err.to_string()));
        }
    };

    let json = match parsed {
        CrossfadeCAbiCommand::UpdateSettings { settings } => {
            match crossfade_update_settings(settings).and_then(|_| crossfade_telemetry()) {
                Ok(t) => serialize_or_error(&t),
                Err(err) => error_json("crossfade_error", &err.to_string()),
            }
        }
        CrossfadeCAbiCommand::ConfigureSpatialBus { config } => {
            match crossfade_configure_spatial_bus(config).and_then(|_| crossfade_telemetry()) {
                Ok(t) => serialize_or_error(&t),
                Err(err) => error_json("crossfade_error", &err.to_string()),
            }
        }
        CrossfadeCAbiCommand::SubmitHints { hints_json } => {
            match crossfade_submit_transition_hints_json(hints_json) {
                Ok(content_id) => serde_json::json!({ "content_id": content_id }).to_string(),
                Err(err) => error_json("invalid_hints", &err.to_string()),
            }
        }
        CrossfadeCAbiCommand::PlanAndArm { request } => {
            match crossfade_plan_and_arm_transition(request) {
                Ok(summary) => serialize_or_error(&summary),
                Err(err) => error_json("plan_error", &err.to_string()),
            }
        }
        CrossfadeCAbiCommand::Control { command } => match crossfade_send_control(command) {
            Ok(t) => serialize_or_error(&t),
            Err(err) => error_json("control_error", &err.to_string()),
        },
        CrossfadeCAbiCommand::Telemetry => match crossfade_telemetry() {
            Ok(t) => serialize_or_error(&t),
            Err(err) => error_json("telemetry_error", &err.to_string()),
        },
    };
    to_raw_c_string(json)
}

#[no_mangle]
pub unsafe extern "C" fn cadence_free_c_string(ptr: *mut c_char) {
    if !ptr.is_null() {
        drop(CString::from_raw(ptr));
    }
}

unsafe fn cstr_to_string(ptr: *const c_char) -> Result<String, String> {
    if ptr.is_null() {
        return Ok(String::new());
    }
    CStr::from_ptr(ptr)
        .to_str()
        .map(|s| s.to_string())
        .map_err(|err| error_json("invalid_utf8", &err.to_string()))
}

fn serialize_or_error<T: Serialize>(value: &T) -> String {
    serde_json::to_string(value).unwrap_or_else(|err| error_json("serialization", &err.to_string()))
}

fn error_json(code: &str, detail: &str) -> String {
    format!(
        r#"{{"error":"{}","detail":"{}"}}"#,
        code.replace('"', "'"),
        detail.replace('"', "'")
    )
}

fn to_raw_c_string(payload: String) -> *mut c_char {
    CString::new(payload)
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handshake_succeeds_for_valid_caller() {
        let res = hello_rust_core("Cadence Android".to_string()).expect("valid handshake");
        assert_eq!(res.engine_name, "cadence-core");
        assert_eq!(res.page_alignment_bytes, 16_384);
        assert!(res.greeting.contains("Cadence Android"));
    }

    #[test]
    fn handshake_rejects_blank_caller() {
        let err = hello_rust_core("   ".to_string()).expect_err("blank caller must fail");
        assert!(matches!(err, CoreError::EmptyCaller));
    }

    #[test]
    fn c_abi_roundtrip_returns_valid_json_and_frees() {
        let input = CString::new("TestClient").expect("cstring");
        let out_ptr = unsafe { cadence_hello_json(input.as_ptr()) };
        assert!(!out_ptr.is_null());
        let out_str = unsafe { CStr::from_ptr(out_ptr) }
            .to_str()
            .expect("utf8")
            .to_owned();
        unsafe { cadence_free_c_string(out_ptr) };
        assert!(out_str.contains("cadence-core"));
        assert!(out_str.contains("TestClient"));
    }
}
