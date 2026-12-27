package com.example.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

sealed interface PlaybackError {
    val userMessage: String
    val canRetry: Boolean
    val canClearCacheAndRetry: Boolean
        get() = false

    data class StreamExpired(
        override val userMessage: String = "Stream URL expired and could not be refreshed.",
        override val canRetry: Boolean = true,
        override val canClearCacheAndRetry: Boolean = true,
    ) : PlaybackError

    data class PreviewOnly(
        val reportedDurationMs: Long? = null,
        val expectedDurationMs: Long? = null,
        override val userMessage: String = "Source only provided a short preview instead of the full audio item.",
        override val canRetry: Boolean = false,
    ) : PlaybackError

    data class PrematureEnd(
        val trackId: String,
        val positionMs: Long,
        val expectedDurationMs: Long,
        val attemptsUsed: Int,
        override val userMessage: String = "Playback ended unexpectedly before the end of the track.",
        override val canRetry: Boolean = true,
        override val canClearCacheAndRetry: Boolean = true,
    ) : PlaybackError

    data class NotAuthorized(
        val statusCode: Int? = null,
        override val userMessage: String = "Authorization denied by source provider.",
        override val canRetry: Boolean = false,
    ) : PlaybackError

    data class SourceUnavailable(
        val detail: String = "",
        override val userMessage: String = "Track is currently unavailable from this source.",
        override val canRetry: Boolean = false,
    ) : PlaybackError

    data class UnsupportedSource(
        val detail: String = "",
        override val userMessage: String = "Source provides metadata only without an authorized playback stream.",
        override val canRetry: Boolean = false,
    ) : PlaybackError

    data class SourceNeedsUpdate(
        val detail: String,
        override val userMessage: String = "Audio source requires an extractor or resolver update.",
        override val canRetry: Boolean = true,
    ) : PlaybackError

    data class NetworkUnavailable(
        override val userMessage: String = "No network connection available for streaming.",
        override val canRetry: Boolean = true,
    ) : PlaybackError

    data class BackendUnreachable(
        val endpoint: String,
        override val userMessage: String = "Catalog server is unreachable; check backend URL in Settings.",
        override val canRetry: Boolean = true,
    ) : PlaybackError

    sealed interface UnsupportedAudioFormat : PlaybackError

    data class DecoderUnsupported(
        val detail: String = "",
        override val userMessage: String = "Audio format is unsupported on this device.",
        override val canRetry: Boolean = false,
    ) : UnsupportedAudioFormat

    data class DecoderFailed(
        val detail: String = "",
        override val userMessage: String = "Audio decoder failed during playback.",
        override val canRetry: Boolean = true,
        override val canClearCacheAndRetry: Boolean = true,
    ) : PlaybackError

    data class ProtectedContent(
        override val userMessage: String = "Protected content — can't play.",
        override val canRetry: Boolean = false,
    ) : PlaybackError

    data class UnknownPlaybackFailure(
        val codeName: String,
        override val userMessage: String = "Playback failed ($codeName).",
        override val canRetry: Boolean = true,
        override val canClearCacheAndRetry: Boolean = true,
    ) : PlaybackError
}

object PlaybackErrorMapper {
    fun isRecoverableStatusCode(code: Int): Boolean = code == 410

    fun isPolicyOrBlockStatusCode(code: Int): Boolean = code in setOf(401, 403, 429, 451)

    fun isCdnStreamUrlExpired(cause: Throwable?): Boolean {
        if (cause !is HttpDataSource.InvalidResponseCodeException) return false
        val uriStr = cause.dataSpec.uri.toString().lowercase()
        val isCdnUrl = uriStr.contains("googlevideo.com") || uriStr.contains("videoplayback")
        return isCdnUrl && (cause.responseCode == 403 || cause.responseCode == 410)
    }

