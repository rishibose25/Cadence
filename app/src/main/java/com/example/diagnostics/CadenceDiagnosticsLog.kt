package com.example.diagnostics

import android.content.Context
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque

enum class TraceLevel {
    INFO,
    WARN,
    ERROR,
}

data class DiagnosticTraceEntry(
    val timestampIso: String,
    val level: TraceLevel,
    val component: String,
    val message: String,
) {
    fun formatLine(): String = "$timestampIso [${level.name}] $component: $message"
}

/**
 * Privacy-safe, on-device ring buffer and rotating log file for crash/playback diagnostics.
 * Never transmits telemetry; automatically redacts credentials, cookies, and session keys.
 */
object CadenceDiagnosticsLog {
    private const val MAX_MEMORY_ENTRIES = 300
    private const val MAX_FILE_BYTES = 256 * 1024L
    private const val LOG_DIR_NAME = "diagnostics"
    private const val LOG_FILE_NAME = "cadence_trace.log"

    private val lock = Any()
    private val entries = ArrayDeque<DiagnosticTraceEntry>(MAX_MEMORY_ENTRIES)
    private var logFile: File? = null

    private val sensitivePatterns = listOf(
        Regex("(?i)Bearer\\s+[A-Za-z0-9\\-._~+/]+=*") to "Bearer [REDACTED]",
        Regex("\\bAIza[0-9A-Za-z_\\-]{20,}\\b") to "[REDACTED_API_KEY]",
        Regex("(?i)\\b(api_sig|sk|api_secret|password|token|authorization|cookie|set-cookie|sapisid|psid|x-amz-signature|x-amz-credential|x-amz-security-token|x-goog-signature|x-goog-api-key|key-pair-id|policy)\\s*[=:]\\s*(?:(?:Bearer|Basic)\\s+)?[^\\s,&;\"]+") to "$1=[REDACTED]",
        Regex("(?i)\\b(sig|signature|lsig|s|n|ip|ipbits|ei|pot|po_token|expire|expires|auth|key)\\s*[=]\\s*[^\\s,&;\"]+") to "$1=[REDACTED]",
    )

    private val isoFormatter: DateTimeFormatter =
        DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)

    fun init(context: Context) {
        synchronized(lock) {
            if (logFile == null) {
                val dir = File(context.applicationContext.filesDir, LOG_DIR_NAME)
                if (!dir.exists()) {
                    dir.mkdirs()
                }
                logFile = File(dir, LOG_FILE_NAME)
            }
        }
    }

    fun redactSensitive(raw: String): String {
        var sanitized = raw
        for ((regex, replacement) in sensitivePatterns) {
            sanitized = regex.replace(sanitized, replacement)
        }
        return sanitized
    }

    fun record(
        level: TraceLevel,
        component: String,
        message: String,
    ) {
        val safeMsg = redactSensitive(message.trim())
        val entry = DiagnosticTraceEntry(
            timestampIso = isoFormatter.format(Instant.now()),
            level = level,
            component = component.trim().ifBlank { "Cadence" },
            message = safeMsg,
        )
        synchronized(lock) {
            if (entries.size >= MAX_MEMORY_ENTRIES) {
                entries.removeFirst()
            }
            entries.addLast(entry)
            appendToFileLocked(entry.formatLine())
        }
    }

    fun info(component: String, message: String) = record(TraceLevel.INFO, component, message)
    fun warn(component: String, message: String) = record(TraceLevel.WARN, component, message)
    fun error(component: String, message: String) = record(TraceLevel.ERROR, component, message)

    fun snapshot(): List<DiagnosticTraceEntry> = synchronized(lock) {
        entries.toList()
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            runCatching { logFile?.delete() }
        }
    }

    private fun appendToFileLocked(line: String) {
        val file = logFile ?: return
        runCatching {
            if (file.exists() && file.length() > MAX_FILE_BYTES) {
                val backup = File(file.parentFile, "$LOG_FILE_NAME.prev")
                if (backup.exists()) backup.delete()
                file.renameTo(backup)
            }
            file.appendText(line + "\n", Charsets.UTF_8)
        }
    }
}
