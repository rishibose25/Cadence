package com.example.data.local

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.example.diagnostics.PlaybackTrace
import java.io.File

data class CacheEntryTraceSnapshot(
    val spanCount: Int = 0,
    val cachedBytes: Long = 0L,
    val contiguousBytesFromZero: Long = 0L,
    val expectedContentLengthBytes: Long = -1L,
    val complete: Boolean = false,
) {
    val isPartialOrCorrupt: Boolean
        get() = spanCount > 0 && !complete
}

data class CacheStatsSnapshot(
    val songCacheUsedBytes: Long = 0L,
    val songCacheMaxMb: Int = 512,
    val imageCacheUsedBytes: Long = 0L,
    val imageCacheMaxMb: Int = 128,
    val clipCacheUsedBytes: Long = 0L,
    val clipCacheMaxMb: Int = 100,
) {
    val songCacheUsedMb: Float get() = songCacheUsedBytes / (1024f * 1024f)
    val imageCacheUsedMb: Float get() = imageCacheUsedBytes / (1024f * 1024f)
    val clipCacheUsedMb: Float get() = clipCacheUsedBytes / (1024f * 1024f)
}

/**
 * Coordinates Media3 SimpleCache (audio LRU), Coil DiskCache (artwork LRU),
 * and dedicated ~100 MB muted-clip SimpleCache LRU (`cadence_clip_cache`).
 */
@OptIn(UnstableApi::class)
object CacheManager {
    private const val AUDIO_CACHE_DIR = "cadence_audio_cache"
    private const val IMAGE_CACHE_DIR = "cadence_image_cache"
    private const val CLIP_CACHE_DIR = "cadence_clip_cache"
    const val CLIP_CACHE_MAX_MB = 100
    private const val CLIP_CACHE_MAX_BYTES = CLIP_CACHE_MAX_MB.toLong() * 1024L * 1024L
    const val HEADER_CACHE_KEY = "X-Cadence-Cache-Key"

    @Volatile
    private var audioCache: SimpleCache? = null

    @Volatile
    private var clipCache: SimpleCache? = null

    @Volatile
    private var activeAudioMaxBytes: Long = -1L

    @Volatile
    private var coilConfiguredMaxMb: Int = -1

    private val verifiedCompleteKeys = LinkedHashSet<String>()

    @Synchronized
    fun getOrCreateAudioCache(context: Context, maxSizeMb: Int): SimpleCache {
        val targetBytes = maxSizeMb.coerceIn(128, 4096).toLong() * 1024L * 1024L
        val existing = audioCache
        if (existing != null && activeAudioMaxBytes == targetBytes) {
            return existing
        }
        if (existing != null) {
            runCatching { existing.release() }
            audioCache = null
        }
        val cacheDir = File(context.applicationContext.cacheDir, AUDIO_CACHE_DIR).apply { mkdirs() }
        val dbProvider = StandaloneDatabaseProvider(context.applicationContext)
        val evictor = LeastRecentlyUsedCacheEvictor(targetBytes)
        val created = SimpleCache(cacheDir, evictor, dbProvider)
        audioCache = created
        activeAudioMaxBytes = targetBytes
        return created
    }

    /**
     * Wraps the upstream ResolvingDataSource with Media3 SimpleCache for remote streams,
     * keying cache entries stably by trackId rather than signed CDN URLs.
     */
    fun buildAudioCacheDataSourceFactory(
        context: Context,
        upstreamFactory: DataSource.Factory,
        maxSizeMb: Int,
    ): DataSource.Factory {
        val simpleCache = getOrCreateAudioCache(context, maxSizeMb)
        val cacheKeyFactory = CacheKeyFactory { dataSpec: DataSpec ->
            dataSpec.httpRequestHeaders[HEADER_CACHE_KEY]
                ?: dataSpec.key
                ?: dataSpec.uri.toString()
        }
        val eventListener = object : CacheDataSource.EventListener {
            override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) {
                PlaybackTrace.recordCache(
                    event = "cache_bytes_read",
                    trackId = null,
                    cacheKey = null,
                    cachedBytes = cacheSizeBytes,
                    bytesServed = cachedBytesRead,
                )
            }

            override fun onCacheIgnored(reason: Int) {
                val label = when (reason) {
                    CacheDataSource.CACHE_IGNORED_REASON_ERROR -> "cache_error"
                    CacheDataSource.CACHE_IGNORED_REASON_UNSET_LENGTH -> "unset_length"
                    else -> "reason_$reason"
                }
                PlaybackTrace.recordCache(
                    event = "cache_ignored",
                    trackId = null,
                    cacheKey = null,
                    ignoredReason = label,
                )
            }
        }
        return CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setEventListener(eventListener)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /**
     * Computes contiguous byte coverage starting from offset 0 across cached spans.
     * Any gap or missing leading bytes prevents a partial entry from being treated as complete.
     */
    internal fun computeContiguousCoverageFromZero(ranges: List<Pair<Long, Long>>): Long {
        if (ranges.isEmpty()) return 0L
        val sorted = ranges
            .filter { (_, len) -> len > 0L }
            .sortedBy { it.first }
        var coveredEnd = 0L
        for ((pos, len) in sorted) {
            if (pos > coveredEnd) break
            val end = pos + len
            if (end > coveredEnd) {
                coveredEnd = end
            }
        }
        return coveredEnd
    }

