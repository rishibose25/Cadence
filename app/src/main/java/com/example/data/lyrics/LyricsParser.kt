package com.example.data.lyrics

import com.example.ui.model.LyricsDocument
import com.example.ui.model.LyricsLine
import com.example.ui.model.LyricsSource
import com.example.ui.model.TimedLyricWord

/**
 * Pure-Kotlin LRC + plain-text lyrics parser supporting `[mm:ss.xx]`, `[mm:ss.xxx]`,
 * `[hh:mm:ss.xx]`, multi-timestamp lines (`[00:12.00][01:02.50]Line`), `[offset:+/-ms]`,
 * and optional Enhanced LRC word timestamps (`<mm:ss.xx>word`).
 *
 * Word-level timestamps are ONLY populated when explicit `<...>` timing tags appear in the
 * source text; timing is never invented or interpolated for line-only or plain-text lyrics.
 */
object LyricsParser {
    private val timestampRegex = Regex("""\[(\d{1,2}:)?(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val wordTimestampRegex = Regex("""<(\d{1,2}:)?(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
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
                untimedFallback += wordTimestampRegex.replace(trimmed, "").trim()
                continue
            }

            val rawBody = timestampRegex.replace(trimmed, "").trim()
            val (cleanLineText, parsedWords) = parseExplicitWordTimings(rawBody, offsetMs)
            if (cleanLineText.isEmpty()) continue

            for (match in matches) {
                val parsedMs = matchToMillis(match)
                if (parsedMs != null) {
                    val lineTs = (parsedMs - offsetMs).coerceAtLeast(0L)
                    // Only attach word timings on single-timestamp lines where tags belong to this occurrence.
                    val wordsForLine = if (matches.size == 1) parsedWords else emptyList()
                    timedLines += LyricsLine(
                        timestampMs = lineTs,
                        text = cleanLineText,
                        words = wordsForLine,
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
            val plainLines = untimedFallback
                .filter { it.isNotEmpty() }
                .map { LyricsLine(timestampMs = null, text = it) }
            LyricsDocument(
                trackId = trackId,
                title = title,
                artistName = artistName,
                source = source,
                isSynced = false,
                lines = plainLines,
                plainText = plainLines.joinToString("\n") { it.text },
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

    /**
     * Returns the index of the active timed word within [line] for [positionMs],
     * or `-1` if [line] does not provide explicit word-level timestamps.
     */
    fun findActiveWordIndex(line: LyricsLine, positionMs: Long): Int {
        if (!line.hasWordTimestamps) return -1
        var active = -1
        for (i in line.words.indices) {
            if (line.words[i].timestampMs <= positionMs + 80L) {
                active = i
            } else {
                break
            }
        }
        return active
    }

    private fun parseExplicitWordTimings(
        rawBody: String,
        offsetMs: Long,
    ): Pair<String, List<TimedLyricWord>> {
        val wordMatches = wordTimestampRegex.findAll(rawBody).toList()
        if (wordMatches.isEmpty()) {
            return rawBody.trim() to emptyList()
        }

        val words = mutableListOf<TimedLyricWord>()
        val cleanBuilder = StringBuilder()

        // Preserve any untimed prefix text before the first word tag without inventing a timestamp for it.
        val prefix = rawBody.substring(0, wordMatches.first().range.first).trim()
        if (prefix.isNotEmpty()) {
            cleanBuilder.append(prefix)
        }

        for (i in wordMatches.indices) {
            val match = wordMatches[i]
            val start = match.range.last + 1
            val end = if (i + 1 < wordMatches.size) wordMatches[i + 1].range.first else rawBody.length
            val token = rawBody.substring(start, end).trim()
            val ts = matchToMillis(match)?.let { (it - offsetMs).coerceAtLeast(0L) }
            if (token.isNotEmpty()) {
                if (cleanBuilder.isNotEmpty()) cleanBuilder.append(' ')
                cleanBuilder.append(token)
                if (ts != null) {
                    words += TimedLyricWord(timestampMs = ts, text = token)
                }
            }
        }
        return cleanBuilder.toString().trim() to words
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
