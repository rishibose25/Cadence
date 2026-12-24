package com.example.diagnostics

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque

@Serializable
enum class PlaybackTraceCategory {
    RESOLVE,
    HTTP,
    EXOPLAYER,
    CACHE,
    SERVICE,
    SERVER,
}

@Serializable
data class PlaybackTraceEvent(
    @SerialName("ts_iso")
    val timestampIso: String,
    @SerialName("elapsed_ms")
    val elapsedMs: Long? = null,
    val category: PlaybackTraceCategory,
    val event: String,
    @SerialName("track_id")
    val trackId: String? = null,
    val fields: Map<String, String> = emptyMap(),
) {
    fun formatCompactLine(): String {
        val parts = buildList {
            add(timestampIso)
            add("[${category.name}]")
            add(event)
            if (!trackId.isNullOrBlank()) add("track=$trackId")
            if (elapsedMs != null) add("elapsed_ms=$elapsedMs")
            fields.entries.sortedBy { it.key }.forEach { (k, v) ->
                add("$k=$v")
            }
        }
        return parts.joinToString(" ")
    }
}

/**
 * Structured, privacy-safe playback trace logger for Track A1 diagnostics.
 *
 * Guarantees:
 * - Never logs full stream URLs, query parameters, signatures, cookies, or Bearer/API tokens.
 * - Redacts every URL to `scheme://host/<redacted>` (or `scheme://<redacted>`).
 * - Keeps an in-memory ring buffer exported via DiagnosticsReportBuilder and a bounded JSONL file.
 */
object PlaybackTrace {
    private const val TAG = "PlaybackTrace"
    private const val MAX_MEMORY_EVENTS = 500
    private const val MAX_FILE_BYTES = 512 * 1024L
    private const val TRACE_DIR_NAME = "diagnostics"
    private const val TRACE_FILE_NAME = "playback_trace.jsonl"

    private val lock = Any()
    private val events = ArrayDeque<PlaybackTraceEvent>(MAX_MEMORY_EVENTS)
    private var traceFile: File? = null

