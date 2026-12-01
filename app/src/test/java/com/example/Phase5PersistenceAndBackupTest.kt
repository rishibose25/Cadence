package com.example

import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.BackupValidationException
import com.example.data.local.CadenceBackupBundle
import com.example.data.local.DatabaseBackupManager
import com.example.data.local.PersistedPreferencesSnapshot
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.PlaybackHistoryEntity
import com.example.data.local.db.PlaybackSessionEntity
import com.example.data.local.db.SearchHistoryEntity
import com.example.data.local.db.toQueueItemEntity
import com.example.data.local.db.toRepeatModeOrDefault
import com.example.data.local.db.toSavedAlbumEntity
import com.example.data.local.db.toStoredName
import com.example.data.local.db.toTrackEntity
import com.example.data.local.db.toUiTrack
import com.example.playback.EqPreset
import com.example.playback.PlaybackPreferencesStore
import com.example.ui.model.RepeatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase5PersistenceAndBackupTest {

    @Test
    fun backupRoundTrip_preservesLibraryQueueAndPreferences() {
        val sampleTracks = FakeCatalogRepository.tracks.take(2)
        val bundle = CadenceBackupBundle(
            format = CadenceBackupBundle.BACKUP_FORMAT_TAG,
            schemaVersion = CadenceDatabase.SCHEMA_VERSION,
            appVersion = "1.0",
            exportedAtEpochMs = 1_700_000_000_000L,
            tracks = sampleTracks.mapIndexed { idx, t -> t.toTrackEntity(isLiked = idx == 0, addedAtMs = 100L + idx) },
            savedAlbums = listOf(FakeCatalogRepository.albums.first().toSavedAlbumEntity(200L)),
            queue = sampleTracks.mapIndexed { idx, t -> t.toQueueItemEntity(idx, 300L) },
            session = PlaybackSessionEntity(
                currentIndex = 1,
                positionMs = 42_500L,
                repeatMode = RepeatMode.ALL.toStoredName(),
                wasPlaying = true,
                updatedAtMs = 400L,
            ),
            searchHistory = listOf(SearchHistoryEntity(query = "Midnight Echo", searchedAtMs = 500L)),
            playbackHistory = listOf(
                PlaybackHistoryEntity(
                    id = 1L,
                    trackId = sampleTracks.first().id,
                    title = sampleTracks.first().title,
                    artistName = sampleTracks.first().artistName,
                    playedAtMs = 600L,
                    listenedSeconds = 210,
                ),
            ),
            preferences = PersistedPreferencesSnapshot(
                podcastsTabEnabled = true,
                songCacheMaxMb = 1024,
                imageCacheMaxMb = 256,
                eqEnabled = true,
                eqPreset = EqPreset.ACOUSTIC.serializedName,
            ),
        )

        val serialized = DatabaseBackupManager.serializeBundle(bundle)
        val parsed = DatabaseBackupManager.validateAndParseBackup(serialized).getOrThrow()

        assertEquals(CadenceDatabase.SCHEMA_VERSION, parsed.schemaVersion)
        assertEquals(2, parsed.tracks.size)
        assertTrue(parsed.tracks.first().isLiked)
        assertEquals(1, parsed.savedAlbums.size)
        assertEquals(2, parsed.queue.size)
        assertEquals(42_500L, parsed.session?.positionMs)
        assertEquals(1, parsed.playbackHistory.size)
        assertEquals(1024, parsed.preferences?.songCacheMaxMb)
        assertEquals(true, parsed.preferences?.podcastsTabEnabled)
    }

    @Test
    fun backupValidation_normalizesV1SchemaToCurrent() {
        val v1Bundle = CadenceBackupBundle(
            format = CadenceBackupBundle.BACKUP_FORMAT_TAG,
            schemaVersion = 1,
            tracks = listOf(FakeCatalogRepository.tracks.first().toTrackEntity(isLiked = true)),
        )
        val raw = DatabaseBackupManager.serializeBundle(v1Bundle)
        val parsed = DatabaseBackupManager.validateAndParseBackup(raw).getOrThrow()

        assertEquals(CadenceDatabase.SCHEMA_VERSION, parsed.schemaVersion)
        assertEquals(1, parsed.tracks.size)
        assertTrue(parsed.playbackHistory.isEmpty())
    }

    @Test
    fun backupValidation_rejectsEmptyMalformedWrongTagAndFutureSchema() {
        val emptyResult = DatabaseBackupManager.validateAndParseBackup("   ")
        assertTrue(emptyResult.exceptionOrNull() is BackupValidationException)

        val corruptResult = DatabaseBackupManager.validateAndParseBackup("{ not valid json")
        assertTrue(corruptResult.exceptionOrNull() is BackupValidationException)

        val wrongTag = DatabaseBackupManager.serializeBundle(
            CadenceBackupBundle(format = "other_app_backup", schemaVersion = 2),
        )
        assertTrue(DatabaseBackupManager.validateAndParseBackup(wrongTag).exceptionOrNull() is BackupValidationException)

        val zeroVersion = DatabaseBackupManager.serializeBundle(
            CadenceBackupBundle(format = CadenceBackupBundle.BACKUP_FORMAT_TAG, schemaVersion = 0),
        )
        assertTrue(DatabaseBackupManager.validateAndParseBackup(zeroVersion).exceptionOrNull() is BackupValidationException)

        val futureVersion = DatabaseBackupManager.serializeBundle(
            CadenceBackupBundle(format = CadenceBackupBundle.BACKUP_FORMAT_TAG, schemaVersion = 99),
        )
        assertTrue(DatabaseBackupManager.validateAndParseBackup(futureVersion).exceptionOrNull() is BackupValidationException)
    }

    @Test
    fun entityMappers_preserveTrackQueueAlbumAndRepeatFields() {
        val original = FakeCatalogRepository.tracks.first().copy(
            id = "local:flac_01",
            qualityLabel = "Local FLAC",
            isExplicit = true,
        )
        val entity = original.toTrackEntity(isLiked = true, addedAtMs = 1234L)
        assertEquals("local", entity.source)
        assertEquals("flac_01", entity.sourceId)
        assertEquals("song", entity.resultType)
        assertTrue(entity.isLiked)

        val mappedBack = entity.toUiTrack()
        assertEquals(original.id, mappedBack.id)
        assertEquals(original.title, mappedBack.title)
        assertEquals(original.qualityLabel, mappedBack.qualityLabel)
        assertEquals(original.isExplicit, mappedBack.isExplicit)

        val queueItem = original.toQueueItemEntity(positionIndex = 3, addedAtMs = 5678L)
        val queueTrack = queueItem.toUiTrack()
        assertEquals(original.id, queueTrack.id)
        assertEquals(4, queueTrack.trackNumber)

        val album = FakeCatalogRepository.albums.first()
        val savedAlbum = album.toSavedAlbumEntity(999L)
        assertEquals(album.id, savedAlbum.albumId)
        assertEquals(album.title, savedAlbum.title)

        assertEquals(RepeatMode.ONE, RepeatMode.ONE.toStoredName().toRepeatModeOrDefault())
        assertEquals(RepeatMode.OFF, "UNKNOWN_MODE".toRepeatModeOrDefault())
    }

    @Test
    fun persistedPreferences_clampCacheLimitsAndDspBounds() {
        PlaybackPreferencesStore.setCacheLimits(songMaxMb = 16_000, imageMaxMb = 4)
        val state = PlaybackPreferencesStore.state.value
        assertEquals(4096, state.songCacheMaxMb)
        assertEquals(32, state.imageCacheMaxMb)

        val dsp = PersistedPreferencesSnapshot(
            eqEnabled = true,
            eqPreset = EqPreset.ELECTRONIC.serializedName,
            bandGainsDb = listOf(40f, -40f, 3f),
            bassBoostDb = 99f,
            preampDb = -99f,
            crossfadeSeconds = 60,
        ).toDspSettings()

        assertEquals(10, dsp.bandGainsDb.size)
        assertEquals(12f, dsp.bandGainsDb[0], 0.001f)
        assertEquals(-12f, dsp.bandGainsDb[1], 0.001f)
        assertEquals(12f, dsp.bassBoostDb, 0.001f)
        assertEquals(-12f, dsp.preampDb, 0.001f)
        assertEquals(12, dsp.crossfadeSeconds)
    }
}
