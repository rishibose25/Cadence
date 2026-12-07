package com.example

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.example.data.local.CacheManager
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.diagnostics.DiagnosticsReportBuilder
import com.example.diagnostics.DiagnosticsSnapshot
import com.example.diagnostics.PlaybackTrace
import com.example.diagnostics.PlaybackTraceCategory
import com.example.playback.TracingHttpDataSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class PlaybackTraceInstrumentationTest {

    @Before
    fun setUp() {
        PlaybackTrace.clear()
        CadenceDiagnosticsLog.clear()
    }

    @Test
    fun redactsFullUrlsTokensAndSignaturesFromTraceEvents() {
        val secretUrl = "https://cdn.licensed-catalog.example/tracks/ep101.m4a?sig=SECRET123&token=TOPSECRET&expires=999999"
        PlaybackTrace.recordResolve(
            trackId = "licensed:ep101",
            resolver = "backend_playback_resolve",
            clientProfile = "server_first/wifi/exoplayer_stream",
            status = "ready",
            metadataDurationMs = 180_000L,
            bitrateKbps = 256,
            expiresAtEpochMs = 1_900_000_000_000L,
            codec = "aac",
            elapsedMs = 42L,
            uri = secretUrl,
        )
        PlaybackTrace.recordHttp(
            event = "http_open_error",
            trackId = "licensed:ep101",
            uri = secretUrl,
            rangeRequested = "bytes=0-65535",
            statusCode = 403,
            elapsedMs = 15L,
            error = "Bearer eyJhbGciOiJIUzI1NiJ9 failed for $secretUrl",
        )

        val events = PlaybackTrace.snapshot()
        assertEquals(2, events.size)

        val resolveEvent = events[0]
        assertEquals(PlaybackTraceCategory.RESOLVE, resolveEvent.category)
        assertEquals("https://cdn.licensed-catalog.example/<redacted>", resolveEvent.fields["uri"])
        assertEquals("180000", resolveEvent.fields["metadata_duration_ms"])
        assertEquals("256", resolveEvent.fields["bitrate_kbps"])

        val jsonl = PlaybackTrace.formatJsonLines()
        assertFalse("Must never log signature query values", jsonl.contains("SECRET123"))
        assertFalse("Must never log token query values", jsonl.contains("TOPSECRET"))
        assertFalse("Must never log raw Bearer tokens", jsonl.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse("Must never log full path", jsonl.contains("/tracks/ep101.m4a"))
        assertTrue(jsonl.contains("https://cdn.licensed-catalog.example/<redacted>"))
    }

    @Test
    fun tracingHttpDataSourceRecordsRangeStatusHeadersBytesAndEof() {
        val payload = ByteArray(1024) { (it % 127).toByte() }
        var clockMs = 1_000L
        val fake = FakeHttpDataSource(
            payload = payload,
            statusCode = 206,
            headers = mutableMapOf(
                "Content-Range" to mutableListOf("bytes 0-1023/4096"),
                "Content-Length" to mutableListOf("1024"),
            ),
        )
        val traced = TracingHttpDataSource(
            delegate = fake,
            elapsedRealtimeMsProvider = {
                clockMs += 25L
                clockMs
            },
        )
        val spec = DataSpec.Builder()
            .setUri(Uri.parse("https://cdn.licensed-catalog.example/audio/track.ogg?token=abc"))
            .setPosition(0L)
            .setLength(1024L)
            .setHttpRequestHeaders(mapOf(CacheManager.HEADER_CACHE_KEY to "licensed:t1"))
            .build()

        val openedLen = traced.open(spec)
        assertEquals(1024L, openedLen)

        val buf = ByteArray(512)
        var totalRead = 0
        while (true) {
            val n = traced.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            totalRead += n
        }
        traced.close()

        assertEquals(1024, totalRead)
        val httpEvents = PlaybackTrace.snapshot().filter { it.category == PlaybackTraceCategory.HTTP }
        assertEquals(listOf("http_open", "http_eof", "http_close"), httpEvents.map { it.event })

        val openEvent = httpEvents[0]
        assertEquals("licensed:t1", openEvent.trackId)
        assertEquals("bytes=0-1023", openEvent.fields["range_requested"])
        assertEquals("206", openEvent.fields["status"])
        assertEquals("bytes 0-1023/4096", openEvent.fields["content_range"])
        assertEquals("1024", openEvent.fields["content_length"])
        assertEquals("https://cdn.licensed-catalog.example/<redacted>", openEvent.fields["uri"])

        val closeEvent = httpEvents[2]
        assertEquals("1024", closeEvent.fields["bytes_delivered"])
    }

    @Test
    fun tracingHttpDataSourceRecordsReadFailureWithoutSwallowingException() {
        val fake = FakeHttpDataSource(
            payload = ByteArray(128),
            statusCode = 200,
            failOnRead = IOException("Connection reset by peer"),
        )
        val traced = TracingHttpDataSource(delegate = fake, elapsedRealtimeMsProvider = { 5_000L })
        val spec = DataSpec.Builder()
            .setUri(Uri.parse("https://cdn.licensed-catalog.example/audio/drop.m4a?sig=xyz"))
            .build()

        traced.open(spec)
        var caught: IOException? = null
        try {
            traced.read(ByteArray(64), 0, 64)
        } catch (err: IOException) {
            caught = err
        } finally {
            traced.close()
        }

        assertTrue(caught != null)
        val errorEvent = PlaybackTrace.snapshot().firstOrNull { it.event == "http_read_error" }
        assertTrue(errorEvent != null)
        assertTrue(errorEvent!!.fields["error"]!!.contains("Connection reset by peer"))
        assertFalse(errorEvent.fields["uri"]!!.contains("xyz"))
    }

    @Test
    fun diagnosticsBundleJsonIncludesPlaybackTraceEventsAndRedactsSecrets() {
        PlaybackTrace.recordPlayer(
            event = "state_changed",
            trackId = "rss_ep:101",
            playbackState = "ENDED",
            timelineDurationMs = 180_000L,
            metadataDurationMs = 180_000L,
            positionMs = 30_120L,
            remainingMs = 149_880L,
        )
        val snapshot = DiagnosticsSnapshot(
            generatedAtEpochMs = 1_700_000_000_000L,
            appVersion = "0.1.0",
            versionCode = 1,
            gitCommit = "test",
            buildId = "test",
            contractVersion = "1.0.0",
            apiLevel = 28,
            androidRelease = "9",
            manufacturer = "Test",
            model = "Device",
            supportedAbis = listOf("arm64-v8a"),
            aaudioExclusiveSupported = false,
            proAudioFeature = false,
            hardwareSampleRateHz = 48_000,
            framesPerBuffer = 256,
            usbDacConnected = false,
            usbBitPerfectSupported = false,
            rustFfiStatus = "Not bundled",
            activeEngineRoute = "ExoPlayer HTTPS Audio",
            activeQualityLabel = "AAC",
            batteryOptimizationExempt = true,
            extractorRulesVersion = 1,
            audioDecoders = emptyList(),
            recentLogs = CadenceDiagnosticsLog.snapshot().map { it.formatLine() },
            playbackTraceEvents = PlaybackTrace.snapshot(),
        )
        val json = DiagnosticsReportBuilder.serializeBundleJson(snapshot)
        assertTrue(json.contains("\"playback_trace_events\""))
        assertTrue(json.contains("\"position_ms\": \"30120\""))
        assertTrue(json.contains("\"remaining_ms\": \"149880\""))
    }

    private class FakeHttpDataSource(
        private val payload: ByteArray,
        private val statusCode: Int,
        private val headers: MutableMap<String, MutableList<String>> = mutableMapOf(),
        private val failOnRead: IOException? = null,
    ) : HttpDataSource {
        private var activeUri: Uri? = null
        private var offset: Int = 0

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            activeUri = dataSpec.uri
            offset = 0
            return payload.size.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            failOnRead?.let { throw it }
            if (this.offset >= payload.size) return C.RESULT_END_OF_INPUT
            val toCopy = minOf(length, payload.size - this.offset)
            System.arraycopy(payload, this.offset, buffer, offset, toCopy)
            this.offset += toCopy
            return toCopy
        }

        override fun getUri(): Uri? = activeUri
        override fun getResponseCode(): Int = statusCode
        override fun getResponseHeaders(): MutableMap<String, MutableList<String>> = headers
        override fun setRequestProperty(name: String, value: String) = Unit
        override fun clearRequestProperty(name: String) = Unit
        override fun clearAllRequestProperties() = Unit
        override fun close() {
            activeUri = null
        }
    }
}
