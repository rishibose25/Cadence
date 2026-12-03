package com.example.playback

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import com.example.core.ffi.RustCoreBridge
import com.example.data.contract.SourceType

enum class CodecTier(val label: String) {
    TIER_1("Tier 1"),
    TIER_2("Tier 2"),
    PROTECTED("Protected / DRM"),
}

data class CodecDecoderEntry(
    val canonicalCodec: String,
    val mimeType: String,
    val decoderName: String,
    val isHardwareAccelerated: Boolean,
    val isInProcessSoftware: Boolean,
    val maxChannelCount: Int,
    val sampleRatesHz: List<Int>,
    val aacProfiles: List<String>,
    val tier: CodecTier,
)

data class CodecCapabilityMatrixSnapshot(
    val decoders: List<CodecDecoderEntry>,
    val symphoniaCodecs: List<String>,
    val drmSecureDecodersDetected: Boolean,
    val experimentalRustLicenseNotes: String,
    val media3FfmpegModuleNote: String,
) {
    fun acceptCodecsList(): List<String> {
        val supported = linkedSetOf<String>()
        decoders.forEach { entry ->
            if (entry.tier != CodecTier.PROTECTED) {
                supported.add(entry.canonicalCodec)
            }
        }
        // Baseline Media3 software fallbacks + Symphonia lossless codecs always available on Android 9+
        if (RustCoreBridge.isNativeLibraryLoaded() || symphoniaCodecs.isNotEmpty()) {
            supported.addAll(listOf("flac", "alac", "wav", "aiff"))
        }
        supported.addAll(listOf("opus", "aac", "mp3", "vorbis"))
        return supported.toList()
    }

    fun acceptCodecsParam(): String = acceptCodecsList().joinToString(",")

    fun supportsTier2Codec(codec: String): Boolean {
        val norm = codec.trim().lowercase()
        return decoders.any { it.canonicalCodec == norm }
    }

    fun formatDiagnosticsSummary(): String {
        val hwCount = decoders.count { it.isHardwareAccelerated }
        val inProcCount = decoders.count { it.isInProcessSoftware }
        return "accept_codecs=[${acceptCodecsParam()}] · ${decoders.size} MediaCodec audio decoders " +
            "($hwCount HW, $inProcCount in-proc) · Symphonia=[${symphoniaCodecs.joinToString(",")}]"
    }
}

/**
 * Probes device `MediaCodecList` audio decoders (name, hardware vs software, AAC profiles,
 * sample rates, channel counts, DRM secure decoders) plus compiled Symphonia codecs at startup.
 */
object CodecCapabilityMatrix {
    @Volatile
    private var cachedSnapshot: CodecCapabilityMatrixSnapshot? = null

    val compiledSymphoniaCodecs: List<String> = listOf(
        "flac",
        "alac",
        "pcm_wav",
        "pcm_aiff",
        "mp3",
        "vorbis",
        "aac_non_gapless",
    )

    fun inspect(@Suppress("UNUSED_PARAMETER") context: Context? = null, forceRefresh: Boolean = false): CodecCapabilityMatrixSnapshot {
        if (!forceRefresh) {
            cachedSnapshot?.let { return it }
        }
        val probed = probeMediaCodecList()
        cachedSnapshot = probed
        return probed
    }

    fun buildFromDecoderEntries(
        entries: List<CodecDecoderEntry>,
        drmDetected: Boolean = false,
    ): CodecCapabilityMatrixSnapshot = CodecCapabilityMatrixSnapshot(
        decoders = entries,
        symphoniaCodecs = compiledSymphoniaCodecs,
        drmSecureDecodersDetected = drmDetected,
        experimentalRustLicenseNotes = "symphonia-adapter-libopus (MIT/Apache-2.0 + BSD libopus) is GPL-3 compatible; " +
            "symphonia-adapter-fdk-aac (non-free) is excluded—AAC uses NDK AMediaCodec/MediaCodec.",
        media3FfmpegModuleNote = "Tier 2 formats (AMR/WMA/APE/WavPack/MP2/AC-3/E-AC-3) require capability match " +
            "or LGPL-only media3-decoder-ffmpeg build or opt-in server transcoding.",
    )

    private fun probeMediaCodecList(): CodecCapabilityMatrixSnapshot {
        val entries = mutableListOf<CodecDecoderEntry>()
        var drmDetected = false

        val codecInfos = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        }.getOrDefault(emptyArray())

