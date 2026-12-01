use std::fs::File;
use std::path::Path;

use symphonia::core::audio::{AudioBufferRef, Signal};
use symphonia::core::codecs::{
    CodecType, Decoder as SymphoniaCodecDecoder, DecoderOptions, CODEC_TYPE_AAC, CODEC_TYPE_ALAC,
    CODEC_TYPE_FLAC, CODEC_TYPE_MP3, CODEC_TYPE_NULL, CODEC_TYPE_OPUS, CODEC_TYPE_PCM_F32LE,
    CODEC_TYPE_PCM_S16LE, CODEC_TYPE_PCM_S24LE, CODEC_TYPE_PCM_S32LE, CODEC_TYPE_VORBIS,
};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::{FormatOptions, FormatReader, SeekMode, SeekTo};
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;
use symphonia::core::units::Time;

use crate::error::CoreError;
use crate::source::{AudioFormatMetadata, Decoder};

pub struct SymphoniaDecoder {
    format: Box<dyn FormatReader>,
    decoder: Box<dyn SymphoniaCodecDecoder>,
    track_id: u32,
    metadata: AudioFormatMetadata,
}

impl SymphoniaDecoder {
    pub fn open<P: AsRef<Path>>(path: P) -> Result<Self, CoreError> {
        let path_ref = path.as_ref();
        let file = File::open(path_ref).map_err(|err| CoreError::IoError {
            detail: format!("Failed to open '{}': {err}", path_ref.display()),
        })?;
        let mss = MediaSourceStream::new(Box::new(file), Default::default());

        let mut hint = Hint::new();
        if let Some(ext) = path_ref.extension().and_then(|s| s.to_str()) {
            hint.with_extension(ext);
        }

        let mut probed = symphonia::default::get_probe()
            .format(
                &hint,
                mss,
                &FormatOptions {
                    enable_gapless: true,
                    ..Default::default()
                },
                &MetadataOptions::default(),
            )
            .map_err(|err| CoreError::DecodeError {
                detail: format!("Failed to probe '{}': {err}", path_ref.display()),
            })?;

        let replay_gain_db = extract_replay_gain_db(probed.format.metadata().current())
            .or_else(|| {
                probed
                    .metadata
                    .get()
                    .as_mut()
                    .and_then(|m| extract_replay_gain_db(m.current()))
            });

        let track = probed
            .format
            .tracks()
            .iter()
            .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
            .ok_or_else(|| CoreError::UnsupportedCodec {
                detail: "No supported audio track found in file".to_string(),
            })?;

        let track_id = track.id;
        let params = track.codec_params.clone();
        let sample_rate_hz = params.sample_rate.unwrap_or(44_100);
        let channels = params
            .channels
            .map(|c| c.count() as u16)
            .unwrap_or(2)
            .max(1);
        let bits_per_sample = params
            .bits_per_sample
            .or(params.bits_per_coded_sample)
            .unwrap_or(16) as u16;
        let duration_ms = match (params.n_frames, params.time_base) {
            (Some(frames), Some(tb)) => {
                let t = tb.calc_time(frames);
                (t.seconds * 1000) + ((t.frac * 1000.0).round() as u64)
            }
            (Some(frames), None) if sample_rate_hz > 0 => {
                (frames * 1000) / u64::from(sample_rate_hz)
            }
            _ => 0,
        };

        let (codec_label, is_lossless) = classify_codec(params.codec);

        let decoder = symphonia::default::get_codecs()
            .make(&params, &DecoderOptions::default())
            .map_err(|err| CoreError::UnsupportedCodec {
                detail: format!("Failed to initialize Symphonia decoder ({codec_label}): {err}"),
            })?;

        let metadata = AudioFormatMetadata {
            codec: codec_label,
            sample_rate_hz,
            channels,
            bits_per_sample,
            duration_ms,
            is_lossless,
            replay_gain_db,
        };

        Ok(Self {
            format: probed.format,
            decoder,
            track_id,
            metadata,
        })
    }

    pub fn probe_metadata<P: AsRef<Path>>(path: P) -> Result<AudioFormatMetadata, CoreError> {
        let dec = Self::open(path)?;
        Ok(dec.metadata)
    }
}

impl Decoder for SymphoniaDecoder {
    fn metadata(&self) -> &AudioFormatMetadata {
        &self.metadata
    }

