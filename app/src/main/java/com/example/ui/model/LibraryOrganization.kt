package com.example.ui.model

import com.example.data.local.db.LocalTrackEntity
import com.example.data.local.db.toUiTrack
import java.text.Collator
import java.util.Locale

enum class LibraryFilter {
    ALL,
    DOWNLOADED,
    LOCAL,
    LIKED,
}

enum class LibrarySort {
    RECENT,
    TITLE_AZ,
    ARTIST_AZ,
    DATE_ADDED,
}

enum class LibraryViewMode {
    LIST,
    GRID,
}

data class LocalFolderGroup(
    val folderName: String,
    val folderPath: String,
    val trackCount: Int,
    val totalDurationSeconds: Int,
    val tracks: List<UiTrack>,
)

/**
 * Pure Kotlin library filtering, locale-aware Collator sorting, and MediaStore folder grouping.
 */
object LibraryOrganizer {
    fun filterTracks(
        tracks: List<UiTrack>,
        filter: LibraryFilter,
        likedTrackIds: Set<String>,
        downloadedTrackIds: Set<String>,
        localTrackIds: Set<String>,
        offlineModeOnly: Boolean = false,
        cachedTrackIds: Set<String> = emptySet(),
    ): List<UiTrack> {
        val base = when (filter) {
            LibraryFilter.ALL -> tracks
            LibraryFilter.DOWNLOADED -> tracks.filter { it.id in downloadedTrackIds }
            LibraryFilter.LOCAL -> tracks.filter {
                it.id in localTrackIds || it.id.startsWith("local:") || it.id.startsWith("sample:")
            }
            LibraryFilter.LIKED -> tracks.filter { it.id in likedTrackIds }
        }
        if (!offlineModeOnly) return base
        return base.filter { track ->
            track.id in downloadedTrackIds ||
                track.id in localTrackIds ||
                track.id in cachedTrackIds ||
                track.id.startsWith("local:") ||
                track.id.startsWith("sample:")
        }
    }

    fun sortTracks(
        tracks: List<UiTrack>,
        sort: LibrarySort,
        addedAtMsByTrackId: Map<String, Long> = emptyMap(),
        locale: Locale = Locale.getDefault(),
    ): List<UiTrack> {
        if (tracks.size <= 1) return tracks
        val collator = Collator.getInstance(locale).apply {
            strength = Collator.SECONDARY
        }
        return when (sort) {
            LibrarySort.RECENT -> tracks
            LibrarySort.TITLE_AZ -> tracks.sortedWith { a, b ->
                val cmp = collator.compare(a.title, b.title)
                if (cmp != 0) cmp else a.id.compareTo(b.id)
            }
            LibrarySort.ARTIST_AZ -> tracks.sortedWith { a, b ->
                val artistCmp = collator.compare(a.artistName, b.artistName)
                if (artistCmp != 0) artistCmp else collator.compare(a.title, b.title)
            }
            LibrarySort.DATE_ADDED -> tracks.sortedWith(
                compareByDescending<UiTrack> { addedAtMsByTrackId[it.id] ?: it.year.toLong() }
                    .thenComparator { a, b -> collator.compare(a.title, b.title) },
            )
        }
    }

    fun groupByFolder(
        localTracks: List<LocalTrackEntity>,
        locale: Locale = Locale.getDefault(),
    ): List<LocalFolderGroup> {
        if (localTracks.isEmpty()) return emptyList()
        val collator = Collator.getInstance(locale).apply {
            strength = Collator.SECONDARY
        }
        return localTracks
            .groupBy { it.folderPath.ifBlank { it.folderName } }
            .map { (path, entities) ->
                val sortedTracks = entities
                    .map { it.toUiTrack() }
                    .sortedWith { a, b -> collator.compare(a.title, b.title) }
                LocalFolderGroup(
                    folderName = entities.first().folderName.ifBlank { "Music" },
                    folderPath = path,
                    trackCount = sortedTracks.size,
                    totalDurationSeconds = sortedTracks.sumOf { it.durationSeconds },
                    tracks = sortedTracks,
                )
            }
            .sortedWith { a, b -> collator.compare(a.folderName, b.folderName) }
    }
}