    @Synchronized
    fun inspectCacheEntry(cacheKey: String): CacheEntryTraceSnapshot {
        val cache = audioCache ?: return CacheEntryTraceSnapshot()
        return runCatching {
            val spans = cache.getCachedSpans(cacheKey)
            val cachedBytes = spans.sumOf { span -> span.length.coerceAtLeast(0L) }
            val contiguousFromZero = computeContiguousCoverageFromZero(
                spans.map { it.position to it.length },
            )
            val expectedLen = ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))
            val isComplete = expectedLen > 0L && contiguousFromZero >= expectedLen
            CacheEntryTraceSnapshot(
                spanCount = spans.size,
                cachedBytes = cachedBytes,
                contiguousBytesFromZero = contiguousFromZero,
                expectedContentLengthBytes = expectedLen,
                complete = isComplete,
            )
        }.getOrDefault(CacheEntryTraceSnapshot())
    }

    @Synchronized
    fun isEntryVerifiedComplete(cacheKey: String): Boolean {
        val snap = inspectCacheEntry(cacheKey)
        if (snap.complete) {
            verifiedCompleteKeys.add(cacheKey)
            return true
        }
        verifiedCompleteKeys.remove(cacheKey)
        return false
    }

    /**
     * Commits [cacheKey] only when contiguous bytes [0, expectedContentLengthBytes) are verified
     * complete. If incomplete or missing content length, evicts the partial entry so truncated
     * bytes are never served on replay.
     */
    @Synchronized
    fun commitOrEvictOnEof(cacheKey: String, trackId: String? = null): CacheEntryTraceSnapshot {
        val snap = inspectCacheEntry(cacheKey)
        if (snap.complete) {
            verifiedCompleteKeys.add(cacheKey)
            PlaybackTrace.recordCache(
                event = "cache_committed_complete",
                trackId = trackId,
                cacheKey = cacheKey,
                spanCount = snap.spanCount,
                cachedBytes = snap.cachedBytes,
                expectedContentLengthBytes = snap.expectedContentLengthBytes,
                complete = true,
            )
            return snap
        }
        if (snap.spanCount > 0) {
            evictResource(cacheKey = cacheKey, trackId = trackId, reason = "incomplete_on_eof")
        }
        return inspectCacheEntry(cacheKey)
    }

    /**
     * Detects and evicts any partial or corrupt cache entry for [cacheKey].
     * Returns true if a partial/corrupt entry was evicted.
     */
    @Synchronized
    fun evictIfIncomplete(cacheKey: String, trackId: String? = null, reason: String = "partial_entry_detected"): Boolean {
        val snap = inspectCacheEntry(cacheKey)
        if (!snap.isPartialOrCorrupt) {
            if (snap.complete) verifiedCompleteKeys.add(cacheKey)
            return false
        }
        return evictResource(cacheKey = cacheKey, trackId = trackId, reason = reason)
    }

    @Synchronized
    fun evictResource(cacheKey: String, trackId: String? = null, reason: String = "explicit_evict"): Boolean {
        verifiedCompleteKeys.remove(cacheKey)
        val cache = audioCache ?: return false
        val before = inspectCacheEntry(cacheKey)
        runCatching { cache.removeResource(cacheKey) }
        PlaybackTrace.recordCache(
            event = "cache_evicted",
            trackId = trackId,
            cacheKey = cacheKey,
            spanCount = before.spanCount,
            cachedBytes = before.cachedBytes,
            expectedContentLengthBytes = before.expectedContentLengthBytes,
            complete = false,
            ignoredReason = reason,
        )
        return before.spanCount > 0
    }

    @Synchronized
    fun configureImageCache(context: Context, maxSizeMb: Int) {
        val clampedMb = maxSizeMb.coerceIn(32, 512)
        if (coilConfiguredMaxMb == clampedMb) return
        coilConfiguredMaxMb = clampedMb

        val appCtx = context.applicationContext
        val imageDir = File(appCtx.cacheDir, IMAGE_CACHE_DIR).apply { mkdirs() }
        val loader = ImageLoader.Builder(appCtx)
            .memoryCache {
                MemoryCache.Builder(appCtx)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(imageDir)
                    .maxSizeBytes(clampedMb.toLong() * 1024L * 1024L)
                    .build()
            }
            .respectCacheHeaders(false)
            .build()
        Coil.setImageLoader(loader)
    }

    @Synchronized
    fun getOrCreateClipCache(context: Context): SimpleCache {
        val existing = clipCache
        if (existing != null) return existing
        val cacheDir = File(context.applicationContext.cacheDir, CLIP_CACHE_DIR).apply { mkdirs() }
        val dbProvider = StandaloneDatabaseProvider(context.applicationContext)
        val evictor = LeastRecentlyUsedCacheEvictor(CLIP_CACHE_MAX_BYTES)
        val created = SimpleCache(cacheDir, evictor, dbProvider)
        clipCache = created
        return created
    }

    fun buildClipCacheDataSourceFactory(
        context: Context,
        upstreamFactory: DataSource.Factory,
    ): DataSource.Factory {
        val simpleCache = getOrCreateClipCache(context)
        val cacheKeyFactory = CacheKeyFactory { dataSpec: DataSpec ->
            dataSpec.key ?: dataSpec.uri.toString().substringBefore('?')
        }
        return CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    fun inspectStats(
        context: Context,
        songCacheMaxMb: Int,
        imageCacheMaxMb: Int,
    ): CacheStatsSnapshot {
        val appCtx = context.applicationContext
        val audioBytes = audioCache?.cacheSpace ?: directorySizeBytes(
            File(appCtx.cacheDir, AUDIO_CACHE_DIR),
        )
        val imageBytes = runCatching {
            Coil.imageLoader(appCtx).diskCache?.size
        }.getOrNull() ?: directorySizeBytes(File(appCtx.cacheDir, IMAGE_CACHE_DIR))
        val clipBytes = clipCache?.cacheSpace ?: directorySizeBytes(
            File(appCtx.cacheDir, CLIP_CACHE_DIR),
        )

        return CacheStatsSnapshot(
            songCacheUsedBytes = audioBytes.coerceAtLeast(0L),
            songCacheMaxMb = songCacheMaxMb,
            imageCacheUsedBytes = imageBytes.coerceAtLeast(0L),
            imageCacheMaxMb = imageCacheMaxMb,
            clipCacheUsedBytes = clipBytes.coerceAtLeast(0L),
            clipCacheMaxMb = CLIP_CACHE_MAX_MB,
        )
    }

    @Synchronized
    fun clearAudioCache(context: Context) {
        verifiedCompleteKeys.clear()
        val cache = audioCache
        if (cache != null) {
            runCatching {
                cache.keys.toList().forEach { key ->
                    cache.removeResource(key)
                }
            }
        } else {
            File(context.applicationContext.cacheDir, AUDIO_CACHE_DIR).deleteRecursively()
        }
    }

    @Synchronized
    fun clearImageCache(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            val loader = Coil.imageLoader(appCtx)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }.onFailure {
            File(appCtx.cacheDir, IMAGE_CACHE_DIR).deleteRecursively()
        }
    }

    @Synchronized
    fun getCachedTrackIds(context: Context): Set<String> {
        val cache = audioCache ?: return emptySet()
        return runCatching {
            cache.keys.mapNotNull { key ->
                when {
                    key.startsWith("cadence://stream/track/") -> key.removePrefix("cadence://stream/track/")
                    else -> key
                }
            }.toSet()
        }.getOrDefault(emptySet())
    }

    @Synchronized
    fun clearClipCache(context: Context) {
        val cache = clipCache
        if (cache != null) {
            runCatching {
                cache.keys.toList().forEach { key ->
                    cache.removeResource(key)
                }
            }
        } else {
            File(context.applicationContext.cacheDir, CLIP_CACHE_DIR).deleteRecursively()
        }
    }

    @Synchronized
    fun releaseAudioCache() {
        verifiedCompleteKeys.clear()
        runCatching { audioCache?.release() }
        audioCache = null
        activeAudioMaxBytes = -1L
    }

    @Synchronized
    fun releaseClipCache() {
        runCatching { clipCache?.release() }
        clipCache = null
    }

    private fun directorySizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { file ->
            if (file.isFile) {
                total += file.length()
            }
        }
        return total
    }
}
