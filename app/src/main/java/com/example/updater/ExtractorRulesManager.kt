package com.example.updater

import android.content.Context
import com.example.data.remote.BackendClientFactory
import com.example.diagnostics.CadenceDiagnosticsLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * Declarative audio-extractor configuration manifest.
 * Updates metadata, client identifiers, audio-only itag preferences, and signature parameter keys
 * purely via verified JSON — strictly zero dynamic `.dex`, `.jar`, or `.so` loading.
 */
@Serializable
data class ExtractorRulesManifest(
    @SerialName("extractor_id")
    val extractorId: String = "ytmusic_audio_rules",
    @SerialName("bundle_version")
    val bundleVersion: Int = 20261201,
    @SerialName("schema_version")
    val schemaVersion: String = "1.0.0",
    @SerialName("updated_at_iso")
    val updatedAtIso: String = "2026-12-01T00:00:00Z",
    @SerialName("client_name")
    val clientName: String = "ANDROID_MUSIC",
    @SerialName("client_version")
    val clientVersion: String = "7.29.52",
    @SerialName("audio_itag_preference")
    val audioItagPreference: List<Int> = listOf(251, 250, 249, 141, 140, 139),
    @SerialName("signature_param_keys")
    val signatureParamKeys: List<String> = listOf("sig", "s", "n"),
    @SerialName("stream_url_hosts")
    val streamUrlHosts: List<String> = listOf("googlevideo.com", "youtube.com", "music.youtube.com"),
    val sha256: String = "",
)

class ExtractorRulesManager(
    context: Context,
    private val client: OkHttpClient = BackendClientFactory.sharedOkHttpClient,
) {
    private val appContext = context.applicationContext
    private val rulesDir = File(appContext.filesDir, RULES_DIR_NAME)
    private val manifestFile = File(rulesDir, RULES_FILE_NAME)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Synchronized
    fun currentManifest(): ExtractorRulesManifest {
        if (manifestFile.exists()) {
            val loaded = runCatching {
                json.decodeFromString<ExtractorRulesManifest>(manifestFile.readText(Charsets.UTF_8))
            }.getOrNull()
            if (loaded != null && loaded.bundleVersion > 0 && loaded.audioItagPreference.isNotEmpty()) {
                return loaded
            }
        }
        val bundled = ExtractorRulesManifest()
        return bundled.copy(sha256 = computeCanonicalSha256(bundled))
    }

    fun verifyDescriptorChecksum(manifest: ExtractorRulesManifest): Boolean {
        if (manifest.sha256.isBlank()) return false
        return computeCanonicalSha256(manifest).equals(manifest.sha256, ignoreCase = true)
    }

    @Synchronized
    fun applyVerifiedManifest(manifest: ExtractorRulesManifest): Result<ExtractorRulesManifest> = runCatching {
        require(manifest.audioItagPreference.isNotEmpty()) {
            "Extractor manifest must define audio_itag_preference"
        }
        require(verifyDescriptorChecksum(manifest)) {
            "Extractor rule manifest SHA-256 verification failed"
        }
        rulesDir.mkdirs()
        val tmpFile = File(rulesDir, "$RULES_FILE_NAME.tmp")
        tmpFile.writeText(json.encodeToString(manifest), Charsets.UTF_8)
        if (manifestFile.exists()) {
            manifestFile.delete()
        }
        tmpFile.renameTo(manifestFile)
        CadenceDiagnosticsLog.info(
            "Extractor",
            "Applied declarative extractor rules v${manifest.bundleVersion} (${manifest.sha256.take(12)}…)",
        )
        manifest
    }

    suspend fun refreshFromBackend(backendBaseUrl: String): Result<ExtractorRulesManifest> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = BackendClientFactory.normalizeBaseUrl(backendBaseUrl)
                val req = Request.Builder()
                    .url("${base}system/extractor-rules")
                    .header("Accept", "application/json")
                    .build()

                val rawJson = client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("Backend returned HTTP ${resp.code} for extractor rules")
                    }
                    resp.body?.string() ?: error("Empty extractor rules response")
                }
                val parsed = json.decodeFromString<ExtractorRulesManifest>(rawJson)
                applyVerifiedManifest(parsed).getOrThrow()
            }
        }

    fun resetToBundledDefaults(): ExtractorRulesManifest {
        synchronized(this) {
            runCatching { manifestFile.delete() }
            return currentManifest()
        }
    }

    companion object {
        const val RULES_DIR_NAME = "extractor_rules"
        const val RULES_FILE_NAME = "rules_manifest.json"

        fun computeCanonicalSha256(manifest: ExtractorRulesManifest): String {
            val itags = manifest.audioItagPreference.joinToString(",")
            val sigKeys = manifest.signatureParamKeys.joinToString(",") { "\"$it\"" }
            val hosts = manifest.streamUrlHosts.joinToString(",") { "\"$it\"" }
            val canonical = buildString {
                append("{")
                append("\"audio_itag_preference\":[$itags],")
                append("\"bundle_version\":${manifest.bundleVersion},")
                append("\"client_name\":\"${manifest.clientName}\",")
                append("\"client_version\":\"${manifest.clientVersion}\",")
                append("\"extractor_id\":\"${manifest.extractorId}\",")
                append("\"schema_version\":\"${manifest.schemaVersion}\",")
                append("\"signature_param_keys\":[$sigKeys],")
                append("\"stream_url_hosts\":[$hosts]")
                append("}")
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
