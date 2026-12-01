package com.example.data.lyrics

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

data class ExtractedLyricsPayload(
    val syncedLrc: String? = null,
    val plainLyrics: String? = null,
)

/**
 * Pure-Kotlin bounded metadata reader extracting:
 * 1) Sidecar `.lrc` files located alongside offline/local audio files
 * 2) ID3v2 USLT (unsynced) and SYLT (synced) frames in MP3 files
 * 3) FLAC Vorbis Comment `LYRICS` / `UNSYNCEDLYRICS` / `SYNCEDLYRICS` tags
 * 4) MP4/M4A `moov -> udta -> meta -> ilst -> ©lyr` atoms
 */
object EmbeddedLyricsExtractor {
    private const val MAX_HEADER_SCAN_BYTES = 4 * 1024 * 1024 // 4 MB cap for safety

    fun findSidecarLrc(audioFile: File): String? {
        val parent = audioFile.parentFile ?: return null
        val sidecar = File(parent, "${audioFile.nameWithoutExtension}.lrc")
        if (!sidecar.exists() || !sidecar.isFile || sidecar.length() == 0L || sidecar.length() > 1_048_576L) {
            return null
        }
        return runCatching { sidecar.readText(StandardCharsets.UTF_8).trim().takeIf { it.isNotEmpty() } }
            .getOrNull()
    }

    fun extractFromStream(input: InputStream): ExtractedLyricsPayload? {
        val header = readExactOrLess(input, 12)
        if (header.size < 4) return null

        // 1. ID3v2 ("ID3")
        if (header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) {
            return extractFromId3v2(header, input)
        }

        // 2. FLAC ("fLaC")
        if (header[0] == 'f'.code.toByte() && header[1] == 'L'.code.toByte() &&
            header[2] == 'a'.code.toByte() && header[3] == 'C'.code.toByte()
        ) {
            return extractFromFlac(header, input)
        }

        // 3. MP4/M4A ("ftyp" at offset 4..7)
        if (header.size >= 8 &&
            header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
        ) {
            return extractFromMp4(header, input)
        }

        return null
    }

    private fun extractFromId3v2(header12: ByteArray, input: InputStream): ExtractedLyricsPayload? {
        if (header12.size < 10) return null
        val majorVersion = header12[3].toInt() and 0xFF
        val flags = header12[5].toInt() and 0xFF
        val tagSize = decodeSynchsafe(header12, 6).coerceAtMost(MAX_HEADER_SCAN_BYTES)
        if (tagSize <= 0) return null

        // header12 already consumed 2 bytes past the 10-byte ID3 header!
        val remainingCount = (tagSize - (header12.size - 10)).coerceAtLeast(0)
        val tail = readExactOrLess(input, remainingCount)
        val tagBody = ByteArray((header12.size - 10) + tail.size)
        System.arraycopy(header12, 10, tagBody, 0, header12.size - 10)
        System.arraycopy(tail, 0, tagBody, header12.size - 10, tail.size)

        var offset = 0
        // Skip optional ID3v2.3/2.4 extended header
        if ((flags and 0x40) != 0 && offset + 4 <= tagBody.size) {
            val extSize = if (majorVersion >= 4) {
                decodeSynchsafe(tagBody, offset)
            } else {
                decodeInt32BE(tagBody, offset) + 4
            }
            offset += extSize.coerceAtLeast(4)
        }

        var foundSynced: String? = null
        var foundPlain: String? = null

        val frameHeaderSize = if (majorVersion == 2) 6 else 10
        while (offset + frameHeaderSize <= tagBody.size) {
            if (tagBody[offset] == 0.toByte()) break
            val frameId: String
            val frameSize: Int
            if (majorVersion == 2) {
                frameId = String(tagBody, offset, 3, StandardCharsets.US_ASCII)
                frameSize = ((tagBody[offset + 3].toInt() and 0xFF) shl 16) or
                    ((tagBody[offset + 4].toInt() and 0xFF) shl 8) or
                    (tagBody[offset + 5].toInt() and 0xFF)
            } else {
                frameId = String(tagBody, offset, 4, StandardCharsets.US_ASCII)
                frameSize = if (majorVersion >= 4) {
                    decodeSynchsafe(tagBody, offset + 4)
                } else {
                    decodeInt32BE(tagBody, offset + 4)
                }
            }

            offset += frameHeaderSize
            if (frameSize <= 0 || offset + frameSize > tagBody.size) break

            when (frameId) {
                "USLT", "ULT" -> {
                    val decoded = decodeUsltFrame(tagBody, offset, frameSize)
                    if (!decoded.isNullOrBlank()) {
                        if (decoded.contains(Regex("""\[\d{1,2}:\d{2}"""))) {
                            foundSynced = decoded
                        } else if (foundPlain == null) {
                            foundPlain = decoded
                        }
                    }
                }
                "SYLT", "SLT" -> {
                    val lrc = decodeSyltFrame(tagBody, offset, frameSize)
                    if (!lrc.isNullOrBlank()) {
                        foundSynced = lrc
                    }
                }
            }
            offset += frameSize
        }

        return if (foundSynced != null || foundPlain != null) {
            ExtractedLyricsPayload(syncedLrc = foundSynced, plainLyrics = foundPlain)
        } else {
            null
        }
    }