    private val isoFormatter: DateTimeFormatter =
        DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)

    private val json = Json {
        encodeDefaults = false
    }

    fun init(context: Context) {
        synchronized(lock) {
            if (traceFile == null) {
                val dir = File(context.applicationContext.filesDir, TRACE_DIR_NAME)
                if (!dir.exists()) {
                    dir.mkdirs()
                }
                traceFile = File(dir, TRACE_FILE_NAME)
            }
        }
    }

    /**
     * Redacts any URL or URI down to scheme and host only, stripping paths, queries,
     * fragments, embedded credentials, and signatures.
     */
    fun redactUri(rawUri: String?): String {
        val trimmed = rawUri?.trim().orEmpty()
        if (trimmed.isEmpty()) return "none"
        return runCatching {
            val parsed = Uri.parse(trimmed)
            val scheme = parsed.scheme?.lowercase()?.takeIf { it.isNotBlank() }
            val host = parsed.host?.lowercase()?.takeIf { it.isNotBlank() }
            when {
                scheme == "cadence" -> "cadence://stream/<redacted>"
                scheme == "file" -> "file://<local_redacted>"
                scheme == "content" -> "content://${host ?: "local"}/<redacted>"
                scheme != null && host != null -> "$scheme://$host/<redacted>"
                scheme != null -> "$scheme://<redacted>"
                else -> "<redacted_uri>"
            }
        }.getOrElse {
            // Fallback for pure JVM unit tests where android.net.Uri may be unmocked.
            redactUriFallback(trimmed)
        }
    }

    internal fun redactUriFallback(rawUri: String): String {
        val trimmed = rawUri.trim()
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx <= 0) return "<redacted_uri>"
        val scheme = trimmed.substring(0, schemeIdx).lowercase()
        val afterScheme = trimmed.substring(schemeIdx + 3)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        val host = hostPort.substringBefore(':').lowercase()
        return when {
            scheme == "cadence" -> "cadence://stream/<redacted>"
            scheme == "file" -> "file://<local_redacted>"
            scheme == "content" -> "content://${host.ifBlank { "local" }}/<redacted>"
            host.isNotBlank() -> "$scheme://$host/<redacted>"
            else -> "$scheme://<redacted>"
        }
    }

    fun sanitizeValue(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("file://", ignoreCase = true) ||
            trimmed.startsWith("content://", ignoreCase = true)
        ) {
            return redactUri(trimmed)
        }
        val withoutInlineUrls = INLINE_URL_REGEX.replace(trimmed) { match ->
            redactUri(match.value)
        }
        return CadenceDiagnosticsLog.redactSensitive(withoutInlineUrls)
    }

    fun record(
        category: PlaybackTraceCategory,
        event: String,
        trackId: String? = null,
        elapsedMs: Long? = null,
        fields: Map<String, String> = emptyMap(),
        level: TraceLevel = TraceLevel.INFO,
    ): PlaybackTraceEvent {
        val sanitizedFields = linkedMapOf<String, String>()
        fields.forEach { (key, value) ->
            sanitizedFields[key] = sanitizeValue(value)
        }
        val entry = PlaybackTraceEvent(
            timestampIso = isoFormatter.format(Instant.now()),
            elapsedMs = elapsedMs,
            category = category,
            event = event.trim().ifBlank { "event" },
            trackId = trackId?.let(::sanitizeValue),
            fields = sanitizedFields,
        )
        val jsonLine = runCatching { json.encodeToString(entry) }.getOrElse { entry.formatCompactLine() }
        synchronized(lock) {
            if (events.size >= MAX_MEMORY_EVENTS) {
                events.removeFirst()
            }
            events.addLast(entry)
            appendToFileLocked(jsonLine)
        }
        CadenceDiagnosticsLog.record(
            level = level,
            component = "PlaybackTrace/${category.name}",
            message = entry.formatCompactLine(),
        )
        runCatching {
            when (level) {
                TraceLevel.ERROR -> Log.e(TAG, jsonLine)
                TraceLevel.WARN -> Log.w(TAG, jsonLine)
                TraceLevel.INFO -> Log.i(TAG, jsonLine)
            }
        }
        return entry
    }

    fun recordResolve(
        trackId: String,
        resolver: String,
        clientProfile: String,
        status: String,
        metadataDurationMs: Long? = null,
        streamDurationMs: Long? = null,
        contentLengthBytes: Long? = null,
        bitrateKbps: Int? = null,
        expiresAtEpochMs: Long? = null,
        codec: String? = null,
        elapsedMs: Long? = null,
        errorCode: String? = null,
        uri: String? = null,
    ) {
        val map = linkedMapOf(
            "resolver" to resolver,
            "client_profile" to clientProfile,
            "status" to status,
        )
        metadataDurationMs?.let { map["metadata_duration_ms"] = it.toString() }
        streamDurationMs?.let { map["stream_duration_ms"] = it.toString() }
        contentLengthBytes?.let { map["content_length_bytes"] = it.toString() }
        bitrateKbps?.let { map["bitrate_kbps"] = it.toString() }
        expiresAtEpochMs?.let { map["expires_at_epoch_ms"] = it.toString() }
        codec?.takeIf { it.isNotBlank() }?.let { map["codec"] = it }
        errorCode?.takeIf { it.isNotBlank() }?.let { map["error_code"] = it }
        uri?.takeIf { it.isNotBlank() }?.let { map["uri"] = redactUri(it) }
        val level = if (status == "ready" || status == "cache_hit") TraceLevel.INFO else TraceLevel.WARN
        record(
            category = PlaybackTraceCategory.RESOLVE,
            event = "resolve_$status",
            trackId = trackId,
            elapsedMs = elapsedMs,
            fields = map,
            level = level,
        )
    }

    fun recordHttp(
        event: String,
        trackId: String?,
        uri: String?,
        rangeRequested: String?,
        statusCode: Int? = null,
        contentRange: String? = null,
        contentLength: String? = null,
        bytesDelivered: Long? = null,
        elapsedMs: Long? = null,
        error: String? = null,
    ) {
        val map = linkedMapOf(
            "uri" to redactUri(uri),
            "range_requested" to (rangeRequested ?: "none"),
        )
        statusCode?.let { map["status"] = it.toString() }
        contentRange?.takeIf { it.isNotBlank() }?.let { map["content_range"] = it }
        contentLength?.takeIf { it.isNotBlank() }?.let { map["content_length"] = it }
        bytesDelivered?.let { map["bytes_delivered"] = it.toString() }
        error?.takeIf { it.isNotBlank() }?.let { map["error"] = it }
        val level = when {
            !error.isNullOrBlank() -> TraceLevel.ERROR
            statusCode != null && statusCode >= 400 -> TraceLevel.WARN
            else -> TraceLevel.INFO
        }
        record(
            category = PlaybackTraceCategory.HTTP,
            event = event,
            trackId = trackId,
            elapsedMs = elapsedMs,
            fields = map,
            level = level,
        )
    }

    fun recordPlayer(
        event: String,
        trackId: String?,
        playbackState: String? = null,
        timelineDurationMs: Long? = null,
        metadataDurationMs: Long? = null,
        positionMs: Long? = null,
        remainingMs: Long? = null,
        discontinuityReason: String? = null,
        oldPositionMs: Long? = null,
        newPositionMs: Long? = null,
        errorCode: String? = null,
        errorMessage: String? = null,
        extra: Map<String, String> = emptyMap(),
        levelOverride: TraceLevel? = null,
    ) {
        val map = linkedMapOf<String, String>()
        playbackState?.let { map["state"] = it }
        timelineDurationMs?.let { map["timeline_duration_ms"] = it.toString() }
        metadataDurationMs?.let { map["metadata_duration_ms"] = it.toString() }
        positionMs?.let { map["position_ms"] = it.toString() }
        remainingMs?.let { map["remaining_ms"] = it.toString() }
        discontinuityReason?.let { map["discontinuity_reason"] = it }
        oldPositionMs?.let { map["old_position_ms"] = it.toString() }
        newPositionMs?.let { map["new_position_ms"] = it.toString() }
        errorCode?.let { map["error_code"] = it }
        errorMessage?.takeIf { it.isNotBlank() }?.let { map["error_message"] = it }
        map.putAll(extra)
        val level = levelOverride ?: if (!errorCode.isNullOrBlank()) TraceLevel.ERROR else TraceLevel.INFO
        record(
            category = PlaybackTraceCategory.EXOPLAYER,
            event = event,
            trackId = trackId,
            fields = map,
            level = level,
        )
    }

    fun recordCache(
        event: String,
        trackId: String?,
        cacheKey: String?,
        spanCount: Int? = null,
        cachedBytes: Long? = null,
        expectedContentLengthBytes: Long? = null,
        complete: Boolean? = null,
        bytesServed: Long? = null,
        ignoredReason: String? = null,
    ) {
        val map = linkedMapOf<String, String>()
        cacheKey?.takeIf { it.isNotBlank() }?.let { map["cache_key"] = it }
        spanCount?.let { map["spans"] = it.toString() }
        cachedBytes?.let { map["cached_bytes"] = it.toString() }
        expectedContentLengthBytes?.let { map["expected_length_bytes"] = it.toString() }
        complete?.let { map["complete"] = it.toString() }
        bytesServed?.let { map["bytes_served"] = it.toString() }
        ignoredReason?.takeIf { it.isNotBlank() }?.let { map["ignored_reason"] = it }
        val level = if (!ignoredReason.isNullOrBlank()) TraceLevel.WARN else TraceLevel.INFO
        record(
            category = PlaybackTraceCategory.CACHE,
            event = event,
            trackId = trackId,
            fields = map,
            level = level,
        )
    }

    fun recordService(
        event: String,
        trackId: String?,
        screenInteractive: Boolean,
        wakeLockHeld: Boolean,
        wifiLockHeld: Boolean,
        foregroundActive: Boolean,
        extra: Map<String, String> = emptyMap(),
    ) {
        val map = linkedMapOf(
            "screen_on" to screenInteractive.toString(),
            "wake_lock" to wakeLockHeld.toString(),
            "wifi_lock" to wifiLockHeld.toString(),
            "foreground_active" to foregroundActive.toString(),
        )
        map.putAll(extra)
        record(
            category = PlaybackTraceCategory.SERVICE,
            event = event,
            trackId = trackId,
            fields = map,
        )
    }

    fun snapshot(): List<PlaybackTraceEvent> = synchronized(lock) {
        events.toList()
    }

    fun formatJsonLines(): String = synchronized(lock) {
        events.joinToString("\n") { event ->
            runCatching { json.encodeToString(event) }.getOrElse { event.formatCompactLine() }
        }
    }

    fun clear() {
        synchronized(lock) {
            events.clear()
            runCatching { traceFile?.delete() }
        }
    }

    private fun appendToFileLocked(jsonLine: String) {
        val file = traceFile ?: return
        runCatching {
            if (file.exists() && file.length() > MAX_FILE_BYTES) {
                val prev = File(file.parentFile, "$TRACE_FILE_NAME.prev")
                if (prev.exists()) prev.delete()
                file.renameTo(prev)
            }
            file.appendText(jsonLine + "\n", Charsets.UTF_8)
        }
    }

    private val INLINE_URL_REGEX = Regex("""https?://[^\s"'<>]+""")
}
