package com.example.playback

import java.net.URI
import java.util.Locale

class InvalidPlaybackUriException(message: String) : IllegalArgumentException(message)

/**
 * Validates source identifiers and authorized remote playback URIs before handing descriptors to Media3.
 * Enforces HTTPS, rejects embedded credentials and non-standard ports, blocks loopback/private/IP-literal
 * hosts, and checks the configured provider host allowlist.
 */
object PlaybackUriValidator {
    private val safeIdRegex = Regex("^[A-Za-z0-9._:-]{1,160}$")
    private val ipv4Regex = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
    private val numericHostRegex = Regex("^(?:\\d+|0x[0-9a-fA-F]+)$")

    fun validateSafeIdentifier(value: String, fieldName: String): String {
        val cleaned = value.trim()
        if (cleaned.isEmpty() || ".." in cleaned || !safeIdRegex.matches(cleaned)) {
            throw InvalidPlaybackUriException("Invalid $fieldName format.")
        }
        return cleaned
    }

    fun validateSafeIdentifierOrNull(value: String, fieldName: String): Boolean =
        runCatching { validateSafeIdentifier(value, fieldName) }.isSuccess

    fun isForbiddenHost(rawHost: String?): Boolean {
        val host = rawHost?.trim()?.lowercase(Locale.US)?.trimEnd('.') ?: return true
        if (host.isEmpty()) return true
        if (host == "localhost" || host == "localhost.localdomain") return true
        if (host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".localhost")) {
            return true
        }
        // Reject raw IPv4, integer/hex IP literals, and IPv6 bracket/colon literals without DNS resolution.
        if (ipv4Regex.matches(host) || numericHostRegex.matches(host) || host.startsWith("[") || ':' in host) {
            return true
        }
        return false
    }

    fun hostMatchesAllowlist(rawHost: String?, allowedHosts: Set<String>): Boolean {
        val host = rawHost?.trim()?.lowercase(Locale.US)?.trimEnd('.') ?: return false
        if (host.isEmpty() || allowedHosts.isEmpty()) return false
        return allowedHosts.any { candidate ->
            val normalized = candidate.trim().lowercase(Locale.US).trimEnd('.')
            normalized.isNotEmpty() && (host == normalized || host.endsWith(".$normalized"))
        }
    }

    private val disallowedYouTubeStreamHosts = setOf(
        "youtube.com",
        "youtu.be",
        "googlevideo.com",
        "youtube-nocookie.com",
        "youtube.googleapis.com",
        "googleapis.com",
    )

    fun isDisallowedYouTubeStreamHost(rawHost: String?): Boolean {
        val host = rawHost?.trim()?.lowercase(Locale.US)?.trimEnd('.') ?: return true
        return disallowedYouTubeStreamHosts.any { blocked ->
            host == blocked || host.endsWith(".$blocked")
        }
    }

    /**
     * Validates a direct HTTPS audio URL from a publisher-provided podcast RSS/Atom enclosure
     * or authorized public HTTPS feed. Enforces HTTPS, port 443, non-private public host,
     * zero embedded credentials, and explicitly blocks YouTube/googlevideo domains.
     */
    fun validatePublicHttpsAudioUri(rawUri: String): String {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty()) {
            throw InvalidPlaybackUriException("Playback URI cannot be empty.")
        }
        val parsed = try {
            URI(trimmed)
        } catch (err: Exception) {
            throw InvalidPlaybackUriException("Malformed playback URI: ${err.message}")
        }

        val scheme = parsed.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "https") {
            throw InvalidPlaybackUriException("Playback URI scheme '$scheme' is rejected; HTTPS is required.")
        }
        if (!parsed.rawUserInfo.isNullOrEmpty()) {
            throw InvalidPlaybackUriException("Playback URI must not contain embedded userinfo credentials.")
        }
        if (parsed.port != -1 && parsed.port != 443) {
            throw InvalidPlaybackUriException("Playback URI port ${parsed.port} is not permitted.")
        }

        val host = parsed.host
        if (isForbiddenHost(host)) {
            throw InvalidPlaybackUriException("Playback host is loopback, IP-literal, internal, or invalid.")
        }
        if (isDisallowedYouTubeStreamHost(host)) {
            throw InvalidPlaybackUriException("Direct YouTube audiovisual stream URLs are not permitted.")
        }
        if (host == null || '.' !in host) {
            throw InvalidPlaybackUriException("Playback host must be a valid public domain.")
        }

        return trimmed
    }

    fun validateHttpsEnclosureUri(rawUri: String): String = validatePublicHttpsAudioUri(rawUri)

    fun validateAuthorizedHttpsUri(
        rawUri: String,
        allowedHosts: Set<String>,
    ): String {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty()) {
            throw InvalidPlaybackUriException("Playback URI cannot be empty.")
        }
        val parsed = try {
            URI(trimmed)
        } catch (err: Exception) {
            throw InvalidPlaybackUriException("Malformed playback URI: ${err.message}")
        }

        val scheme = parsed.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "https") {
            throw InvalidPlaybackUriException("Playback URI scheme '$scheme' is rejected; HTTPS is required.")
        }
        if (!parsed.rawUserInfo.isNullOrEmpty()) {
            throw InvalidPlaybackUriException("Playback URI must not contain embedded userinfo credentials.")
        }
        if (parsed.port != -1 && parsed.port != 443) {
            throw InvalidPlaybackUriException("Playback URI port ${parsed.port} is not permitted.")
        }

        val host = parsed.host
        if (isForbiddenHost(host)) {
            throw InvalidPlaybackUriException("Playback host is loopback, IP-literal, internal, or invalid.")
        }
        if (!hostMatchesAllowlist(host, allowedHosts)) {
            throw InvalidPlaybackUriException("Playback host '$host' is outside the authorized host allowlist.")
        }

        return trimmed
    }

    /**
     * Validates a yt-dlp upstream URL returned by the backend's /v1/stream endpoint.
     * The backend proxies YouTube audio through its own infrastructure, so the upstream URL
     * may be a GoogleVideo/YouTube streaming domain. We allow these because the backend
     * validates and proxies the content, and the Android client only ever talks to the backend.
     *
     * Still enforces: HTTPS, no embedded credentials, port 443, valid public host.
     * Does NOT block YouTube/googlevideo domains since the backend is the trusted proxy.
     */
    fun validateYtdlpUpstreamUri(rawUri: String): String {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty()) {
            throw InvalidPlaybackUriException("Upstream URI cannot be empty.")
        }
        val parsed = try {
            URI(trimmed)
        } catch (err: Exception) {
            throw InvalidPlaybackUriException("Malformed upstream URI: ${err.message}")
        }

        val scheme = parsed.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "https") {
            throw InvalidPlaybackUriException("Upstream URI scheme '$scheme' is rejected; HTTPS is required.")
        }
        if (!parsed.rawUserInfo.isNullOrEmpty()) {
            throw InvalidPlaybackUriException("Upstream URI must not contain embedded userinfo credentials.")
        }
        if (parsed.port != -1 && parsed.port != 443) {
            throw InvalidPlaybackUriException("Upstream URI port ${parsed.port} is not permitted.")
        }

        val host = parsed.host
        if (isForbiddenHost(host)) {
            throw InvalidPlaybackUriException("Upstream host is loopback, IP-literal, internal, or invalid.")
        }
        if (host == null || '.' !in host) {
            throw InvalidPlaybackUriException("Upstream host must be a valid public domain.")
        }

        return trimmed
    }
}