    fn seek(&mut self, position_ms: u64) -> Result<(), CoreError> {
        let secs = position_ms / 1000;
        let frac = (position_ms % 1000) as f64 / 1000.0;
        self.format
            .seek(
                SeekMode::Accurate,
                SeekTo::Time {
                    time: Time::new(secs, frac),
                    track_id: Some(self.track_id),
                },
            )
            .map_err(|err| CoreError::DecodeError {
                detail: format!("Seek to {position_ms}ms failed: {err}"),
            })?;
        self.decoder.reset();
        Ok(())
    }

    fn decode_next_stereo(&mut self, out_interleaved: &mut Vec<f32>) -> Result<bool, CoreError> {
        out_interleaved.clear();

        loop {
            let packet = match self.format.next_packet() {
                Ok(pkt) => pkt,
                Err(SymphoniaError::IoError(err))
                    if err.kind() == std::io::ErrorKind::UnexpectedEof =>
                {
                    return Ok(false);
                }
                Err(SymphoniaError::ResetRequired) => {
                    self.decoder.reset();
                    continue;
                }
                Err(err) => {
                    return Err(CoreError::DecodeError {
                        detail: format!("Packet read error: {err}"),
                    });
                }
            };

            if packet.track_id() != self.track_id {
                continue;
            }

            match self.decoder.decode(&packet) {
                Ok(decoded) => {
                    audio_buffer_to_stereo_f32(&decoded, out_interleaved);
                    if out_interleaved.is_empty() {
                        continue;
                    }
                    return Ok(true);
                }
                Err(SymphoniaError::IoError(err))
                    if err.kind() == std::io::ErrorKind::UnexpectedEof =>
                {
                    return Ok(false);
                }
                Err(SymphoniaError::DecodeError(msg)) => {
                    tracing::warn!(detail = msg, "Skipping corrupt audio frame");
                    continue;
                }
                Err(SymphoniaError::ResetRequired) => {
                    self.decoder.reset();
                    continue;
                }
                Err(err) => {
                    return Err(CoreError::DecodeError {
                        detail: format!("Frame decode error: {err}"),
                    });
                }
            }
        }
    }
}

fn classify_codec(codec: CodecType) -> (String, bool) {
    match codec {
        CODEC_TYPE_FLAC => ("FLAC".to_string(), true),
        CODEC_TYPE_ALAC => ("ALAC".to_string(), true),
        CODEC_TYPE_PCM_S16LE | CODEC_TYPE_PCM_S24LE | CODEC_TYPE_PCM_S32LE
        | CODEC_TYPE_PCM_F32LE => ("WAV".to_string(), true),
        CODEC_TYPE_MP3 => ("MP3".to_string(), false),
        CODEC_TYPE_VORBIS => ("VORBIS".to_string(), false),
        CODEC_TYPE_AAC => ("AAC".to_string(), false),
        CODEC_TYPE_OPUS => ("OPUS".to_string(), false),
        _ => ("AUDIO".to_string(), false),
    }
}

fn extract_replay_gain_db(revision: Option<&symphonia::core::meta::MetadataRevision>) -> Option<f32> {
    let rev = revision?;
    for tag in rev.tags() {
        let key = tag.key.to_ascii_uppercase();
        if key == "REPLAYGAIN_TRACK_GAIN" || key == "REPLAYGAIN_ALBUM_GAIN" {
            let raw = tag.value.to_string();
            let numeric = raw
                .trim()
                .trim_end_matches("dB")
                .trim_end_matches("db")
                .trim();
            if let Ok(parsed) = numeric.parse::<f32>() {
                return Some(parsed);
            }
        }
    }
    None
}