    private fun decodeUsltFrame(bytes: ByteArray, start: Int, length: Int): String? {
        if (length <= 4) return null
        val encoding = bytes[start].toInt() and 0xFF
        // Bytes start+1..start+3 are 3-char ISO-639-2 language code
        var cursor = start + 4
        val end = start + length
        val charset = charsetForId3Encoding(encoding)
        val doubleNull = encoding == 1 || encoding == 2

        // Skip null-terminated content descriptor
        cursor = skipNullTerminated(bytes, cursor, end, doubleNull)
        if (cursor >= end) return null
        return String(bytes, cursor, end - cursor, charset)
            .trim('\u0000', ' ', '\r', '\n')
            .takeIf { it.isNotEmpty() }
    }

    private fun decodeSyltFrame(bytes: ByteArray, start: Int, length: Int): String? {
        if (length <= 6) return null
        val encoding = bytes[start].toInt() and 0xFF
        val timeFormat = bytes[start + 4].toInt() and 0xFF // 2 == milliseconds
        val doubleNull = encoding == 1 || encoding == 2
        val charset = charsetForId3Encoding(encoding)
        var cursor = skipNullTerminated(bytes, start + 6, start + length, doubleNull)
        val end = start + length
        val lines = mutableListOf<String>()

        while (cursor < end) {
            val textEnd = findNullTerminator(bytes, cursor, end, doubleNull)
            val text = String(bytes, cursor, textEnd - cursor, charset)
                .replace("\r", "")
                .replace("\n", " ")
                .trim()
            cursor = textEnd + if (doubleNull) 2 else 1
            if (cursor + 4 > end) break
            val timestamp = decodeInt32BE(bytes, cursor).toLong() and 0xFFFFFFFFL
            cursor += 4
            if (text.isNotEmpty() && timeFormat == 2) {
                lines += "${formatTimestampMs(timestamp)}$text"
            } else if (text.isNotEmpty()) {
                lines += text
            }
        }
        return lines.joinToString("\n").takeIf { it.isNotEmpty() }
    }

    private fun extractFromFlac(header12: ByteArray, input: InputStream): ExtractedLyricsPayload? {
        // Reconstruct stream starting after 4-byte "fLaC" magic
        val prefixAfterMagic = header12.copyOfRange(4, header12.size)
        var prefixOffset = 0

        fun readBytes(count: Int): ByteArray {
            val out = ByteArray(count)
            var filled = 0
            if (prefixOffset < prefixAfterMagic.size) {
                val copyLen = minOf(count, prefixAfterMagic.size - prefixOffset)
                System.arraycopy(prefixAfterMagic, prefixOffset, out, 0, copyLen)
                prefixOffset += copyLen
                filled += copyLen
            }
            while (filled < count) {
                val r = input.read(out, filled, count - filled)
                if (r <= 0) return out.copyOf(filled)
                filled += r
            }
            return out
        }

        fun skipBytes(count: Int) {
            var remaining = count
            if (prefixOffset < prefixAfterMagic.size) {
                val take = minOf(remaining, prefixAfterMagic.size - prefixOffset)
                prefixOffset += take
                remaining -= take
            }
            val discard = ByteArray(4096)
            while (remaining > 0) {
                val r = input.read(discard, 0, minOf(remaining, discard.size))
                if (r <= 0) break
                remaining -= r
            }
        }

        while (true) {
            val blockHeader = readBytes(4)
            if (blockHeader.size < 4) return null
            val isLast = (blockHeader[0].toInt() and 0x80) != 0
            val blockType = blockHeader[0].toInt() and 0x7F
            val blockLength = ((blockHeader[1].toInt() and 0xFF) shl 16) or
                ((blockHeader[2].toInt() and 0xFF) shl 8) or
                (blockHeader[3].toInt() and 0xFF)

            if (blockType == 4 && blockLength in 8..MAX_HEADER_SCAN_BYTES) {
                val commentBytes = readBytes(blockLength)
                return parseVorbisCommentsForLyrics(commentBytes)
            } else {
                if (blockLength > MAX_HEADER_SCAN_BYTES) return null
                skipBytes(blockLength)
            }
            if (isLast) return null
        }
    }

