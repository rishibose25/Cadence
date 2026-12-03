#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SpecStatus {
    Verified,
    Unverified,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PipelineSpecEntry {
    pub item: &'static str,
    pub what_i_believe: &'static str,
    pub source_checked: &'static str,
    pub status: SpecStatus,
}

/// Phase 11a grounded PIPELINE SPEC table: separates verified open-source license/architecture facts
/// from unverified runtime protocol details that belong strictly in signed ProfilePack data.
pub const PIPELINE_SPEC_TABLE: &[PipelineSpecEntry] = &[
    PipelineSpecEntry {
        item: "Open-source extractor licenses",
        what_i_believe: "yt-dlp is The Unlicense (binaries GPL-3+); NewPipeExtractor is GPL-3.0-or-later; SimpMusic is GPL-3.0; ViMusic (archived Oct 2024) is GPL-3.0; rusty_ytdl is MIT OR Apache-2.0. Joytify is closed-source and excluded.",
        source_checked: "GitHub / crates.io license metadata checked during 11a",
        status: SpecStatus::Verified,
    },
    PipelineSpecEntry {
        item: "Sandboxed JS engine candidates",
        what_i_believe: "boa_engine (Unlicense/MIT, pure Rust) needs manual timeout/memory guards; rquickjs (MIT, QuickJS-NG bindings) provides built-in interrupt handlers and memory limits with no network/fs capabilities exposed.",
        source_checked: "docs.rs/boa_engine and docs.rs/rquickjs crate docs checked during 11a",
        status: SpecStatus::Verified,
    },
    PipelineSpecEntry {
        item: "InnerTube player endpoint & client profile values",
        what_i_believe: "Player JSON requests POST context + videoId (+ signatureTimestamp/PO token) and return playabilityStatus + streamingData.adaptiveFormats. Exact client names, versions, keys, and header fields rotate and must live in signed ProfilePack data, never hardcoded.",
        source_checked: "NewPipeExtractor PoTokenProvider / YoutubeStreamExtractor architecture notes (runtime values unverified until live/fixture pack check)",
        status: SpecStatus::Unverified,
    },
    PipelineSpecEntry {
        item: "Player script signatureCipher & throttle (n) transforms",
        what_i_believe: "Adaptive audio entries either provide direct url or signatureCipher requiring player script function evaluation plus n-param transform in an isolated no-IO JS sandbox cached by player script version.",
        source_checked: "yt-dlp / NewPipeExtractor JavaScriptExtractor design notes (current script AST patterns unverified)",
        status: SpecStatus::Unverified,
    },
    PipelineSpecEntry {
        item: "Proof-of-origin (PO) token attestation",
        what_i_believe: "Certain clients require PoToken behind PoTokenProvider::token(video_id, profile). Default NoopPoTokenProvider returns None -> PoTokenRequired fallback; custom BotGuard emulation is prohibited.",
        source_checked: "NewPipeExtractor PoTokenProvider interface + Phase 11 rules",
        status: SpecStatus::Verified,
    },
    PipelineSpecEntry {
        item: "Output contract & music-only / redaction rules",
        what_i_believe: "ResolvedStream matches server resolution fields; non-music results are rejected at S0 Gate; signed stream URLs and cookies are redacted in logs and diagnostics exports.",
        source_checked: "Cadence Phase 11a specification + crate contract",
        status: SpecStatus::Verified,
    },
];
