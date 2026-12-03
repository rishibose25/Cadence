use std::path::Path;

use serde::{Deserialize, Serialize};

use crate::error::CoreError;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AudioFormatMetadata {
    pub codec: String,
    pub sample_rate_hz: u32,
    pub channels: u16,
    pub bits_per_sample: u16,
    pub duration_ms: u64,
    pub is_lossless: bool,
    pub replay_gain_db: Option<f32>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LocalStreamDescriptor {
    pub track_id: String,
    pub file_path: String,
    pub extension: String,
    pub is_lossless_container: bool,
}

pub trait MusicSource: Send + Sync {
    fn resolve_stream(&self, track_id: &str) -> Result<LocalStreamDescriptor, CoreError>;
    fn library(&self) -> Vec<LocalStreamDescriptor>;
    fn radio(&self, seed_track_id: &str, limit: usize) -> Vec<LocalStreamDescriptor>;
}

pub trait Decoder: Send {
    fn metadata(&self) -> &AudioFormatMetadata;
    fn seek(&mut self, position_ms: u64) -> Result<(), CoreError>;
    /// Decodes the next chunk into interleaved stereo f32 samples.
    /// Returns `Ok(true)` when frames were decoded, `Ok(false)` on EOF.
    fn decode_next_stereo(&mut self, out_interleaved: &mut Vec<f32>) -> Result<bool, CoreError>;
}

pub trait Sink: Send {
    fn output_sample_rate_hz(&self) -> u32;
    fn is_exclusive_mode(&self) -> bool;
    fn start(&mut self) -> Result<(), CoreError>;
    fn stop(&mut self) -> Result<(), CoreError>;
}

#[derive(Debug, Default)]
pub struct LocalSource {
    indexed: Vec<LocalStreamDescriptor>,
}

impl LocalSource {
    pub fn new(indexed: Vec<LocalStreamDescriptor>) -> Self {
        Self { indexed }
    }

    pub fn validate_path(file_path: &str, track_id: &str) -> Result<LocalStreamDescriptor, CoreError> {
        let clean = file_path.trim();
        if clean.is_empty() {
            return Err(CoreError::IoError {
                detail: "Local audio path is empty".to_string(),
            });
        }
        let path = Path::new(clean);
        if !path.exists() {
            return Err(CoreError::IoError {
                detail: format!("Audio file not found: {clean}"),
            });
        }
        let ext = path
            .extension()
            .and_then(|s| s.to_str())
            .map(|s| s.to_ascii_lowercase())
            .unwrap_or_default();

        let supported = matches!(
            ext.as_str(),
            "flac" | "alac" | "m4a" | "wav" | "aif" | "aiff" | "mp3" | "ogg" | "oga" | "aac"
                | "opus" | "webm" | "mka"
        );
        if !supported {
            return Err(CoreError::UnsupportedCodec {
                detail: format!("Unsupported local extension '.{ext}'"),
            });
        }

        let is_lossless = matches!(ext.as_str(), "flac" | "alac" | "wav" | "aif" | "aiff");
        Ok(LocalStreamDescriptor {
            track_id: track_id.to_string(),
            file_path: clean.to_string(),
            extension: ext,
            is_lossless_container: is_lossless,
        })
    }
}

impl MusicSource for LocalSource {
    fn resolve_stream(&self, track_id: &str) -> Result<LocalStreamDescriptor, CoreError> {
        self.indexed
            .iter()
            .find(|item| item.track_id == track_id)
            .cloned()
            .ok_or_else(|| CoreError::IoError {
                detail: format!("Track '{track_id}' not indexed in LocalSource"),
            })
    }

    fn library(&self) -> Vec<LocalStreamDescriptor> {
        self.indexed.clone()
    }

    fn radio(&self, seed_track_id: &str, limit: usize) -> Vec<LocalStreamDescriptor> {
        self.indexed
            .iter()
            .filter(|item| item.track_id != seed_track_id)
            .take(limit)
            .cloned()
            .collect()
    }
}
