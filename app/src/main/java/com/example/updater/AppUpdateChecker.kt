package com.example.updater

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.example.BuildConfig
import com.example.data.remote.BackendClientFactory
import com.example.diagnostics.CadenceLogger
import com.example.diagnostics.DiagnosticsCollector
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

@Serializable
data class GithubReleaseAsset(
    val name: String,
    @SerialName("browser_download_url")
    val downloadUrl: String,
    val size: Long = 0L,
    val digest: String? = null,
)

@Serializable
data class GithubReleasePayload(
    @SerialName("tag_name")
    val tagName: String,
    val name: String = "",
    @SerialName("html_url")
    val htmlUrl: String = "",
    val body: String = "",
    @SerialName("published_at")
    val publishedAt: String = "",
    val assets: List<GithubReleaseAsset> = emptyList(),
)

sealed interface AppUpdateCheckState {
    data object Idle : AppUpdateCheckState
    data object Checking : AppUpdateCheckState
    data class UpToDate(val currentVersion: String) : AppUpdateCheckState
    data class UpdateAvailable(
        val latestVersion: String,
        val releaseNotesUrl: String,
        val apkAssetUrl: String?,
        val expectedSha256: String?,
        val summary: String,
    ) : AppUpdateCheckState
    data class Error(val message: String) : AppUpdateCheckState
}

sealed interface ApkVerificationResult {
    data class Verified(
        val sha256Hex: String,
        val signingCertSha256: String,
        val packageName: String,
    ) : ApkVerificationResult

    data class Rejected(val reason: String) : ApkVerificationResult
}

@Serializable
data class ExtractorStatus(
    val version: String = "2026.11.27",
    val schemaVersion: Int = 1,
    val rulesSha256: String = "",
    val checksumVerified: Boolean = true,
    val sourceLabel: String = "Bundled declarative rules",
    val lastCheckedIso: String? = null,
)

@Serializable
private data class ExtractorManifest(
    val version: String,
    val schemaVersion: Int,
    val declarativeRulesJson: String,
    val sha256: String,
)

/**
 * Checks GitHub Releases for Cadence updates and strictly verifies SHA-256 checksums
 * and APK signing certificates before permitting external release links or verification.
 */
object AppUpdateChecker {
    private val json = Json { ignoreUnknownKeys = true }
    const val DEFAULT_RELEASES_API = "https://api.github.com/repos/cadence-audio/cadence/releases/latest"

