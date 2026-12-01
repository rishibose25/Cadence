package com.example.updater

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.data.remote.BackendClientFactory
import com.example.diagnostics.CadenceDiagnosticsLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

@Serializable
data class GitHubReleaseAssetDto(
    val name: String,
    @SerialName("browser_download_url")
    val downloadUrl: String,
    val size: Long = 0L,
    val digest: String? = null,
)

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name")
    val tagName: String,
    val name: String = "",
    val body: String = "",
    @SerialName("html_url")
    val htmlUrl: String = "",
    val prerelease: Boolean = false,
    val assets: List<GitHubReleaseAssetDto> = emptyList(),
)

data class VerifiedUpdateCandidate(
    val latestVersion: String,
    val currentVersion: String,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val expectedSha256: String,
    val expectedSigningCertSha256: String?,
    val releasePageUrl: String,
)

sealed interface UpdaterCheckState {
    data object Idle : UpdaterCheckState
    data object Checking : UpdaterCheckState
    data class UpToDate(val currentVersion: String) : UpdaterCheckState
    data class UpdateAvailable(val candidate: VerifiedUpdateCandidate) : UpdaterCheckState
    data class VerifiedReadyToInstall(val apkFile: File, val sha256: String) : UpdaterCheckState
    data class Error(val message: String) : UpdaterCheckState
}

/**
 * Checks GitHub Releases API over HTTPS, validates APK SHA-256 digest and signing-key
 * certificate fingerprint before offering standard Android package installation.
 * Never executes dynamically downloaded bytecode or native libraries inside Cadence.
 */
object ReleaseUpdater {
    const val DEFAULT_GITHUB_REPO = "cadence-audio/cadence"
    private val json = Json { ignoreUnknownKeys = true }

    fun normalizeVersion(rawTag: String): String =
        rawTag.trim().removePrefix("v").removePrefix("V").substringBefore('-')

    fun isNewerVersion(candidateTag: String, currentVersion: String): Boolean {
        val candidateParts = normalizeVersion(candidateTag).split('.').mapNotNull { it.toIntOrNull() }
        val currentParts = normalizeVersion(currentVersion).split('.').mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(candidateParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val a = candidateParts.getOrElse(i) { 0 }
            val b = currentParts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    fun computeSha256Hex(file: File): String {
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

    fun computeSha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun parseSha256FromReleaseNotesOrChecksums(
        assetName: String,
        bodyText: String,
        checksumsText: String? = null,
    ): String? {
        val sources = listOfNotNull(checksumsText, bodyText)
        val hexPattern = Regex("([0-9a-fA-F]{64})\\s+\\*?([^\\s]+)")
        for (src in sources) {
            for (match in hexPattern.findAll(src)) {
                val hash = match.groupValues[1].lowercase()
                val file = match.groupValues[2]
                if (file.equals(assetName, ignoreCase = true) || file.endsWith(assetName, ignoreCase = true)) {
                    return hash
                }
            }
        }
        val inlineSha = Regex("(?i)sha256\\s*[:=]\\s*([0-9a-fA-F]{64})")
        return inlineSha.find(bodyText)?.groupValues?.get(1)?.lowercase()
    }

    fun parseSigningFingerprintFromNotes(bodyText: String): String? {
        val sigRegex = Regex("(?i)signing[_\\- ]?(?:cert|key)[_\\- ]?sha256\\s*[:=]\\s*([0-9a-fA-F:]{64,95})")
        val raw = sigRegex.find(bodyText)?.groupValues?.get(1) ?: return null
        val cleaned = raw.replace(":", "").lowercase()
        return cleaned.takeIf { it.length == 64 }
    }

    fun currentPackageSigningCertSha256(context: Context): Set<String> {
        return runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pkgInfo = pm.getPackageInfo(
                    context.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
                val signers = pkgInfo.signingInfo?.apkContentsSigners.orEmpty()
                signers.map { computeSha256Hex(it.toByteArray()) }.toSet()
            } else {
                @Suppress("DEPRECATION")
                val pkgInfo = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                pkgInfo.signatures.orEmpty().map { computeSha256Hex(it.toByteArray()) }.toSet()
            }
        }.getOrDefault(emptySet())
    }

    @Suppress("DEPRECATION")
    fun verifyApkArchiveSigningKey(
        context: Context,
        apkFile: File,
        expectedCertSha256: String?,
    ): Boolean {
        val archiveInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
            } else {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNATURES,
                )
            }
        }.getOrNull() ?: return false

