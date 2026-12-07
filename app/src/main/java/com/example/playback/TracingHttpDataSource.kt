package com.example.playback

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.example.data.local.CacheManager
import com.example.diagnostics.PlaybackTrace
import java.io.IOException

/**
 * Delegating [HttpDataSource] that emits structured [PlaybackTrace] HTTP telemetry for every
 * network request: requested byte range, HTTP status, Content-Range, Content-Length,
 * bytes delivered, elapsed time, and errors — always with redacted URLs.
 */
@OptIn(UnstableApi::class)
class TracingHttpDataSource(
    private val delegate: HttpDataSource,
    private val elapsedRealtimeMsProvider: () -> Long = { SystemClock.elapsedRealtime() },
) : HttpDataSource {

    class Factory(
        private val upstreamFactory: HttpDataSource.Factory,
    ) : HttpDataSource.Factory {
        override fun createDataSource(): HttpDataSource =
            TracingHttpDataSource(upstreamFactory.createDataSource())

        override fun setDefaultRequestProperties(defaultRequestProperties: MutableMap<String, String>): HttpDataSource.Factory {
            upstreamFactory.setDefaultRequestProperties(defaultRequestProperties)
            return this
        }
    }

    private var activeTrackId: String? = null
    private var activeUri: String? = null
    private var activeRangeRequested: String? = null
    private var openStartMs: Long = 0L
    private var bytesDelivered: Long = 0L
    private var lastStatusCode: Int? = null
    private var lastContentRange: String? = null
    private var lastContentLength: String? = null
    private var isOpen = false

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        openStartMs = safeNowMs()
        bytesDelivered = 0L
        activeTrackId = dataSpec.httpRequestHeaders[CacheManager.HEADER_CACHE_KEY] ?: dataSpec.key
        activeUri = dataSpec.uri.toString()
        activeRangeRequested = formatRangeRequested(dataSpec)
        lastStatusCode = null
        lastContentRange = null
        lastContentLength = null

        return try {
            val resolvedLength = delegate.open(dataSpec)
            isOpen = true
            val code = runCatching { delegate.responseCode }.getOrNull()?.takeIf { it > 0 }
            val headers = delegate.responseHeaders
            val contentRange = findHeaderIgnoreCase(headers, "Content-Range")
            val contentLength = findHeaderIgnoreCase(headers, "Content-Length")
                ?: resolvedLength.takeIf { it != C.LENGTH_UNSET.toLong() }?.toString()
            lastStatusCode = code
            lastContentRange = contentRange
            lastContentLength = contentLength
            PlaybackTrace.recordHttp(
                event = "http_open",
                trackId = activeTrackId,
                uri = activeUri,
                rangeRequested = activeRangeRequested,
                statusCode = code,
                contentRange = contentRange,
                contentLength = contentLength,
                bytesDelivered = 0L,
                elapsedMs = (safeNowMs() - openStartMs).coerceAtLeast(0L),
            )
            resolvedLength
        } catch (err: IOException) {
            val statusCode = (err as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            PlaybackTrace.recordHttp(
                event = "http_open_error",
                trackId = activeTrackId,
                uri = activeUri,
                rangeRequested = activeRangeRequested,
                statusCode = statusCode,
                bytesDelivered = 0L,
                elapsedMs = (safeNowMs() - openStartMs).coerceAtLeast(0L),
                error = "${err::class.simpleName}: ${err.message.orEmpty()}",
            )
            throw err
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        return try {
            val readCount = delegate.read(buffer, offset, length)
            if (readCount > 0) {
                bytesDelivered += readCount.toLong()
            } else if (readCount == C.RESULT_END_OF_INPUT) {
                PlaybackTrace.recordHttp(
                    event = "http_eof",
                    trackId = activeTrackId,
                    uri = activeUri,
                    rangeRequested = activeRangeRequested,
                    statusCode = lastStatusCode,
                    contentRange = lastContentRange,
                    contentLength = lastContentLength,
                    bytesDelivered = bytesDelivered,
                    elapsedMs = (safeNowMs() - openStartMs).coerceAtLeast(0L),
                )
            }
            readCount
        } catch (err: IOException) {
            PlaybackTrace.recordHttp(
                event = "http_read_error",
                trackId = activeTrackId,
                uri = activeUri,
                rangeRequested = activeRangeRequested,
                statusCode = lastStatusCode,
                contentRange = lastContentRange,
                contentLength = lastContentLength,
                bytesDelivered = bytesDelivered,
                elapsedMs = (safeNowMs() - openStartMs).coerceAtLeast(0L),
                error = "${err::class.simpleName}: ${err.message.orEmpty()}",
            )
            throw err
        }
    }

    override fun getUri(): Uri? = delegate.uri

    override fun getResponseCode(): Int = delegate.responseCode

    override fun getResponseHeaders(): MutableMap<String, MutableList<String>> = delegate.responseHeaders

    override fun setRequestProperty(name: String, value: String) {
        delegate.setRequestProperty(name, value)
    }

    override fun clearRequestProperty(name: String) {
        delegate.clearRequestProperty(name)
    }

    override fun clearAllRequestProperties() {
        delegate.clearAllRequestProperties()
    }

    override fun close() {
        val wasOpen = isOpen
        try {
            delegate.close()
        } finally {
            isOpen = false
            if (wasOpen) {
                PlaybackTrace.recordHttp(
                    event = "http_close",
                    trackId = activeTrackId,
                    uri = activeUri,
                    rangeRequested = activeRangeRequested,
                    statusCode = lastStatusCode,
                    contentRange = lastContentRange,
                    contentLength = lastContentLength,
                    bytesDelivered = bytesDelivered,
                    elapsedMs = (safeNowMs() - openStartMs).coerceAtLeast(0L),
                )
            }
            activeTrackId = null
            activeUri = null
            activeRangeRequested = null
            bytesDelivered = 0L
        }
    }

    private fun safeNowMs(): Long = runCatching { elapsedRealtimeMsProvider() }
        .getOrElse { System.currentTimeMillis() }

    companion object {
        internal fun formatRangeRequested(dataSpec: DataSpec): String {
            val explicitHeader = dataSpec.httpRequestHeaders.entries
                .firstOrNull { it.key.equals("Range", ignoreCase = true) }
                ?.value
            if (!explicitHeader.isNullOrBlank()) return explicitHeader
            val pos = dataSpec.position
            val len = dataSpec.length
            return when {
                pos == 0L && len == C.LENGTH_UNSET.toLong() -> "bytes=0-"
                len == C.LENGTH_UNSET.toLong() -> "bytes=$pos-"
                len > 0L -> "bytes=$pos-${pos + len - 1}"
                else -> "bytes=$pos-0"
            }
        }

        private fun findHeaderIgnoreCase(
            headers: Map<String, List<String>>,
            targetName: String,
        ): String? {
            return headers.entries
                .firstOrNull { it.key != null && it.key.equals(targetName, ignoreCase = true) }
                ?.value
                ?.firstOrNull()
        }
    }
}