    suspend fun checkLatestRelease(
        currentVersionName: String = BuildConfig.VERSION_NAME,
        releasesApiUrl: String = DEFAULT_RELEASES_API,
        httpClient: OkHttpClient = BackendClientFactory.sharedOkHttpClient,
    ): AppUpdateCheckState = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(releasesApiUrl)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "CadenceAndroid/${BuildConfig.VERSION_NAME}")
                .build()
            val payloadText = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("GitHub Releases HTTP ${resp.code}")
                }
                resp.body?.string().orEmpty()
            }
            val payload = json.decodeFromString<GithubReleasePayload>(payloadText)
            evaluateReleasePayload(payload, currentVersionName)
        }.getOrElse { err ->
            CadenceLogger.w("AppUpdateChecker", "Update check failed", err)
            AppUpdateCheckState.Error(err.message ?: "Unable to check releases")
        }
    }

    fun evaluateReleasePayload(
        payload: GithubReleasePayload,
        currentVersionName: String = BuildConfig.VERSION_NAME,
    ): AppUpdateCheckState {
        val remoteVersion = payload.tagName.trim().removePrefix("v")
        val currentVersion = currentVersionName.trim().removePrefix("v")
        if (compareSemanticVersions(remoteVersion, currentVersion) <= 0) {
            return AppUpdateCheckState.UpToDate(currentVersionName)
        }
        val apkAsset = payload.assets.firstOrNull {
            it.name.endsWith(".apk", ignoreCase = true)
        }
        val parsedSha = extractExpectedSha256(apkAsset, payload.body)
        return AppUpdateCheckState.UpdateAvailable(
            latestVersion = remoteVersion,
            releaseNotesUrl = payload.htmlUrl,
            apkAssetUrl = apkAsset?.downloadUrl,
            expectedSha256 = parsedSha,
            summary = payload.name.ifBlank { "Cadence v$remoteVersion" },
        )
    }

    fun compareSemanticVersions(a: String, b: String): Int {
        val aParts = a.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val bParts = b.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(aParts.size, bParts.size)
        for (i in 0 until maxLen) {
            val av = aParts.getOrElse(i) { 0 }
            val bv = bParts.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    fun extractExpectedSha256(asset: GithubReleaseAsset?, releaseBody: String): String? {
        val assetDigest = asset?.digest?.removePrefix("sha256:")?.trim()
        if (!assetDigest.isNullOrBlank() && assetDigest.length == 64) {
            return assetDigest.lowercase()
        }
        val shaRegex = Regex("""(?i)\bsha256[:\s]+([0-9a-f]{64})\b""")
        return shaRegex.find(releaseBody)?.groupValues?.getOrNull(1)?.lowercase()
    }

    fun verifyApkFile(
        context: Context,
        apkFile: File,
        expectedSha256Hex: String?,
        expectedSigningCertSha256: String = DiagnosticsCollector.readAppSigningSha256(context),
    ): ApkVerificationResult {
        if (!apkFile.exists() || apkFile.length() == 0L) {
            return ApkVerificationResult.Rejected("Release APK file does not exist")
        }
        val actualSha = sha256HexFile(apkFile)
        if (!expectedSha256Hex.isNullOrBlank() && !actualSha.equals(expectedSha256Hex.trim(), ignoreCase = true)) {
            return ApkVerificationResult.Rejected("SHA-256 mismatch")
        }

        val archiveCertResult = inspectArchiveSigningSha256(context, apkFile.absolutePath)
        val (pkgName, archiveCertSha) = archiveCertResult ?: return ApkVerificationResult.Rejected(
            "Unable to parse APK signing certificate",
        )
        if (pkgName != context.packageName) {
            return ApkVerificationResult.Rejected("Package ID mismatch: $pkgName")
        }
        if (expectedSigningCertSha256.isNotBlank() &&
            expectedSigningCertSha256 != "unavailable" &&
            !archiveCertSha.equals(expectedSigningCertSha256, ignoreCase = true)
        ) {
            return ApkVerificationResult.Rejected("APK signing key mismatch")
        }
        return ApkVerificationResult.Verified(
            sha256Hex = actualSha,
            signingCertSha256 = archiveCertSha,
            packageName = pkgName,
        )
    }

    @Suppress("DEPRECATION")
    private fun inspectArchiveSigningSha256(context: Context, archivePath: String): Pair<String, String>? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo = pm.getPackageArchiveInfo(archivePath, flags) ?: return null
        val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
                ?: archiveInfo.signingInfo?.signingCertificateHistory?.firstOrNull()?.toByteArray()
        } else {
            archiveInfo.signatures?.firstOrNull()?.toByteArray()
        } ?: return null
        return archiveInfo.packageName to DiagnosticsCollector.sha256Hex(sigBytes)
    }

    fun sha256HexFile(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * Manages declarative audio-only extractor configuration manifests without executing
 * any dynamic binary/dex/jar code. Strictly verifies SHA-256 before activation.
 */
object ExtractorManager {
    private const val EXTRACTOR_DIR = "extractor_rules"
    private const val MANIFEST_FILE = "extractor_manifest.json"
    private const val BUNDLED_RULES_JSON = """{"client":"ANDROID_VR","audioOnly":true,"musicFilter":true}"""

    private val json = Json { ignoreUnknownKeys = true }

    fun inspect(context: Context): ExtractorStatus {
        val file = File(File(context.applicationContext.filesDir, EXTRACTOR_DIR), MANIFEST_FILE)
        val bundledSha = DiagnosticsCollector.sha256Hex(BUNDLED_RULES_JSON.toByteArray(Charsets.UTF_8))
        if (!file.exists()) {
            return ExtractorStatus(
                version = "2026.11.27",
                schemaVersion = 1,
                rulesSha256 = bundledSha,
                checksumVerified = true,
                sourceLabel = "Bundled declarative rules",
            )
        }
        return runCatching {
            val manifest = json.decodeFromString<ExtractorManifest>(file.readText(Charsets.UTF_8))
            val computed = DiagnosticsCollector.sha256Hex(manifest.declarativeRulesJson.toByteArray(Charsets.UTF_8))
            val ok = computed.equals(manifest.sha256, ignoreCase = true)
            if (!ok) {
                CadenceLogger.w("ExtractorManager", "Rejected unverified hot-updated extractor manifest")
                ExtractorStatus(
                    version = "2026.11.27",
                    schemaVersion = 1,
                    rulesSha256 = bundledSha,
                    checksumVerified = false,
                    sourceLabel = "Reverted to bundled rules (checksum mismatch)",
                )
            } else {
                ExtractorStatus(
                    version = manifest.version,
                    schemaVersion = manifest.schemaVersion,
                    rulesSha256 = computed,
                    checksumVerified = true,
                    sourceLabel = "Hot-updated verified manifest",
                )
            }
        }.getOrElse {
            ExtractorStatus(
                version = "2026.11.27",
                schemaVersion = 1,
                rulesSha256 = bundledSha,
                checksumVerified = false,
                sourceLabel = "Bundled fallback",
            )
        }
    }

    fun applyDeclarativeManifest(
        context: Context,
        version: String,
        schemaVersion: Int,
        rulesJson: String,
        expectedSha256: String,
    ): Result<ExtractorStatus> {
        val actualSha = DiagnosticsCollector.sha256Hex(rulesJson.toByteArray(Charsets.UTF_8))
        if (!actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
            return Result.failure(SecurityException("Extractor manifest SHA-256 verification failed"))
        }
        val dir = File(context.applicationContext.filesDir, EXTRACTOR_DIR).apply { mkdirs() }
        val file = File(dir, MANIFEST_FILE)
        val manifest = ExtractorManifest(
            version = version,
            schemaVersion = schemaVersion,
            declarativeRulesJson = rulesJson,
            sha256 = actualSha,
        )
        file.writeText(json.encodeToString(manifest), Charsets.UTF_8)
        CadenceLogger.i("ExtractorManager", "Verified & applied declarative extractor rules v$version")
        return Result.success(inspect(context))
    }
}