    private fun parseVorbisCommentsForLyrics(bytes: ByteArray): ExtractedLyricsPayload? {
        if (bytes.size < 8) return null
        var offset = 0
        val vendorLen = decodeInt32LE(bytes, offset)
        offset += 4
        if (vendorLen < 0 || offset + vendorLen + 4 > bytes.size) return null
        offset += vendorLen
        val listCount = decodeInt32LE(bytes, offset)
        offset += 4
        if (listCount <= 0) return null

        var synced: String? = null
        var plain: String? = null
        for (i in 0 until minOf(listCount, 512)) {
            if (offset + 4 > bytes.size) break
            val len = decodeInt32LE(bytes, offset)
            offset += 4
            if (len <= 0 || offset + len > bytes.size) break
            val entry = String(bytes, offset, len, StandardCharsets.UTF_8)
            offset += len
            val eqIdx = entry.indexOf('=')
            if (eqIdx > 0) {
                val key = entry.substring(0, eqIdx).trim().uppercase()
                val value = entry.substring(eqIdx + 1).trim()
                if (value.isNotEmpty()) {
                    when (key) {
                        "LYRICS", "SYNCEDLYRICS", "UNSYNCEDLYRICS" -> {
                            if (value.contains(Regex("""\[\d{1,2}:\d{2}"""))) {
                                synced = value
                            } else if (plain == null) {
                                plain = value
                            }
                        }
                    }
                }
            }
        }
        return if (synced != null || plain != null) {
            ExtractedLyricsPayload(syncedLrc = synced, plainLyrics = plain)
        } else {
            null
        }
    }

    private fun extractFromMp4(header12: ByteArray, input: InputStream): ExtractedLyricsPayload? {
        // Read up to MAX_HEADER_SCAN_BYTES searching for moov atom if placed near start (faststart/m4a)
        val buffer = ByteArrayOutputStream()
        buffer.write(header12)
        val chunk = ByteArray(16 * 1024)
        var total = header12.size
        while (total < MAX_HEADER_SCAN_BYTES) {
            val read = input.read(chunk, 0, minOf(chunk.size, MAX_HEADER_SCAN_BYTES - total))
            if (read <= 0) break
            buffer.write(chunk, 0, read)
            total += read
        }
        val bytes = buffer.toByteArray()
        val raw = findMp4LyricsAtom(bytes, 0, bytes.size)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (raw.contains(Regex("""\[\d{1,2}:\d{2}"""))) {
            ExtractedLyricsPayload(syncedLrc = raw, plainLyrics = raw)
        } else {
            ExtractedLyricsPayload(plainLyrics = raw)
        }
    }

    private fun findMp4LyricsAtom(bytes: ByteArray, start: Int, end: Int): String? {
        var cursor = start
        while (cursor + 8 <= end) {
            val size = decodeInt32BE(bytes, cursor)
            if (size < 8 || cursor + size > end) break
            val typeBytes = bytes.copyOfRange(cursor + 4, cursor + 8)
            val isLyr = typeBytes[0] == 0xA9.toByte() &&
                typeBytes[1] == 'l'.code.toByte() &&
                typeBytes[2] == 'y'.code.toByte() &&
                typeBytes[3] == 'r'.code.toByte()
            val type = String(typeBytes, StandardCharsets.US_ASCII)
            if (isLyr) {
                // Inside ©lyr -> data atom (8 bytes header + 8 bytes type/locale flags + utf8 text)
                var inner = cursor + 8
                val atomEnd = cursor + size
                while (inner + 8 <= atomEnd) {
                    val subSize = decodeInt32BE(bytes, inner)
                    val subType = String(bytes, inner + 4, 4, StandardCharsets.US_ASCII)
                    if (subSize < 16 || inner + subSize > atomEnd) break
                    if (subType == "data") {
                        return String(bytes, inner + 16, subSize - 16, StandardCharsets.UTF_8)
                    }
                    inner += subSize
                }
            }
            if (type in setOf("moov", "udta", "ilst")) {
                findMp4LyricsAtom(bytes, cursor + 8, cursor + size)?.let { return it }
            } else if (type == "meta" && cursor + 12 < cursor + size) {
                findMp4LyricsAtom(bytes, cursor + 12, cursor + size)?.let { return it }
            }
            cursor += size
        }
        return null
    }

    private fun charsetForId3Encoding(encoding: Int): Charset = when (encoding) {
        0 -> Charsets.ISO_8859_1
        1 -> StandardCharsets.UTF_16
        2 -> StandardCharsets.UTF_16BE
        else -> StandardCharsets.UTF_8
    }

    private fun findNullTerminator(bytes: ByteArray, start: Int, end: Int, doubleNull: Boolean): Int {
        var i = start
        if (doubleNull) {
            while (i + 1 < end) {
                if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) return i
                i += 2
            }
        } else {
            while (i < end) {
                if (bytes[i] == 0.toByte()) return i
                i += 1
            }
        }
        return end
    }

    private fun skipNullTerminated(bytes: ByteArray, start: Int, end: Int, doubleNull: Boolean): Int {
        val term = findNullTerminator(bytes, start, end, doubleNull)
        return if (term >= end) end else term + if (doubleNull) 2 else 1
    }

    private fun decodeSynchsafe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)

    private fun decodeInt32BE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun decodeInt32LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun formatTimestampMs(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalSec = clamped / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        val hundredths = (clamped % 1000L) / 10L
        return "[%02d:%02d.%02d]".format(mins, secs, hundredths)
    }

    private fun readExactOrLess(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val r = input.read(out, filled, count - filled)
            if (r <= 0) break
            filled += r
        }
        return if (filled == count) out else out.copyOf(filled)
    }
}