    fun isRecoverableCause(errorCode: Int, cause: Throwable?): Boolean {
        if (isCdnStreamUrlExpired(cause)) {
            return true
        }
        if (isPolicyOrBlockCause(errorCode, cause)) {
            return false
        }
        if (cause is MediaResolutionException) {
            return cause.state is MediaResolutionState.Expired && cause.state.refreshSupported
        }
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            return isRecoverableStatusCode(cause.responseCode)
        }
        return errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
            cause?.message?.contains("410") == true
    }

    fun isAuthorizationDeniedCause(errorCode: Int, cause: Throwable?): Boolean {
        if (isCdnStreamUrlExpired(cause)) {
            return false
        }
        if (cause is MediaResolutionException && cause.state is MediaResolutionState.NotAuthorized) {
            return true
        }
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            return cause.responseCode == 401 || cause.responseCode == 403
        }
        if (errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
            val msg = cause?.message.orEmpty()
            return msg.contains("401") || msg.contains("403")
        }
        return false
    }

    fun isPolicyOrBlockCause(errorCode: Int, cause: Throwable?): Boolean {
        if (isCdnStreamUrlExpired(cause)) {
            return false
        }
        if (isAuthorizationDeniedCause(errorCode, cause)) {
            return true
        }
        if (cause is MediaResolutionException) {
            val state = cause.state
            if (state is MediaResolutionState.UnsupportedSource) return true
            if (state is MediaResolutionState.Unavailable &&
                (state.errorCode in BLOCK_OR_RATE_LIMIT_CODES || isBotChallengeState(state))
            ) {
                return true
            }
        }
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            return isPolicyOrBlockStatusCode(cause.responseCode)
        }
        if (errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
            val msg = cause?.message.orEmpty()
            return msg.contains("429") || msg.contains("451") ||
                msg.contains("bot_challenge", ignoreCase = true) ||
                msg.contains("rate_limit", ignoreCase = true) ||
                msg.contains("not a bot", ignoreCase = true)
        }
        return false
    }

    internal fun isBotChallengeState(state: MediaResolutionState.Unavailable): Boolean {
        val code = state.errorCode?.lowercase().orEmpty()
        if (code in setOf("login_required", "bot_challenge_detected", "bot_challenge")) return true
        val msg = state.message
        return msg.contains("not a bot", ignoreCase = true) ||
            msg.contains("sign in to confirm", ignoreCase = true)
    }

    private val BLOCK_OR_RATE_LIMIT_CODES = setOf(
        "rate_limit_exceeded",
        "provider_rate_limited",
        "bot_challenge_detected",
        "bot_challenge",
        "login_required",
        "source_blocked",
        "http_429",
        "http_451",
    )

    fun isRecoverableHttpExpiry(exception: PlaybackException): Boolean =
        isRecoverableCause(exception.errorCode, exception.cause)

    fun fromResolutionState(state: MediaResolutionState): PlaybackError? = when (state) {
        is MediaResolutionState.Ready -> null
        is MediaResolutionState.PreviewOnly -> PlaybackError.PreviewOnly(
            reportedDurationMs = state.reportedDurationMs,
            expectedDurationMs = state.metadataDurationMs,
            userMessage = state.message,
            canRetry = false,
        )
        is MediaResolutionState.NotAuthorized -> PlaybackError.NotAuthorized(
            userMessage = state.message,
            canRetry = false,
        )
        is MediaResolutionState.Unavailable -> {
            val detail = state.errorCode ?: state.message
            val userMsg = if (isBotChallengeState(state)) {
                "YouTube blocked direct playback on this network (bot check). Configure a backend server in Settings or play Podcasts/local tracks."
            } else if (state.errorCode == "http_429") {
                "YouTube rate limited playback requests. Waiting briefly before next attempt."
            } else {
                state.message
            }
            PlaybackError.SourceUnavailable(
                detail = detail,
                userMessage = userMsg,
                canRetry = state.errorCode == "http_429",
            )
        }
        is MediaResolutionState.UnsupportedSource -> PlaybackError.UnsupportedSource(
            detail = state.errorCode ?: state.message,
            userMessage = state.message,
            canRetry = false,
        )
        is MediaResolutionState.Expired -> PlaybackError.StreamExpired(
            userMessage = state.message,
            canRetry = state.refreshSupported,
        )
        is MediaResolutionState.NetworkFailure -> PlaybackError.NetworkUnavailable(
            userMessage = state.message,
            canRetry = true,
        )
    }

    fun isDrmErrorCode(errorCode: Int): Boolean = errorCode in setOf(
        PlaybackException.ERROR_CODE_DRM_UNSPECIFIED,
        PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
        PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
        PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
        PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION,
        PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
        PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED,
    )

    fun mapErrorCode(
        errorCode: Int,
        errorCodeName: String,
        cause: Throwable?,
        backendUrl: String,
    ): PlaybackError {
        if (cause is MediaResolutionException) {
            fromResolutionState(cause.state)?.let { return it }
        }
        if (isCdnStreamUrlExpired(cause)) {
            return PlaybackError.StreamExpired(
                userMessage = "Stream playback token expired; refreshing stream URL...",
            )
        }
        if (isDrmErrorCode(errorCode) ||
            cause?.message?.contains("DRM", ignoreCase = true) == true ||
            cause?.message?.contains("widevine", ignoreCase = true) == true
        ) {
            return PlaybackError.ProtectedContent()
        }
        if (isAuthorizationDeniedCause(errorCode, cause)) {
            val statusCode = (cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            return PlaybackError.NotAuthorized(
                statusCode = statusCode,
                userMessage = statusCode?.let { "Authorization denied by source provider (HTTP $it)." }
                    ?: "Authorization denied by source provider.",
                canRetry = false,
            )
        }
        if (cause is HttpDataSource.InvalidResponseCodeException && (cause.responseCode == 429 || cause.responseCode == 451)) {
            val code = cause.responseCode
            val userMsg = if (code == 429) {
                "Source provider rate limit active (HTTP 429). Wait briefly or play Podcasts/local tracks."
            } else {
                "Source provider restricted playback (HTTP 451). Play Podcasts or local tracks."
            }
            return PlaybackError.SourceUnavailable(
                detail = "http_$code",
                userMessage = userMsg,
                canRetry = false,
            )
        }
        if (isRecoverableCause(errorCode, cause)) {
            return PlaybackError.StreamExpired(
                userMessage = "Stream descriptor expired (HTTP 410) after refresh attempt.",
            )
        }
        if (cause is UnknownHostException || cause is SocketTimeoutException) {
            return PlaybackError.NetworkUnavailable()
        }
        if (cause is IOException && cause.message?.contains("Offline mode", ignoreCase = true) == true) {
            return PlaybackError.NetworkUnavailable(
                userMessage = "Offline mode is active — download or cache this track to play offline.",
                canRetry = false,
            )
        }
        if (cause is IOException && cause.message?.contains("Stream resolution failed", ignoreCase = true) == true) {
            return PlaybackError.SourceNeedsUpdate(detail = cause.message ?: "Resolver failed")
        }
        if (cause is IOException && cause.message?.contains("No compatible audio stream", ignoreCase = true) == true) {
            return PlaybackError.DecoderUnsupported(
                detail = cause.message ?: errorCodeName,
                userMessage = "Codec unsupported on device; enable Server Transcoding in Settings > Player.",
            )
        }
        return when (errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            -> PlaybackError.NetworkUnavailable()

            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            -> PlaybackError.SourceUnavailable(
                detail = cause?.message ?: errorCodeName,
                userMessage = cause?.message ?: "Source unavailable ($errorCodeName).",
            )

            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            -> PlaybackError.DecoderUnsupported(detail = cause?.message ?: errorCodeName)

            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            -> PlaybackError.DecoderFailed(detail = cause?.message ?: errorCodeName)

            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> PlaybackError.BackendUnreachable(backendUrl)

            else -> PlaybackError.UnknownPlaybackFailure(codeName = errorCodeName)
        }
    }

    fun fromPlaybackException(
        exception: PlaybackException,
        backendUrl: String,
    ): PlaybackError = mapErrorCode(
        errorCode = exception.errorCode,
        errorCodeName = exception.errorCodeName,
        cause = exception.cause,
        backendUrl = backendUrl,
    )
}