fn audio_buffer_to_stereo_f32(buffer: &AudioBufferRef<'_>, out: &mut Vec<f32>) {
    let frames = buffer.frames();
    if frames == 0 {
        return;
    }
    out.reserve(frames * 2);

    match buffer {
        AudioBufferRef::F32(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            for i in 0..frames {
                out.push(left[i]);
                out.push(right[i]);
            }
        }
        AudioBufferRef::S16(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            let scale = 1.0f32 / 32768.0;
            for i in 0..frames {
                out.push(left[i] as f32 * scale);
                out.push(right[i] as f32 * scale);
            }
        }
        AudioBufferRef::S24(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            let scale = 1.0f32 / 8_388_608.0;
            for i in 0..frames {
                out.push(left[i].inner() as f32 * scale);
                out.push(right[i].inner() as f32 * scale);
            }
        }
        AudioBufferRef::S32(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            let scale = 1.0f32 / 2_147_483_648.0;
            for i in 0..frames {
                out.push(left[i] as f32 * scale);
                out.push(right[i] as f32 * scale);
            }
        }
        AudioBufferRef::U8(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            for i in 0..frames {
                out.push((left[i] as f32 - 128.0) / 128.0);
                out.push((right[i] as f32 - 128.0) / 128.0);
            }
        }
        AudioBufferRef::F64(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            for i in 0..frames {
                out.push(left[i] as f32);
                out.push(right[i] as f32);
            }
        }
        AudioBufferRef::U16(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            for i in 0..frames {
                out.push((left[i] as f32 - 32768.0) / 32768.0);
                out.push((right[i] as f32 - 32768.0) / 32768.0);
            }
        }
        AudioBufferRef::U24(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            for i in 0..frames {
                out.push((left[i].inner() as f32 - 8_388_608.0) / 8_388_608.0);
                out.push((right[i].inner() as f32 - 8_388_608.0) / 8_388_608.0);
            }
        }
        AudioBufferRef::U32(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            for i in 0..frames {
                out.push(((left[i] as f64 - 2_147_483_648.0) / 2_147_483_648.0) as f32);
                out.push(((right[i] as f64 - 2_147_483_648.0) / 2_147_483_648.0) as f32);
            }
        }
        AudioBufferRef::S8(buf) => {
            let channels = buf.spec().channels.count();
            let left = buf.chan(0);
            let right = if channels > 1 { buf.chan(1) } else { left };
            for i in 0..frames {
                out.push(left[i] as f32 / 128.0);
                out.push(right[i] as f32 / 128.0);
            }
        }
    }
}

#[cfg(test)]
pub(crate) mod test_helpers {
    use std::io::Write;
    use std::path::Path;

    pub fn write_test_wav(path: &Path, sample_rate: u32, duration_ms: u64, freq_hz: f32) {
        let total_frames = ((u64::from(sample_rate) * duration_ms) / 1000) as usize;
        let data_bytes = (total_frames * 4) as u32;
        let mut f = std::fs::File::create(path).expect("create test wav");
        f.write_all(b"RIFF").unwrap();
        f.write_all(&(36 + data_bytes).to_le_bytes()).unwrap();
        f.write_all(b"WAVEfmt ").unwrap();
        f.write_all(&16u32.to_le_bytes()).unwrap();
        f.write_all(&1u16.to_le_bytes()).unwrap(); // PCM
        f.write_all(&2u16.to_le_bytes()).unwrap(); // stereo
        f.write_all(&sample_rate.to_le_bytes()).unwrap();
        f.write_all(&(sample_rate * 4).to_le_bytes()).unwrap();
        f.write_all(&4u16.to_le_bytes()).unwrap();
        f.write_all(&16u16.to_le_bytes()).unwrap();
        f.write_all(b"data").unwrap();
        f.write_all(&data_bytes.to_le_bytes()).unwrap();

        for i in 0..total_frames {
            let s = (2.0 * std::f32::consts::PI * freq_hz * i as f32 / sample_rate as f32).sin();
            let q = (s * 16_000.0) as i16;
            f.write_all(&q.to_le_bytes()).unwrap();
            f.write_all(&q.to_le_bytes()).unwrap();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::dsp::CadenceResampler;

    #[test]
    fn symphonia_decodes_wav_and_resamples_via_rubato() {
        let dir = std::env::temp_dir();
        let wav_path = dir.join("cadence_phase4_decode_test.wav");
        test_helpers::write_test_wav(&wav_path, 44_100, 300, 440.0);

        let mut dec = SymphoniaDecoder::open(&wav_path).expect("open wav");
        assert_eq!(dec.metadata().sample_rate_hz, 44_100);
        assert_eq!(dec.metadata().codec, "WAV");
        assert!(dec.metadata().is_lossless);

        let mut resampler = CadenceResampler::new(44_100, 48_000).expect("resampler");
        let mut raw = Vec::new();
        let mut resampled = Vec::new();
        let mut total_resampled = 0usize;

        while dec.decode_next_stereo(&mut raw).expect("decode") {
            resampler
                .process_interleaved(&raw, &mut resampled)
                .expect("resample");
            total_resampled += resampled.len();
        }
        resampler
            .flush_interleaved(&mut resampled)
            .expect("flush");
        total_resampled += resampled.len();

        let _ = std::fs::remove_file(&wav_path);
        assert!(total_resampled > 20_000, "should produce resampled 48kHz stereo samples");
    }
}