        val apkCerts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.signingInfo?.apkContentsSigners.orEmpty()
                .map { computeSha256Hex(it.toByteArray()) }
                .toSet()
        } else {
            archiveInfo.signatures.orEmpty()
                .map { computeSha256Hex(it.toByteArray()) }
                .toSet()
        }

        if (apkCerts.isEmpty()) return false
        if (!expectedCertSha256.isNullOrBlank()) {
            return expectedCertSha256.replace(":", "").lowercase() in apkCerts
        }
        val installedCerts = currentPackageSigningCertSha256(context)
        return installedCerts.isEmpty() || apkCerts.any { it in installedCerts }
    }

    suspend fun checkLatestRelease(
        repoSlug: String = DEFAULT_GITHUB_REPO,
        currentVersion: String = BuildConfig.VERSION_NAME,
        client: OkHttpClient = BackendClientFactory.sharedOkHttpClient,
    ): UpdaterCheckState = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$repoSlug/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Cadence/${BuildConfig.VERSION_NAME}")
                .build()

            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("GitHub Releases returned HTTP ${resp.code}")
                }
                resp.body?.string() ?: error("Empty GitHub Releases response")
            }

            val release = json.decodeFromString<GitHubReleaseDto>(body)
            if (!isNewerVersion(release.tagName, currentVersion)) {
                return@runCatching UpdaterCheckState.UpToDate(currentVersion)
            }

            val apkAsset = release.assets.firstOrNull {
                it.name.endsWith(".apk", ignoreCase = true)
            } ?: error("Release ${release.tagName} has no APK asset.")

            val checksumsAsset = release.assets.firstOrNull {
                it.name.contains("SHA256", ignoreCase = true)
            }
            val checksumText = checksumsAsset?.let { asset ->
                runCatching {
                    client.newCall(Request.Builder().url(asset.downloadUrl).build())
                        .execute()
                        .use { it.body?.string() }
                }.getOrNull()
            }

            val assetDigest = apkAsset.digest?.removePrefix("sha256:")?.lowercase()
            val parsedSha = assetDigest
                ?: parseSha256FromReleaseNotesOrChecksums(apkAsset.name, release.body, checksumText)
                ?: error("Release ${release.tagName} is missing required SHA-256 verification digest.")

            val expectedCert = parseSigningFingerprintFromNotes(release.body)
            UpdaterCheckState.UpdateAvailable(
                VerifiedUpdateCandidate(
                    latestVersion = normalizeVersion(release.tagName),
                    currentVersion = currentVersion,
                    releaseNotes = release.body.take(800),
                    apkDownloadUrl = apkAsset.downloadUrl,
                    expectedSha256 = parsedSha,
                    expectedSigningCertSha256 = expectedCert,
                    releasePageUrl = release.htmlUrl,
                ),
            )
        }.getOrElse { err ->
            CadenceDiagnosticsLog.warn("Updater", "Release check failed: ${err.message}")
            UpdaterCheckState.Error(err.message ?: "Unable to check GitHub Releases")
        }
    }

    suspend fun downloadAndVerifyUpdate(
        context: Context,
        candidate: VerifiedUpdateCandidate,
        client: OkHttpClient = BackendClientFactory.sharedOkHttpClient,
    ): UpdaterCheckState = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.applicationContext.cacheDir, "updates").apply { mkdirs() }
            val targetFile = File(updatesDir, "cadence-${candidate.latestVersion}.apk")
            val req = Request.Builder()
                .url(candidate.apkDownloadUrl)
                .header("User-Agent", "Cadence/${BuildConfig.VERSION_NAME}")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Download failed (HTTP ${resp.code})")
                val stream = resp.body?.byteStream() ?: error("Empty APK download stream")
                targetFile.outputStream().use { out -> stream.copyTo(out) }
            }

            val actualSha = computeSha256Hex(targetFile)
            if (!actualSha.equals(candidate.expectedSha256, ignoreCase = true)) {
                targetFile.delete()
                error("SHA-256 mismatch: expected ${candidate.expectedSha256.take(12)}…, got ${actualSha.take(12)}…")
            }

            val signingValid = verifyApkArchiveSigningKey(
                context = context,
                apkFile = targetFile,
                expectedCertSha256 = candidate.expectedSigningCertSha256,
            )
            if (!signingValid) {
                targetFile.delete()
                error("APK signing certificate fingerprint failed verification.")
            }

            CadenceDiagnosticsLog.info("Updater", "Verified release APK ${candidate.latestVersion} (${actualSha.take(12)}…)")
            UpdaterCheckState.VerifiedReadyToInstall(targetFile, actualSha)
        }.getOrElse { err ->
            CadenceDiagnosticsLog.error("Updater", "APK verification failed: ${err.message}")
            UpdaterCheckState.Error(err.message ?: "APK download or verification failed")
        }
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
