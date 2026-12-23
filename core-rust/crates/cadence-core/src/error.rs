use thiserror::Error;

#[derive(Debug, Error, uniffi::Error)]
pub enum CoreError {
    #[error("caller identifier must not be empty")]
    EmptyCaller,
    #[error("invalid UTF-8 input from FFI caller: {detail}")]
    InvalidUtf8 { detail: String },
    #[error("I/O failure: {detail}")]
    IoError { detail: String },
    #[error("audio decode failure: {detail}")]
    DecodeError { detail: String },
    #[error("unsupported audio codec or container: {detail}")]
    UnsupportedCodec { detail: String },
    #[error("resampler failure: {detail}")]
    ResampleError { detail: String },
    #[error("audio output sink failure: {detail}")]
    AudioOutputError { detail: String },
    #[error("invalid DSP configuration: {detail}")]
    InvalidDspConfig { detail: String },
    #[error("serialization failure: {detail}")]
    Serialization { detail: String },
    #[error("engine state error: {0}")]
    EngineState(String),
}
