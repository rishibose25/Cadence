package com.example

import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.CadenceBackupBundle
import com.example.data.local.DatabaseBackupManager
import com.example.data.local.LocalAudioMetadataFormatter
import com.example.data.local.OfflineDownloadManager
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.DownloadedTrackEntity
import com.example.data.local.db.LocalTrackEntity
import com.example.ui.model.LibraryFilter
import com.example.ui.model.LibraryOrganizer
import com.example.ui.model.LibrarySort
import com.example.ui.model.UiTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class Phase6LocalAndOfflineTest {

    private fun testTrack(
        id: String,
        title: String,
        artistName: String = "Artist",
        year: Int = 2024,
    ): UiTrack = UiTrack(
        id = id,
        title = title,
        artistId = "a_$artistName",
        artistName = artistName,
        albumId = "alb_1",
        albumTitle = "Album",
        durationSeconds = 180,
        artworkRes = FakeCatalogRepository.tracks.first().artworkRes,
        year = year,
    )

    private fun testLocalEntity(
        id: String,
        title: String,
        folderPath: String,
        folderName: String,
        durationSeconds: Int = 200,
        artistName: String = "Local Artist",
    ): LocalTrackEntity = LocalTrackEntity(
        id = id,
        mediaStoreId = id.hashCode().toLong(),
        contentUri = "content://media/external/audio/media/${id.hashCode()}",
        title = title,
        artistId = "local_artist_1",
        artistName = artistName,
        albumId = "local_album_1",
        albumTitle = folderName,
        durationSeconds = durationSeconds,
        folderPath = folderPath,
        folderName = folderName,
    )

    @Test
    fun libraryOrganizer_filtersAllDownloadedLocalLikedAndOfflineMode() {
        val remoteUncached = testTrack(id = "yt:remote_1", title = "Remote Uncached")
        val remoteDownloaded = testTrack(id = "yt:dl_1", title = "Remote Downloaded")
        val remoteCached = testTrack(id = "yt:cached_1", title = "Remote Cached")
        val localTrack = testTrack(id = "local:ms_42", title = "Device FLAC")
        val sampleTrack = testTrack(id = "sample:ambient", title = "Sample Preview")

        val all = listOf(remoteUncached, remoteDownloaded, remoteCached, localTrack, sampleTrack)
        val liked = setOf("yt:remote_1", "yt:dl_1")
        val downloaded = setOf("yt:dl_1")
        val local = setOf("local:ms_42")
        val cached = setOf("yt:cached_1")

        assertEquals(
            listOf("yt:remote_1", "yt:dl_1", "yt:cached_1", "local:ms_42", "sample:ambient"),
            LibraryOrganizer.filterTracks(all, LibraryFilter.ALL, liked, downloaded, local).map { it.id },
        )
        assertEquals(
            listOf("yt:dl_1"),
            LibraryOrganizer.filterTracks(all, LibraryFilter.DOWNLOADED, liked, downloaded, local).map { it.id },
        )
        assertEquals(
            listOf("local:ms_42", "sample:ambient"),
            LibraryOrganizer.filterTracks(all, LibraryFilter.LOCAL, liked, downloaded, local).map { it.id },
        )
        assertEquals(
            listOf("yt:remote_1", "yt:dl_1"),
            LibraryOrganizer.filterTracks(all, LibraryFilter.LIKED, liked, downloaded, local).map { it.id },
        )

        // Offline mode excludes uncached remote tracks while preserving downloaded, local, cached, and sample tracks
        assertEquals(
            listOf("yt:dl_1", "yt:cached_1", "local:ms_42", "sample:ambient"),
            LibraryOrganizer.filterTracks(
                tracks = all,
                filter = LibraryFilter.ALL,
                likedTrackIds = liked,
                downloadedTrackIds = downloaded,
                localTrackIds = local,
                offlineModeOnly = true,
                cachedTrackIds = cached,
            ).map { it.id },
        )

        // Combining LIKED + offlineModeOnly keeps only offline-playable liked tracks
        assertEquals(
            listOf("yt:dl_1"),
            LibraryOrganizer.filterTracks(
                tracks = all,
                filter = LibraryFilter.LIKED,
                likedTrackIds = liked,
                downloadedTrackIds = downloaded,
                localTrackIds = local,
                offlineModeOnly = true,
                cachedTrackIds = cached,
            ).map { it.id },
        )
    }

    @Test
    fun libraryOrganizer_sortsLocaleAwareAccentsAndDateAdded() {
        val zebra = testTrack(id = "t1", title = "Zebra", artistName = "Zed")
        val etoile = testTrack(id = "t2", title = "Étoile", artistName = "Élodie")
        val alpha = testTrack(id = "t3", title = "Alpha", artistName = "Aaron")

        val titleSorted = LibraryOrganizer.sortTracks(
            tracks = listOf(zebra, etoile, alpha),
            sort = LibrarySort.TITLE_AZ,
            locale = Locale.FRENCH,
        )
        assertEquals(listOf("Alpha", "Étoile", "Zebra"), titleSorted.map { it.title })

        val artistSorted = LibraryOrganizer.sortTracks(
            tracks = listOf(zebra, etoile, alpha),
            sort = LibrarySort.ARTIST_AZ,
            locale = Locale.FRENCH,
        )
        assertEquals(listOf("Aaron", "Élodie", "Zed"), artistSorted.map { it.artistName })

        val dateSorted = LibraryOrganizer.sortTracks(
            tracks = listOf(zebra, etoile, alpha),
            sort = LibrarySort.DATE_ADDED,
            addedAtMsByTrackId = mapOf(
                "t1" to 100L,
                "t2" to 500L,
                "t3" to 300L,
            ),
            locale = Locale.US,
        )
        assertEquals(listOf("t2", "t3", "t1"), dateSorted.map { it.id })
    }

    @Test
    fun libraryOrganizer_groupsLocalTracksByFolderWithAggregates() {
        val localTracks = listOf(
            testLocalEntity("1", "Élan", "Music/Studio", "Studio", durationSeconds = 120),
            testLocalEntity("2", "Amber", "Music/Studio", "Studio", durationSeconds = 240),
            testLocalEntity("3", "Dawn", "Download/Jazz", "Jazz", durationSeconds = 300),
        )

        val groups = LibraryOrganizer.groupByFolder(localTracks, locale = Locale.US)
        assertEquals(2, groups.size)
        assertEquals("Jazz", groups[0].folderName)
        assertEquals(1, groups[0].trackCount)
        assertEquals(300, groups[0].totalDurationSeconds)

        assertEquals("Studio", groups[1].folderName)
        assertEquals("Music/Studio", groups[1].folderPath)
        assertEquals(2, groups[1].trackCount)
        assertEquals(360, groups[1].totalDurationSeconds)
        assertEquals(listOf("Amber", "Élan"), groups[1].tracks.map { it.title })
    }

    @Test
    fun localAudioMetadataFormatter_extractsFoldersAndFormatsQualityBadges() {
        val (relPath, relName) = LocalAudioMetadataFormatter.extractFolderPathAndName(
            relativePath = "Music/HiRes/Miles Davis/",
            legacyFilePath = null,
        )
        assertEquals("Music/HiRes/Miles Davis", relPath)
        assertEquals("Miles Davis", relName)

        val (legacyPath, legacyName) = LocalAudioMetadataFormatter.extractFolderPathAndName(
            relativePath = null,
            legacyFilePath = "/storage/emulated/0/Music/Ambient/track.flac",
        )
        assertEquals("storage/emulated/0/Music/Ambient", legacyPath)
        assertEquals("Ambient", legacyName)

        assertEquals(
            "FLAC 24/96",
            LocalAudioMetadataFormatter.formatLocalQualityBadge("audio/flac", 24, 96_000, 0),
        )
        assertEquals(
            "WAV 16/44.1",
            LocalAudioMetadataFormatter.formatLocalQualityBadge("audio/x-wav", 16, 44_100, 0),
        )
        assertEquals(
            "MP3 320k",
            LocalAudioMetadataFormatter.formatLocalQualityBadge("audio/mpeg", 0, 44_100, 320),
        )
        assertEquals(
            "Local AAC",
            LocalAudioMetadataFormatter.formatLocalQualityBadge("audio/mp4", 0, 44_100, 0),
        )
    }

    @Test
    fun offlineDownloadHelpersAndV2BackupMigration_workCleanly() {
        assertEquals("yt_abc_123_live", OfflineDownloadManager.sanitizeFileName("yt:abc/123?live"))
        assertEquals("m4a", OfflineDownloadManager.extensionForMime("audio/mp4"))
        assertEquals("flac", OfflineDownloadManager.extensionForMime("audio/flac"))
        assertEquals("ogg", OfflineDownloadManager.extensionForMime("audio/ogg"))
        assertEquals("mp3", OfflineDownloadManager.extensionForMime("audio/mpeg"))
        assertEquals("webm", OfflineDownloadManager.extensionForMime("audio/webm"))

        val v2Bundle = CadenceBackupBundle(
            format = CadenceBackupBundle.BACKUP_FORMAT_TAG,
            schemaVersion = 2,
        )
        val normalizedV2 = DatabaseBackupManager.validateAndParseBackup(
            DatabaseBackupManager.serializeBundle(v2Bundle),
        ).getOrThrow()
        assertEquals(CadenceDatabase.SCHEMA_VERSION, normalizedV2.schemaVersion)
        assertTrue(normalizedV2.downloadedTracks.isEmpty())
        assertTrue(normalizedV2.localTracks.isEmpty())

        val v3Bundle = CadenceBackupBundle(
            format = CadenceBackupBundle.BACKUP_FORMAT_TAG,
            schemaVersion = CadenceDatabase.SCHEMA_VERSION,
            downloadedTracks = listOf(
                DownloadedTrackEntity(
                    trackId = "sample:ambient",
                    title = "Ambient",
                    artistName = "Cadence",
                    albumTitle = "Samples",
                    localFilePath = "/data/user/0/com.aistudio.cadence/files/offline_tracks/sample_ambient.wav",
                    status = DownloadedTrackEntity.STATUS_COMPLETED,
                    progressPercent = 100,
                ),
            ),
            localTracks = listOf(
                testLocalEntity("local:ms_10", "Local Song", "Music", "Music"),
            ),
        )
        val parsedV3 = DatabaseBackupManager.validateAndParseBackup(
            DatabaseBackupManager.serializeBundle(v3Bundle),
        ).getOrThrow()
        assertEquals(1, parsedV3.downloadedTracks.size)
        assertEquals(1, parsedV3.localTracks.size)
    }
}
