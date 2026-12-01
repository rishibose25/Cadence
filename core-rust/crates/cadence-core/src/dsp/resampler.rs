use rubato::{FftFixedInOut, Resampler};

use crate::error::CoreError;

/// Wraps `rubato::FftFixedInOut` for clean stereo resampling when source sample rate
/// differs from the Android HAL / Oboe stream sample rate.
pub struct CadenceResampler {
    source_rate_hz: u32,
    output_rate_hz: u32,
    resampler: Option<FftFixedInOut<f32>>,
    pending_left: Vec<f32>,
    pending_right: Vec<f32>,
    chunk_frames: usize,
}

impl CadenceResampler {
    pub fn new(source_rate_hz: u32, output_rate_hz: u32) -> Result<Self, CoreError> {
        let chunk_frames = 1024;
        let resampler = if source_rate_hz != output_rate_hz {
            Some(
                FftFixedInOut::<f32>::new(
                    source_rate_hz as usize,
                    output_rate_hz as usize,
                    chunk_frames,
                    2,
                )
                .map_err(|err| CoreError::ResampleError {
                    detail: format!("Failed to initialize Rubato resampler: {err}"),
                })?,
            )
        } else {
            None
        };

        Ok(Self {
            source_rate_hz,
            output_rate_hz,
            resampler,
            pending_left: Vec::with_capacity(chunk_frames * 2),
            pending_right: Vec::with_capacity(chunk_frames * 2),
            chunk_frames,
        })
    }

    pub fn is_active(&self) -> bool {
        self.resampler.is_some()
    }

    pub fn source_rate_hz(&self) -> u32 {
        self.source_rate_hz
    }

    pub fn output_rate_hz(&self) -> u32 {
        self.output_rate_hz
    }

    pub fn clear_pending(&mut self) {
        self.pending_left.clear();
        self.pending_right.clear();
    }

    /// Consumes interleaved stereo f32 input and produces resampled interleaved stereo f32 output.
    pub fn process_interleaved(
        &mut self,
        input_interleaved: &[f32],
        output_interleaved: &mut Vec<f32>,
    ) -> Result<(), CoreError> {
        output_interleaved.clear();

        let Some(resampler) = &mut self.resampler else {
            output_interleaved.extend_from_slice(input_interleaved);
            return Ok(());
        };

        for pair in input_interleaved.chunks_exact(2) {
            self.pending_left.push(pair[0]);
            self.pending_right.push(pair[1]);
        }

        let needed = resampler.input_frames_next();
        while self.pending_left.len() >= needed {
            let left_slice = &self.pending_left[..needed];
            let right_slice = &self.pending_right[..needed];
            let in_waves = [left_slice, right_slice];
            let out_waves = resampler
                .process(&in_waves, None)
                .map_err(|err| CoreError::ResampleError {
                    detail: format!("Rubato process failed: {err}"),
                })?;

            self.pending_left.drain(..needed);
            self.pending_right.drain(..needed);

            let out_frames = out_waves[0].len();
            output_interleaved.reserve(out_frames * 2);
            for i in 0..out_frames {
                output_interleaved.push(out_waves[0][i]);
                output_interleaved.push(out_waves[1][i]);
            }
        }
        let _ = self.chunk_frames;
        Ok(())
    }

    /// Flushes remaining buffered frames at end-of-track by zero-padding the final block.
    pub fn flush_interleaved(
        &mut self,
        output_interleaved: &mut Vec<f32>,
    ) -> Result<(), CoreError> {
        output_interleaved.clear();
        let Some(resampler) = &mut self.resampler else {
            return Ok(());
        };
        if self.pending_left.is_empty() {
            return Ok(());
        }
        let needed = resampler.input_frames_next();
        let valid_in = self.pending_left.len();
        self.pending_left.resize(needed, 0.0);
        self.pending_right.resize(needed, 0.0);

        let in_waves = [&self.pending_left[..needed], &self.pending_right[..needed]];
        let out_waves = resampler
            .process(&in_waves, None)
            .map_err(|err| CoreError::ResampleError {
                detail: format!("Rubato flush failed: {err}"),
            })?;

        let expected_out = ((valid_in as f64 * self.output_rate_hz as f64)
            / self.source_rate_hz as f64)
            .ceil() as usize;
        let out_frames = out_waves[0].len().min(expected_out);
        for i in 0..out_frames {
            output_interleaved.push(out_waves[0][i]);
            output_interleaved.push(out_waves[1][i]);
        }
        self.pending_left.clear();
        self.pending_right.clear();
        Ok(())
    }
}
