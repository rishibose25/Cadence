package com.example.data.lyrics

import com.example.ui.model.LyricsDocument
import com.example.ui.model.LyricsLine
import com.example.ui.model.LyricsSource

/**
 * Pure-Kotlin LRC + plain-text lyrics parser supporting `[mm:ss.xx]`, `[mm:ss.xxx]`,
 * `[hh:mm:ss.xx]`, multi-timestamp lines (`[00:12.00][01:02.50]Line`), and `[offset:+/-ms]`.
 */
object LyricsParser {
    private val timestampRegex = Regex("""\[(\d{1,2}:)?(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val offsetRegex = Regex("""^\[offset:([+-]?\d+)]$""", RegexOption.IGNORE_CASE)
    private val metaTagRegex = Regex("""^\[(ar|ti|al|by|au|length|re|ve|tool):.*]$""", RegexOption.IGNORE_CASE)

    fun parseLrc(
        rawLrc: String,
        trackId: String,
        title: String,
        artistName: String,
        source: LyricsSource,
    ): LyricsDocument {
        val normalized = rawLrc.replace("\r\n", "\n").replace('\r', '\n')
        var offsetMs = 0L
        val timedLines = mutableListOf<LyricsLine>()
        val untimedFallback = mutableListOf<String>()

        for (rawLine in normalized.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            val offsetMatch = offsetRegex.matchEntire(trimmed)
            if (offsetMatch != null) {
                offsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                continue
            }
            if (metaTagRegex.matches(trimmed)) {
                continue
            }

            val matches = timestampRegex.findAll(trimmed).toList()
            if (matches.isEmpty()) {
                untimedFallback += trimmed
                continue
            }

            val lyricText = timestampRegex.replace(trimmed, "").trim()
            if (lyricText.isEmpty()) continue

            for (match in matches) {
                val parsedMs = matchToMillis(match)
                if (parsedMs != null) {
                    timedLines += LyricsLine(
                        timestampMs = (parsedMs - offsetMs).coerceAtLeast(0L),
                        text = lyricText,
                    )
                }
            }
        }

        val sortedTimed = timedLines.sortedBy { it.timestampMs ?: Long.MAX_VALUE }
        return if (sortedTimed.isNotEmpty()) {
            LyricsDocument(
                trackId = trackId,
                title = title,
                artistName = artistName,
                source = source,
                isSynced = true,
                lines = sortedTimed,
                plainText = sortedTimed.joinToString("\n") { it.text },
            )
        } else {
            val plainLines = untimedFallback.map { LyricsLine(timestampMs = null, text = it) }
            LyricsDocument(
                trackId = trackId,
                title = title,
                artistName = artistName,
                source = source,
                isSynced = false,
                lines = plainLines,
                plainText = untimedFallback.joinToString("\n"),
            )
        }
    }

    fun parsePlainText(
        plain: String,
        trackId: String,
        title: String,
        artistName: String,
        source: LyricsSource,
    ): LyricsDocument {
        val lines = plain.replace("\r\n", "\n").replace('\r', '\n')
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { LyricsLine(timestampMs = null, text = it) }
            .toList()
        return LyricsDocument(
            trackId = trackId,
            title = title,
            artistName = artistName,
            source = source,
            isSynced = false,
            lines = lines,
            plainText = lines.joinToString("\n") { it.text },
        )
    }

    fun findActiveLineIndex(lines: List<LyricsLine>, positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        var active = -1
        for (i in lines.indices) {
            val ts = lines[i].timestampMs ?: continue
            if (ts <= positionMs + 150L) {
                active = i
            } else {
                break
            }
        }
        return active
    }

    private fun matchToMillis(match: MatchResult): Long? {
        val hourGroup = match.groupValues[1].trimEnd(':')
        val hours = if (hourGroup.isNotEmpty()) hourGroup.toLongOrNull() ?: return null else 0L
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        val fracStr = match.groupValues[4]
        val millis = when (fracStr.length) {
            0 -> 0L
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            else -> fracStr.take(3).toLongOrNull() ?: 0L
        }
        return ((hours * 3600L) + (minutes * 60L) + seconds) * 1000L + millis
    }
}