        for (info in codecInfos) {
            if (info.isEncoder) continue
            for (mime in info.supportedTypes) {
                val lowerMime = mime.lowercase()
                if (!lowerMime.startsWith("audio/")) continue
                if (info.name.contains(".secure", ignoreCase = true)) {
                    drmDetected = true
                }
                val canonical = canonicalCodecFromMime(lowerMime) ?: continue
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull()
                val audioCaps = caps?.audioCapabilities
                val maxCh = audioCaps?.maxInputChannelCount ?: 2
                val rates = audioCaps?.supportedSampleRates?.toList().orEmpty()
                val profiles = extractAacProfiles(lowerMime, caps)

                val isSw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    info.name.startsWith("OMX.google.", ignoreCase = true) ||
                        info.name.startsWith("c2.android.", ignoreCase = true)
                }
                val isInProc = info.name.contains("c2.android.inproc", ignoreCase = true)
                val tier = when (canonical) {
                    "aac", "he-aac", "mp3", "opus", "vorbis", "flac", "alac", "wav", "aiff" -> CodecTier.TIER_1
                    else -> CodecTier.TIER_2
                }

                entries += CodecDecoderEntry(
                    canonicalCodec = canonical,
                    mimeType = mime,
                    decoderName = info.name,
                    isHardwareAccelerated = !isSw,
                    isInProcessSoftware = isInProc,
                    maxChannelCount = maxCh,
                    sampleRatesHz = rates,
                    aacProfiles = profiles,
                    tier = tier,
                )
            }
        }

        // Robolectric or stripped environments may return empty MediaCodecList; seed known API 28+ baseline.
        if (entries.isEmpty()) {
            entries += listOf(
                CodecDecoderEntry("aac", "audio/mp4a-latm", "c2.android.aac.decoder", false, false, 8, listOf(44100, 48000), listOf("AAC-LC", "HE-AAC", "HE-AACv2"), CodecTier.TIER_1),
                CodecDecoderEntry("mp3", "audio/mpeg", "c2.android.mp3.decoder", false, false, 2, listOf(44100, 48000), emptyList(), CodecTier.TIER_1),
                CodecDecoderEntry("opus", "audio/opus", "c2.android.opus.decoder", false, false, 8, listOf(48000), emptyList(), CodecTier.TIER_1),
                CodecDecoderEntry("vorbis", "audio/vorbis", "c2.android.vorbis.decoder", false, false, 8, listOf(44100, 48000), emptyList(), CodecTier.TIER_1),
                CodecDecoderEntry("flac", "audio/flac", "c2.android.flac.decoder", false, false, 8, listOf(44100, 48000, 96000, 192000), emptyList(), CodecTier.TIER_1),
                CodecDecoderEntry("wav", "audio/raw", "c2.android.raw.decoder", false, false, 8, listOf(44100, 48000, 96000), emptyList(), CodecTier.TIER_1),
            )
        }

        return buildFromDecoderEntries(entries, drmDetected)
    }

    private fun extractAacProfiles(
        lowerMime: String,
        caps: MediaCodecInfo.CodecCapabilities?,
    ): List<String> {
        if (!lowerMime.contains("mp4a") && !lowerMime.contains("aac")) return emptyList()
        val profiles = linkedSetOf<String>()
        caps?.profileLevels?.forEach { pl ->
            when (pl.profile) {
                MediaCodecInfo.CodecProfileLevel.AACObjectLC -> profiles.add("AAC-LC")
                MediaCodecInfo.CodecProfileLevel.AACObjectHE -> profiles.add("HE-AAC")
                MediaCodecInfo.CodecProfileLevel.AACObjectHE_PS -> profiles.add("HE-AACv2")
                MediaCodecInfo.CodecProfileLevel.AACObjectELD -> profiles.add("AAC-ELD")
            }
        }
        return profiles.toList()
    }

    fun canonicalCodecFromMime(lowerMime: String): String? = when {
        "opus" in lowerMime -> "opus"
        "vorbis" in lowerMime -> "vorbis"
        "mp4a" in lowerMime || "aac" in lowerMime -> "aac"
        "mpeg" in lowerMime || "mp3" in lowerMime -> "mp3"
        "flac" in lowerMime -> "flac"
        "alac" in lowerMime -> "alac"
        "raw" in lowerMime || "wav" in lowerMime -> "wav"
        "aiff" in lowerMime -> "aiff"
        "3gpp" in lowerMime || "amr" in lowerMime -> "amr"
        "x-ms-wma" in lowerMime || "wma" in lowerMime -> "wma"
        "ape" in lowerMime -> "ape"
        "wavpack" in lowerMime || "wv" in lowerMime -> "wavpack"
        "mp2" in lowerMime -> "mp2"
        "eac3" in lowerMime -> "e-ac-3"
        "ac3" in lowerMime -> "ac-3"
        else -> null
    }
}
