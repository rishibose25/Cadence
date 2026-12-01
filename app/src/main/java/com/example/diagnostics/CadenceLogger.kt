package com.example.diagnostics

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.time.Instant
import java.util.ArrayDeque

@Serializable
data class CadenceLogEntry(
    val timestampIso: String,
    val level: String,
    val tag: String,
    val message: String,
)

/**
 * Privacy-preserving in-app ring-buffer logger for on-device diagnostics export.
 * Automatically redacts credentials, cookies, API keys, signatures, and bearer tokens.
 */
object CadenceLogger {
    private const val MAX_ENTRIES = 350

    private val lock = Any()
    private val ringBuffer = ArrayDeque<CadenceLogEntry>(MAX_ENTRIES)
    private val _entriesFlow = MutableStateFlow<List<CadenceLogEntry>>(emptyList())
    val entriesFlow: StateFlow<List<CadenceLogEntry>> = _entriesFlow.asStateFlow()

    private val sensitiveKeyValueRegex = Regex(
        """(?i)(api_sig|api_key|api_secret|password|passwd|secret|token|session_key|sk|cookie|authorization|sapisid|__secure-3papisid|__secure-1papisid)\s*([=:])\s*([^\s,&;"']+)""",
    )
    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9\-._~+/]+=*""")

    fun i(tag: String, message: String) {
        record("INFO", tag, message)
        runCatching { Log.i(tag, sanitize(message)) }
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        val full = if (throwable != null) {
            "$message (${throwable::class.java.simpleName}: ${throwable.message})"
        } else {
            message
        }
        record("WARN", tag, full)
        runCatching { Log.w(tag, sanitize(full)) }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val full = if (throwable != null) {
            "$message (${throwable::class.java.simpleName}: ${throwable.message})"
        } else {
            message
        }
        record("ERROR", tag, full)
        runCatching { Log.e(tag, sanitize(full)) }
    }

    fun record(level: String, tag: String, message: String) {
        val entry = CadenceLogEntry(
            timestampIso = Instant.now().toString(),
            level = level,
            tag = tag.take(40),
            message = sanitize(message).take(600),
        )
        synchronized(lock) {
            if (ringBuffer.size >= MAX_ENTRIES) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(entry)
            _entriesFlow.value = ringBuffer.toList()
        }
    }

    fun snapshot(): List<CadenceLogEntry> = synchronized(lock) { ringBuffer.toList() }

    fun clear() {
        synchronized(lock) {
            ringBuffer.clear()
            _entriesFlow.value = emptyList()
        }
    }

    fun sanitize(raw: String): String {
        val step1 = sensitiveKeyValueRegex.replace(raw) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}<REDACTED>"
        }
        return bearerRegex.replace(step1, "Bearer <REDACTED>")
    }
}
