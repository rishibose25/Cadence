package com.example

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CacheManager
import com.example.data.remote.BackendClientFactory
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.diagnostics.PlaybackTrace
import com.example.diagnostics.PlaybackTraceCategory
import com.example.playback.AuthorizedPlaybackUriRegistry
import com.example.playback.AuthorizedStreamDescriptor
import com.example.playback.BackoffPolicy
import com.example.playback.MediaResolutionState
import com.example.playback.NetworkTransport
import com.example.playback.PrematureEndDecision
import com.example.playback.PrematureEndGuard
import com.example.playback.StreamDurationValidationResult
import com.example.playback.StreamDurationValidator
import com.example.playback.StreamResolver
import com.example.playback.TracingHttpDataSource
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(UnstableApi::class)
class PlaybackReliabilityRegressionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PlaybackTrace.clear()
        CadenceDiagnosticsLog.clear()
        AuthorizedPlaybackUriRegistry.clear()
        CacheManager.releaseAudioCache()
        CacheManager.clearAudioCache(context)
    }

    @After
    fun tearDown() {
        AuthorizedPlaybackUriRegistry.clear()
        CacheManager.releaseAudioCache()
        CacheManager.clearAudioCache(context)
    }

    @Test
    fun durationValidationRejectsPreviewAndTruncatedByteLengths() {
        // 30s preview for a 210s track (< 90%) must be rejected as PreviewOnly
        val previewResult = StreamDurationValidator.validate(
            metadataDurationMs = 210_000L,
            streamDurationMs = 30_000L,
        )
        assertTrue(previewResult is StreamDurationValidationResult.PreviewOnly)

        // Content-length implying ~30s at 128 kbps (~480 KB) for a 210s track must be rejected
        val truncatedResult = StreamDurationValidator.validate(
            metadataDurationMs = 210_000L,
            streamDurationMs = null,
            contentLengthBytes = 480_000L,
            bitrateKbps = 128,
        )
        assertTrue(truncatedResult is StreamDurationValidationResult.TruncatedContentLength)

        // Full-length stream (>= 90%, e.g. 195s / 210s = 92.8%) passes
        val validResult = StreamDurationValidator.validate(
            metadataDurationMs = 210_000L,
            streamDurationMs = 195_000L,
        )
        assertEquals(StreamDurationValidationResult.Valid, validResult)

        // End-to-end StreamResolver refuses to return Ready for a 30s preview descriptor
        AuthorizedPlaybackUriRegistry.register(
            AuthorizedStreamDescriptor(
                trackId = "rss_ep:preview_only_1",
                playbackUri = "https://feeds.example.org/episodes/teaser30s.mp3",
                qualityLabel = "Podcast · MP3",
                codec = "mp3",
                mimeType = "audio/mpeg",
                bitrateKbps = 128,
                durationSeconds = 30,
            ),
        )
        val resolver = StreamResolver(
            context = context,
            transportProvider = { NetworkTransport.WIFI_UNMETERED },
        )
        val state = runBlocking {
            resolver.resolveTyped(
                trackId = "rss_ep:preview_only_1",
                forceRefresh = true,
                metadataDurationMs = 240_000L,
                excludedResolvers = setOf(StreamResolver.RESOLVER_BACKEND),
            )
        }
        assertTrue("Expected PreviewOnly state, got $state", state is MediaResolutionState.PreviewOnly)
        val previewState = state as MediaResolutionState.PreviewOnly
        assertEquals(30_000L, previewState.reportedDurationMs)
        assertEquals(240_000L, previewState.metadataDurationMs)
    }

    @Test
    fun prematureEndGuardRetriesThreeTimesWithBackoffThenFallsBackThenErrors() {
        var fakeClockMs = 10_000L
        val guard = PrematureEndGuard(
            backoffPolicy = BackoffPolicy(
                initialDelayMs = 500L,
                multiplier = 2.5,
                maxDelayMs = 8_000L,
                maxAttempts = 3,
            ),
            nowMsProvider = { fakeClockMs },
        )

        val d1 = guard.evaluateEndedOrStopped(
            trackId = "rss_ep:full_1",
            positionMs = 30_100L,
            knownDurationMs = 210_000L,
            hasFallbackResolver = true,
        )
        assertTrue(d1 is PrematureEndDecision.RetrySameResolver)
        d1 as PrematureEndDecision.RetrySameResolver
        assertEquals(1, d1.attemptNumber)
        assertEquals(30_100L, d1.resumePositionMs)
        assertEquals(500L, d1.delayMs)
        assertTrue(d1.clearCacheEntry)

        // Minor 1s progress after retry must NOT reset retry count (prevents infinite 30s loop)
        guard.onPlaybackProgress("rss_ep:full_1", 31_100L)

        val d2 = guard.evaluateEndedOrStopped(
            trackId = "rss_ep:full_1",
            positionMs = 31_100L,
            knownDurationMs = 210_000L,
            hasFallbackResolver = true,
        )
        assertTrue(d2 is PrematureEndDecision.RetrySameResolver)
        d2 as PrematureEndDecision.RetrySameResolver
        assertEquals(2, d2.attemptNumber)
        assertEquals(1_250L, d2.delayMs)

        val d3 = guard.evaluateEndedOrStopped(
            trackId = "rss_ep:full_1",
            positionMs = 31_200L,
            knownDurationMs = 210_000L,
            hasFallbackResolver = true,
        )
        assertTrue(d3 is PrematureEndDecision.RetrySameResolver)
        d3 as PrematureEndDecision.RetrySameResolver
        assertEquals(3, d3.attemptNumber)
        assertEquals(3_125L, d3.delayMs)

        // Attempt 4 triggers fallback to the next resolver
        val d4 = guard.evaluateEndedOrStopped(
            trackId = "rss_ep:full_1",
            positionMs = 31_200L,
            knownDurationMs = 210_000L,
            hasFallbackResolver = true,
        )
        assertTrue(d4 is PrematureEndDecision.FallbackNextResolver)

        // If fallback also ends prematurely, give up with typed PrematureEnd error
        val d5 = guard.evaluateEndedOrStopped(
            trackId = "rss_ep:full_1",
            positionMs = 31_200L,
            knownDurationMs = 210_000L,
            hasFallbackResolver = true,
        )
        assertTrue(d5 is PrematureEndDecision.GiveUpWithError)
        d5 as PrematureEndDecision.GiveUpWithError
        assertEquals(3, d5.attemptsUsed)
        assertEquals(210_000L, d5.knownDurationMs)
    }

    @Test
    fun prematureEndGuardResetsAfterRealProgressAndIgnoresNormalOrUserEnd() {
        var fakeClockMs = 50_000L
        val guard = PrematureEndGuard(nowMsProvider = { fakeClockMs })

        // Ending within 3s of true duration is NormalEnd
        assertEquals(
            PrematureEndDecision.NormalEnd,
            guard.evaluateEndedOrStopped("rss_ep:2", positionMs = 207_500L, knownDurationMs = 210_000L),
        )

        // User-initiated action suppresses PrematureEnd during suppression window
        guard.onUserAction()
        assertEquals(
            PrematureEndDecision.NormalEnd,
            guard.evaluateEndedOrStopped("rss_ep:2", positionMs = 30_000L, knownDurationMs = 210_000L),
        )

        // After suppression window passes, premature end triggers retry #1,
        // and advancing >= 5s past resume position resets attemptsUsed to 0.
        fakeClockMs += 5_000L
        val retry1 = guard.evaluateEndedOrStopped("rss_ep:2", positionMs = 30_000L, knownDurationMs = 210_000L)
        assertTrue(retry1 is PrematureEndDecision.RetrySameResolver)
        assertEquals(1, guard.currentAttemptsFor("rss_ep:2"))

        guard.onPlaybackProgress("rss_ep:2", 36_000L)
        assertEquals(0, guard.currentAttemptsFor("rss_ep:2"))
    }

    @Test
    fun cacheIntegrityDetectsAndEvictsPartialOrGappedEntriesAndCommitsCompleteEntries() {
        // Pure contiguous span coverage unit check: gap at [4096..8192) is NOT complete
        val gappedCoverage = CacheManager.computeContiguousCoverageFromZero(
            listOf(0L to 4096L, 8192L to 8192L),
        )
        assertEquals(4096L, gappedCoverage)
        val contiguousCoverage = CacheManager.computeContiguousCoverageFromZero(
            listOf(4096L to 4096L, 0L to 4096L, 8192L to 8192L),
        )
        assertEquals(16384L, contiguousCoverage)

        // Real Media3 SimpleCache integrity test backed by local fake HTTP Range server
        val totalBytes = 16_384
        val fullPayload = ByteArray(totalBytes) { ((it * 31) and 0xFF).toByte() }
        val dropAfterBytes = AtomicInteger(4_096) // First request truncates at 4 KiB
        val server = LocalFakeRangeAudioServer(
            totalLength = totalBytes.toLong(),
            byteAt = { idx -> fullPayload[idx.toInt()] },
            dropAfterBytesProvider = { dropAfterBytes.get() },
        )
        server.start()
        try {
            val httpFactory = TracingHttpDataSource.Factory(
                OkHttpDataSource.Factory(BackendClientFactory.createStreamingOkHttpClient()),
            )
            val cacheFactory = CacheManager.buildAudioCacheDataSourceFactory(
                context = context,
                upstreamFactory = httpFactory,
                maxSizeMb = 128,
            )
            val cacheKey = "licensed:cache_integrity_1"
            val spec = DataSpec.Builder()
                .setUri(Uri.parse("${server.baseUrl}/audio/track.bin"))
                .setHttpRequestHeaders(mapOf(CacheManager.HEADER_CACHE_KEY to cacheKey))
                .build()

            // Pass 1: Upstream drops after 4096 bytes -> cache must be detected as partial & evicted
            val ds1 = cacheFactory.createDataSource()
            try {
                ds1.open(spec)
                val buf = ByteArray(1024)
                while (ds1.read(buf, 0, buf.size) != C.RESULT_END_OF_INPUT) {
                    // read until premature drop/EOF
                }
            } catch (_: IOException) {
                // Expected abrupt drop
            } finally {
                runCatching { ds1.close() }
            }

            val partialSnap = CacheManager.inspectCacheEntry(cacheKey)
            assertFalse("Truncated 4 KiB entry must never be marked complete", partialSnap.complete)
            if (partialSnap.spanCount > 0) {
                assertTrue(partialSnap.isPartialOrCorrupt)
                assertTrue(CacheManager.evictIfIncomplete(cacheKey, trackId = cacheKey))
                assertEquals(0, CacheManager.inspectCacheEntry(cacheKey).spanCount)
            }

            // Pass 2: Full transfer succeeds -> cache entry is verified complete & committed
            dropAfterBytes.set(-1)
            val ds2 = cacheFactory.createDataSource()
            val downloaded = ByteArrayOutputStream()
            try {
                ds2.open(spec)
                val buf = ByteArray(2048)
                while (true) {
                    val n = ds2.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    downloaded.write(buf, 0, n)
                }
            } finally {
                ds2.close()
            }
            assertArrayEquals(fullPayload, downloaded.toByteArray())
            val committed = CacheManager.commitOrEvictOnEof(cacheKey, trackId = cacheKey)
            assertTrue("Full contiguous cache entry must be marked complete", committed.complete)
            assertEquals(totalBytes.toLong(), committed.contiguousBytesFromZero)
            assertTrue(CacheManager.isEntryVerifiedComplete(cacheKey))

            // Pass 3: Explicit "Clear cache & retry" eviction removes the resource cleanly
            assertTrue(CacheManager.evictResource(cacheKey, trackId = cacheKey, reason = "user_clear_cache_and_retry"))
            assertEquals(0, CacheManager.inspectCacheEntry(cacheKey).spanCount)
            assertFalse(CacheManager.isEntryVerifiedComplete(cacheKey))
        } finally {
            server.stop()
        }
    }

    @Test
    fun threeHourSyntheticPodcastStreamSupportsSeekingNearEndWithoutRestartingFromZero() {
        // 3 hours = 10,800 seconds at 8 kHz 8-bit mono PCM WAV = 44-byte header + 86,400,000 audio bytes
        val durationSeconds = 10_800
        val sampleRate = 8_000
        val dataBytes = durationSeconds * sampleRate
        val totalSize = 44L + dataBytes.toLong()
        val wavHeader = buildMono8BitWavHeader(sampleRate = sampleRate, dataBytes = dataBytes)

        fun syntheticByteAt(offset: Long): Byte {
            return if (offset < 44L) {
                wavHeader[offset.toInt()]
            } else {
                val sampleIdx = offset - 44L
                ((sampleIdx * 7L + 13L) and 0xFFL).toByte()
            }
        }

        val server = LocalFakeRangeAudioServer(
            totalLength = totalSize,
            byteAt = ::syntheticByteAt,
        )
        server.start()
        try {
            val tracedFactory = TracingHttpDataSource.Factory(
                OkHttpDataSource.Factory(BackendClientFactory.createStreamingOkHttpClient()),
            )
            val ds = tracedFactory.createDataSource()
            val trackId = "rss_ep:three_hour_podcast"
            val url = Uri.parse("${server.baseUrl}/podcast/3h_episode.wav")

            // 1. Read WAV header at offset 0 (44 bytes)
            val headerSpec = DataSpec.Builder()
                .setUri(url)
                .setPosition(0L)
                .setLength(44L)
                .setHttpRequestHeaders(mapOf(CacheManager.HEADER_CACHE_KEY to trackId))
                .build()
            ds.open(headerSpec)
            val actualHeader = readExact(ds, 44)
            ds.close()
            assertArrayEquals(wavHeader, actualHeader)

            // 2. Seek directly to 02:58:30 (10,710s into the 3-hour episode) and read 2 seconds (16,000 bytes)
            val seekOffset = 44L + (10_710L * sampleRate.toLong())
            val readLen = 16_000
            val seekSpec = DataSpec.Builder()
                .setUri(url)
                .setPosition(seekOffset)
                .setLength(readLen.toLong())
                .setHttpRequestHeaders(mapOf(CacheManager.HEADER_CACHE_KEY to trackId))
                .build()
            ds.open(seekSpec)
            val actualTail = readExact(ds, readLen)
            ds.close()

            val expectedTail = ByteArray(readLen) { idx -> syntheticByteAt(seekOffset + idx) }
            assertArrayEquals(expectedTail, actualTail)

            // Verify server served the tail directly via Range without restarting from byte 0
            assertEquals(2, server.recordedRanges.size)
            assertEquals("bytes=0-43", server.recordedRanges[0])
            assertEquals("bytes=$seekOffset-${seekOffset + readLen - 1}", server.recordedRanges[1])

            // Verify PlaybackTrace recorded the 206 tail range request
            val openEvents = PlaybackTrace.snapshot().filter {
                it.category == PlaybackTraceCategory.HTTP && it.event == "http_open"
            }
            assertEquals(2, openEvents.size)
            assertEquals("206", openEvents[1].fields["status"])
            assertEquals("bytes=$seekOffset-${seekOffset + readLen - 1}", openEvents[1].fields["range_requested"])

            // Verify 3-hour duration passes validation and PrematureEndGuard catches mid-episode stop
            assertEquals(
                StreamDurationValidationResult.Valid,
                StreamDurationValidator.validate(
                    metadataDurationMs = durationSeconds * 1_000L,
                    streamDurationMs = durationSeconds * 1_000L,
                ),
            )
            val midStopDecision = PrematureEndGuard().evaluateEndedOrStopped(
                trackId = trackId,
                positionMs = 5_400_000L, // 01:30:00
                knownDurationMs = durationSeconds * 1_000L,
            )
            assertTrue(midStopDecision is PrematureEndDecision.RetrySameResolver)
            assertEquals(5_400_000L, (midStopDecision as PrematureEndDecision.RetrySameResolver).resumePositionMs)
        } finally {
            server.stop()
        }
    }

    private fun readExact(ds: androidx.media3.datasource.DataSource, count: Int): ByteArray {
        val out = ByteArrayOutputStream(count)
        val buf = ByteArray(4096)
        while (out.size() < count) {
            val n = ds.read(buf, 0, minOf(buf.size, count - out.size()))
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun buildMono8BitWavHeader(sampleRate: Int, dataBytes: Int): ByteArray =
        ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(sampleRate)
            putInt(sampleRate) // byte rate (8-bit mono)
            putShort(1) // block align
            putShort(8) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()

    /**
     * Deterministic localhost HTTP/1.1 Range server for regression tests (zero external network).
     * Supports HEAD, GET, 206 Partial Content, 416 Range Not Satisfiable, and simulated drops.
     */
    private class LocalFakeRangeAudioServer(
        private val totalLength: Long,
        private val byteAt: (Long) -> Byte,
        private val dropAfterBytesProvider: () -> Int = { -1 },
    ) {
        private val running = AtomicBoolean(false)
        private val executor = Executors.newCachedThreadPool()
        private lateinit var serverSocket: ServerSocket
        val recordedRanges = CopyOnWriteArrayList<String>()

        val baseUrl: String
            get() = "http://127.0.0.1:${serverSocket.localPort}"

        fun start() {
            serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            running.set(true)
            executor.submit {
                while (running.get()) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: IOException) {
                        break
                    }
                    executor.submit { handleClient(client) }
                }
            }
        }

        fun stop() {
            running.set(false)
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }

        private fun handleClient(socket: java.net.Socket) {
            socket.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val name = line.substring(0, idx).trim()
                        val value = line.substring(idx + 1).trim()
                        if (name.equals("Range", ignoreCase = true)) {
                            rangeHeader = value
                        }
                    }
                }
                if (rangeHeader != null) {
                    recordedRanges.add(rangeHeader)
                }

                val out = sock.getOutputStream()
                var start = 0L
                var end = totalLength - 1L
                var statusLine = "HTTP/1.1 200 OK"
                var contentRange: String? = null

                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val spec = rangeHeader.removePrefix("bytes=").split('-')
                    val parsedStart = spec.getOrNull(0)?.toLongOrNull() ?: 0L
                    val parsedEnd = spec.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toLongOrNull()
                        ?: (totalLength - 1L)
                    if (parsedStart >= totalLength || parsedEnd < parsedStart) {
                        val resp416 = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                            "Content-Range: bytes */$totalLength\r\n" +
                            "Content-Length: 0\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(resp416.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        return
                    }
                    start = parsedStart
                    end = minOf(parsedEnd, totalLength - 1L)
                    statusLine = "HTTP/1.1 206 Partial Content"
                    contentRange = "bytes $start-$end/$totalLength"
                }

                val contentLength = (end - start) + 1L
                val headers = buildString {
                    append(statusLine).append("\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Type: audio/wav\r\n")
                    append("Content-Length: ").append(contentLength).append("\r\n")
                    if (contentRange != null) {
                        append("Content-Range: ").append(contentRange).append("\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.US_ASCII))
                out.flush()

                if (method == "HEAD") return

                val dropLimit = dropAfterBytesProvider()
                val buf = ByteArray(4096)
                var cursor = start
                var written = 0L
                while (cursor <= end) {
                    val maxRemaining = (end - cursor) + 1L
                    var toWrite = minOf(buf.size.toLong(), maxRemaining).toInt()
                    if (dropLimit >= 0) {
                        val allowedLeft = dropLimit - written.toInt()
                        if (allowedLeft <= 0) {
                            // Simulate abrupt mid-stream truncation / socket drop
                            break
                        }
                        toWrite = minOf(toWrite, allowedLeft)
                    }
                    for (i in 0 until toWrite) {
                        buf[i] = byteAt(cursor + i)
                    }
                    out.write(buf, 0, toWrite)
                    cursor += toWrite
                    written += toWrite
                }
                out.flush()
            }
        }
    }
}
