package com.example.ui.licenses

enum class LicenseEcosystem {
    PROJECT,
    ANDROID,
    PYTHON,
    RUST,
}

data class OpenSourceLicenseEntry(
    val name: String,
    val version: String,
    val licenseName: String,
    val ecosystem: LicenseEcosystem,
    val summary: String,
)

/**
 * Curated attribution & license inventory covering Cadence's GPL-3.0-or-later posture
 * (including ViMusic architectural disclosure) plus Android/Kotlin, Python, and Rust dependencies.
 */
object LicensesCatalog {
    val entries: List<OpenSourceLicenseEntry> = listOf(
        // Project & GPL Compatibility
        OpenSourceLicenseEntry(
            name = "Cadence Monorepo",
            version = "0.1.0",
            licenseName = "GPL-3.0-or-later",
            ecosystem = LicenseEcosystem.PROJECT,
            summary = "Audio-only Android client, FastAPI catalog backend, and Rust Symphonia/Oboe engine.",
        ),
        OpenSourceLicenseEntry(
            name = "ViMusic Architectural Reference",
            version = "Upstream concept reference",
            licenseName = "GPL-3.0-or-later",
            ecosystem = LicenseEcosystem.PROJECT,
            summary = "Queue-first playback and tabbed library/settings patterns adapted independently in clean GPL-3.0-compatible Kotlin.",
        ),
        // Android / Kotlin
        OpenSourceLicenseEntry(
            name = "Jetpack Compose & Material 3",
            version = "BOM 2024.09.00",
            licenseName = "Apache-2.0",
            ecosystem = LicenseEcosystem.ANDROID,
            summary = "Declarative UI toolkit, Material Design 3 theming, and Navigation Compose.",
        ),
        OpenSourceLicenseEntry(
            name = "AndroidX Media3 (ExoPlayer & Session)",
            version = "1.5.1",
            licenseName = "Apache-2.0",
            ecosystem = LicenseEcosystem.ANDROID,
            summary = "Audio-only streaming pipeline, SimpleCache LRU, MediaLibraryService, and Android Auto.",
        ),
        OpenSourceLicenseEntry(
            name = "AndroidX Room & DataStore",
            version = "Room 2.7.0 / DataStore 1.1.7",
            licenseName = "Apache-2.0",
            ecosystem = LicenseEcosystem.ANDROID,
            summary = "Persistent local SQLite storage, migrations, and reactive preferences.",
        ),
        OpenSourceLicenseEntry(
            name = "OkHttp, Retrofit & Coil",
            version = "OkHttp 4.10.0 / Retrofit 2.12.0 / Coil 2.7.0",
            licenseName = "Apache-2.0",
            ecosystem = LicenseEcosystem.ANDROID,
            summary = "TLS-only networking, typed API contracts, and LRU artwork caching.",
        ),
        OpenSourceLicenseEntry(
            name = "Kotlinx Serialization & Coroutines",
            version = "1.8.0 / 1.10.2",
            licenseName = "Apache-2.0",
            ecosystem = LicenseEcosystem.ANDROID,
            summary = "Structured concurrency and JSON schema serialization.",
        ),
        OpenSourceLicenseEntry(
            name = "Java Native Access (JNA)",
            version = "5.16.0",
            licenseName = "Apache-2.0 / LGPL-2.1-or-later",
            ecosystem = LicenseEcosystem.ANDROID,
            summary = "UniFFI native FFI marshaling between Kotlin and libcadence_core.so.",
        ),
        // Python Backend
        OpenSourceLicenseEntry(
            name = "FastAPI & Uvicorn",
            version = "0.115.8 / 0.34.0",
            licenseName = "MIT / BSD-3-Clause",
            ecosystem = LicenseEcosystem.PYTHON,
            summary = "Async HTTP catalog API, MusicFilter enforcement, and ASGI server.",
        ),
        OpenSourceLicenseEntry(
            name = "ytmusicapi & httpx",
            version = "1.10.2 / 0.28.1",
            licenseName = "MIT / BSD-3-Clause",
            ecosystem = LicenseEcosystem.PYTHON,
            summary = "YouTube Music metadata client and async HTTP transport.",
        ),
        OpenSourceLicenseEntry(
            name = "Pydantic, SQLAlchemy & Redis",
            version = "2.10.6 / 2.0.38 / 5.2.1",
            licenseName = "MIT",
            ecosystem = LicenseEcosystem.PYTHON,
            summary = "Typed DTO validation and optional caching/persistence layers.",
        ),
        // Rust Audio Core
        OpenSourceLicenseEntry(
            name = "Symphonia",
            version = "0.5.4",
            licenseName = "MPL-2.0",
            ecosystem = LicenseEcosystem.RUST,
            summary = "Pure-Rust demuxer and decoder for FLAC, MP3, AAC, Vorbis, Opus, ALAC, and WAV.",
        ),
        OpenSourceLicenseEntry(
            name = "Rubato",
            version = "0.16.1",
            licenseName = "MIT",
            ecosystem = LicenseEcosystem.RUST,
            summary = "Sinc sample-rate converter for hardware/USB DAC rate matching.",
        ),
        OpenSourceLicenseEntry(
            name = "oboe-rs & Google Oboe",
            version = "0.6.1",
            licenseName = "Apache-2.0",
            ecosystem = LicenseEcosystem.RUST,
            summary = "Low-latency AAudio / OpenSL ES audio stream output on Android.",
        ),
        OpenSourceLicenseEntry(
            name = "UniFFI, Serde & Tracing",
            version = "0.28.3 / 1.0.217 / 0.1.41",
            licenseName = "MPL-2.0 / MIT / Apache-2.0",
            ecosystem = LicenseEcosystem.RUST,
            summary = "FFI bindings, structured JSON envelopes, and diagnostics tracing.",
        ),
        OpenSourceLicenseEntry(
            name = "symphonia-adapter-libopus & libopus",
            version = "0.1 / 1.5",
            licenseName = "MIT / Apache-2.0 / BSD-3-Clause",
            ecosystem = LicenseEcosystem.RUST,
            summary = "GPL-3 compatible Opus decoding adapter candidate for experimental Rust engine mode (symphonia-adapter-fdk-aac excluded due to non-free license).",
        ),
        OpenSourceLicenseEntry(
            name = "rquickjs & boa_engine (Extractor Sandbox)",
            version = "Phase 11a verified candidates",
            licenseName = "MIT / Unlicense",
            ecosystem = LicenseEcosystem.RUST,
            summary = "Sandboxed JavaScript runtime candidates evaluated for isolated transform execution in Phase 11.",
        ),
        OpenSourceLicenseEntry(
            name = "Media3 FFmpeg Decoder (Optional Tier 2)",
            version = "LGPL-2.1+ profile",
            licenseName = "LGPL-2.1-or-later",
            ecosystem = LicenseEcosystem.ANDROID,
            summary = "Optional LGPL-only Media3 FFmpeg module profile (no GPL components) or server ffmpeg transcoding for Tier 2 formats.",
        ),
        OpenSourceLicenseEntry(
            name = "AutoEq Preset Format (Jaakko Pasanen)",
            version = "GraphicEQ & JSON format",
            licenseName = "MIT",
            ecosystem = LicenseEcosystem.PROJECT,
            summary = "Compatibility support for importing headphone equalization curves exported in AutoEq JSON and GraphicEQ text formats.",
        ),
    )
}
