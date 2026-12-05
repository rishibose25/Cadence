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
     * Validates a direct HTTPS audio URL from an authorized public API (Audius, iTunes previews)
     * or publisher-provided podcast RSS enclosure. Enforces HTTPS, port 443, non-private public host,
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
}
