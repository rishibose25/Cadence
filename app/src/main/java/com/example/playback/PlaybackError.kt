package com.example.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

sealed interface PlaybackError {
    val userMessage: String
    val canRetry: Boolean

    data class StreamExpired(
        override val userMessage: String = "Stream URL expired and could not be refreshed.",
        override val canRetry: Boolean = true,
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

    data class UnsupportedAudioFormat(
        override val userMessage: String = "Audio format is unsupported on this device.",
        override val canRetry: Boolean = false,
    ) : PlaybackError

    data class UnknownPlaybackFailure(
        val codeName: String,
        override val userMessage: String = "Playback failed ($codeName).",
        override val canRetry: Boolean = true,
    ) : PlaybackError
}

object PlaybackErrorMapper {
    fun isRecoverableStatusCode(code: Int): Boolean = code == 403 || code == 410

    fun isRecoverableCause(errorCode: Int, cause: Throwable?): Boolean {
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            return isRecoverableStatusCode(cause.responseCode)
        }
        return errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
            (cause?.message?.contains("403") == true || cause?.message?.contains("410") == true)
    }

    fun isRecoverableHttpExpiry(exception: PlaybackException): Boolean =
        isRecoverableCause(exception.errorCode, exception.cause)

    fun mapErrorCode(
        errorCode: Int,
        errorCodeName: String,
        cause: Throwable?,
        backendUrl: String,
    ): PlaybackError {
        if (isRecoverableCause(errorCode, cause)) {
            return PlaybackError.StreamExpired(
                userMessage = "Stream authorization expired (HTTP 403) after re-resolution retries.",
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
        return when (errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            -> PlaybackError.NetworkUnavailable()

            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            -> PlaybackError.SourceNeedsUpdate(
                detail = cause?.message ?: errorCodeName,
            )

            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            -> PlaybackError.UnsupportedAudioFormat()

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
