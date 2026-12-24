package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.CadenceBackupBundle
import com.example.data.local.DatabaseBackupManager
import com.example.data.local.LibraryPersistenceRepository
import com.example.data.local.PersistedPreferencesSnapshot
import com.example.data.local.db.CadenceDatabase
import com.example.data.local.db.LyricsCacheEntity
import com.example.data.local.db.PlaybackHistoryEntity
import com.example.data.local.db.PodcastEpisodeEntity
import com.example.data.local.db.PodcastShowEntity
import com.example.data.local.db.toTrackEntity
import com.example.data.lyrics.EmbeddedLyricsExtractor
import com.example.data.lyrics.LyricsParser
import com.example.playback.DspSettings
import com.example.playback.PlaybackPreferencesStore
import com.example.ui.model.LyricsLine
import com.example.ui.model.LyricsSource
import com.example.ui.model.SleepTimerMode
import com.example.ui.model.SleepTimerState
import com.example.ui.model.UiPodcastEpisode
import com.example.ui.model.UiPodcastShow
import com.example.ui.model.UiTrack
import com.example.ui.viewmodel.CadenceShellViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase8FeaturesTest {

    private lateinit var context: Context
    private lateinit var database: CadenceDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, CadenceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun lyricsParser_parsesMultiTimestampsOffsetAndActiveLineLookup() {
        val rawLrc = """
            [ar:Midnight Echo]
            [ti:Neon Skyline]
            [offset:500]
            [00:05.00]First verse
            [00:10.00][00:30.00]Repeated chorus
            [00:20.25]Second verse
        """.trimIndent()

        val doc = LyricsParser.parseLrc(
            rawLrc = rawLrc,
            trackId = "sample:t1",
            title = "Neon Skyline",
            artistName = "Midnight Echo",
            source = LyricsSource.LRCLIB,
        )

        assertTrue(doc.isSynced)
        assertEquals(LyricsSource.LRCLIB, doc.source)
        assertEquals(4, doc.lines.size)
        // offset 500ms shifts timestamps earlier by 500ms
        assertEquals(4_500L, doc.lines[0].timestampMs)
        assertEquals("First verse", doc.lines[0].text)
        assertEquals(9_500L, doc.lines[1].timestampMs)
        assertEquals("Repeated chorus", doc.lines[1].text)
        assertEquals(19_750L, doc.lines[2].timestampMs)
        assertEquals("Second verse", doc.lines[2].text)
        assertEquals(29_500L, doc.lines[3].timestampMs)
        assertEquals("Repeated chorus", doc.lines[3].text)

        assertEquals(-1, LyricsParser.findActiveLineIndex(doc.lines, 1_000L))
        // Lead-in window is +150ms
        assertEquals(0, LyricsParser.findActiveLineIndex(doc.lines, 4_400L))
        assertEquals(1, LyricsParser.findActiveLineIndex(doc.lines, 12_000L))
        assertEquals(3, LyricsParser.findActiveLineIndex(doc.lines, 45_000L))
    }

    @Test
    fun lyricsParser_fallsBackToPlainTextWhenNoTimestampsPresent() {
        val doc = LyricsParser.parseLrc(
            rawLrc = "[ti:Untitled]\nLine one\n\nLine two",
            trackId = "t_plain",
            title = "Untitled",
            artistName = "Artist",
            source = LyricsSource.EMBEDDED_TAG,
        )

        assertFalse(doc.isSynced)
        assertEquals(2, doc.lines.size)
        assertNull(doc.lines[0].timestampMs)
        assertEquals("Line one", doc.lines[0].text)
        assertEquals("Line two", doc.lines[1].text)
        assertEquals(-1, LyricsParser.findActiveLineIndex(listOf(LyricsLine(null, "Line one")), 5_000L))
    }

    @Test
    fun embeddedLyricsExtractor_extractsId3UsltAndSyltAndSidecarLrc() {
        // ID3v2.3 with SYLT (ms timestamps) + USLT plain text
        val syltPayload = ByteArrayOutputStream().apply {
            write(3) // UTF-8
            write("eng".toByteArray(StandardCharsets.US_ASCII))
            write(2) // millisecond time format
            write(1) // lyrics content type
            write(0) // empty null-terminated descriptor
            write("Opening line".toByteArray(StandardCharsets.UTF_8))
            write(0)
            write(int32BE(2500))
            write("Drop line".toByteArray(StandardCharsets.UTF_8))
            write(0)
            write(int32BE(8000))
        }.toByteArray()

        val usltPayload = ByteArrayOutputStream().apply {
            write(3) // UTF-8
            write("eng".toByteArray(StandardCharsets.US_ASCII))
            write(0) // empty descriptor
            write("Opening line\nDrop line".toByteArray(StandardCharsets.UTF_8))
        }.toByteArray()

        val frames = ByteArrayOutputStream().apply {
            write(id3v23Frame("SYLT", syltPayload))
            write(id3v23Frame("USLT", usltPayload))
        }.toByteArray()

        val id3StreamBytes = ByteArrayOutputStream().apply {
            write("ID3".toByteArray(StandardCharsets.US_ASCII))
            write(3) // v2.3
            write(0)
            write(0) // flags
            write(synchsafe(frames.size))
            write(frames)
        }.toByteArray()

        val extracted = EmbeddedLyricsExtractor.extractFromStream(ByteArrayInputStream(id3StreamBytes))
        assertNotNull(extracted)
        val syncedLrc = extracted!!.syncedLrc!!
        assertTrue(syncedLrc.contains("[00:02.50]Opening line"))
        assertTrue(syncedLrc.contains("[00:08.00]Drop line"))
        assertEquals("Opening line\nDrop line", extracted.plainLyrics)

        // Sidecar .lrc test
        val tempDir = File(context.cacheDir, "sidecar_test_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val audioFile = File(tempDir, "midnight.flac").apply { writeText("dummy") }
            val sidecarFile = File(tempDir, "midnight.lrc").apply {
                writeText("[00:01.00]Sidecar hello")
            }
            val sidecar = EmbeddedLyricsExtractor.findSidecarLrc(audioFile)
            assertEquals("[00:01.00]Sidecar hello", sidecar)
            sidecarFile.delete()
            assertNull(EmbeddedLyricsExtractor.findSidecarLrc(audioFile))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun embeddedLyricsExtractor_extractsFlacVorbisCommentAndMp4LyrAtom() {
        // FLAC stream: "fLaC" + metadata block type 4 (VORBIS_COMMENT, last-block bit 0x80 | 4 = 0x84)
        val vendor = "CadenceTest".toByteArray(StandardCharsets.UTF_8)
        val commentEntry = "LYRICS=[00:04.20]Flac synced line".toByteArray(StandardCharsets.UTF_8)
        val vorbisPayload = ByteArrayOutputStream().apply {
            write(int32LE(vendor.size))
            write(vendor)
            write(int32LE(1))
            write(int32LE(commentEntry.size))
            write(commentEntry)
        }.toByteArray()
        val flacBytes = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray(StandardCharsets.US_ASCII))
            write(0x84) // last block + type 4
            write((vorbisPayload.size ushr 16) and 0xFF)
            write((vorbisPayload.size ushr 8) and 0xFF)
            write(vorbisPayload.size and 0xFF)
            write(vorbisPayload)
        }.toByteArray()

        val flacExtracted = EmbeddedLyricsExtractor.extractFromStream(ByteArrayInputStream(flacBytes))
        assertNotNull(flacExtracted)
        assertEquals("[00:04.20]Flac synced line", flacExtracted!!.syncedLrc)

        // MP4/M4A stream: ftyp + moov -> udta -> meta -> ilst -> ©lyr -> data
        val lyricsText = "M4A embedded verse".toByteArray(StandardCharsets.UTF_8)
        val dataAtom = ByteArrayOutputStream().apply {
            write(int32BE(16 + lyricsText.size))
            write("data".toByteArray(StandardCharsets.US_ASCII))
            write(int32BE(1)) // UTF-8 indicator
            write(int32BE(0)) // locale
            write(lyricsText)
        }.toByteArray()
        val lyrAtom = ByteArrayOutputStream().apply {
            write(int32BE(8 + dataAtom.size))
            write(0xA9)
            write("lyr".toByteArray(StandardCharsets.US_ASCII))
            write(dataAtom)
        }.toByteArray()
        val ilstAtom = mp4ContainerAtom("ilst", lyrAtom)
        val metaAtom = ByteArrayOutputStream().apply {
            write(int32BE(12 + ilstAtom.size))
            write("meta".toByteArray(StandardCharsets.US_ASCII))
            write(int32BE(0)) // version/flags
            write(ilstAtom)
        }.toByteArray()
        val udtaAtom = mp4ContainerAtom("udta", metaAtom)
        val moovAtom = mp4ContainerAtom("moov", udtaAtom)
        val ftypAtom = ByteArrayOutputStream().apply {
            write(int32BE(16))
            write("ftypM4A ".toByteArray(StandardCharsets.US_ASCII))
            write(int32BE(0))
        }.toByteArray()
        val mp4Bytes = ByteArrayOutputStream().apply {
            write(ftypAtom)
            write(moovAtom)
        }.toByteArray()

        val mp4Extracted = EmbeddedLyricsExtractor.extractFromStream(ByteArrayInputStream(mp4Bytes))
        assertNotNull(mp4Extracted)
        assertEquals("M4A embedded verse", mp4Extracted!!.plainLyrics)
    }

    @Test
    fun dspSpeedPitchClampingAndSleepTimerAndAutoplayState_behaveCorrectly() {
        val clamped = DspSettings(
            playbackSpeed = 5.0f,
            playbackPitch = 0.1f,
        ).clamped()
        assertEquals(2.0f, clamped.playbackSpeed, 0.001f)
        assertEquals(0.5f, clamped.playbackPitch, 0.001f)

        PlaybackPreferencesStore.setPlaybackSpeed(1.5f)
        PlaybackPreferencesStore.setPlaybackPitch(1.2f)
        PlaybackPreferencesStore.setAutoplayEnabled(true)
        assertEquals(1.5f, PlaybackPreferencesStore.state.value.dsp.playbackSpeed, 0.001f)
        assertEquals(1.2f, PlaybackPreferencesStore.state.value.dsp.playbackPitch, 0.001f)
        assertTrue(PlaybackPreferencesStore.state.value.autoplayEnabled)

        assertFalse(SleepTimerState().isActive)
        assertTrue(SleepTimerState(mode = SleepTimerMode.COUNTDOWN, remainingSeconds = 900, totalMinutes = 15).isActive)
        assertTrue(SleepTimerState(mode = SleepTimerMode.END_OF_TRACK).isActive)

        // Reset shared singleton store
        PlaybackPreferencesStore.setPlaybackSpeed(1.0f)
        PlaybackPreferencesStore.setPlaybackPitch(1.0f)
        PlaybackPreferencesStore.setAutoplayEnabled(false)
    }

    @Test
    fun listeningStatsAndLocalRadioQueue_rankTopItemsAndSimilarTracks() {
        val sampleTracks = FakeCatalogRepository.tracks
        val t1 = sampleTracks[0].toTrackEntity().copy(playCount = 5)
        val t2 = sampleTracks[1].toTrackEntity().copy(playCount = 2)
        val history = listOf(
            PlaybackHistoryEntity(id = 1, trackId = t1.id, title = t1.title, artistName = t1.artistName, playedAtMs = 3000L, listenedSeconds = 200),
            PlaybackHistoryEntity(id = 2, trackId = t2.id, title = t2.title, artistName = t2.artistName, playedAtMs = 2000L, listenedSeconds = 180),
        )

        val stats = LibraryPersistenceRepository.computeListeningStats(
            history = history,
            tracksById = mapOf(t1.id to t1, t2.id to t2),
        )
        assertEquals(7, stats.totalPlays)
        assertTrue(stats.totalListenedSeconds >= 380)
        assertEquals(t1.id, stats.topTracks.first().trackId)
        assertEquals(5, stats.topTracks.first().playCount)
        assertFalse(stats.topArtists.isEmpty())
        assertEquals(2, stats.recentHistory.size)

        val seed = sampleTracks.first()
        val podcastEp = FakeCatalogRepository.podcastEpisodes.first().toUiTrack()
        val sameArtistDiffAlbum = UiTrack(
            id = "extra_same_artist",
            title = "Same Artist Bonus",
            artistId = seed.artistId,
            artistName = seed.artistName,
            albumId = "other_album",
            albumTitle = "Other Album",
            durationSeconds = 210,
            artworkRes = seed.artworkRes,
            year = 2020,
        )
        val radio = CadenceShellViewModel.buildLocalRadioQueue(
            seed = seed,
            catalogTracks = sampleTracks + sameArtistDiffAlbum + podcastEp,
        )
        assertTrue(radio.none { it.id == seed.id })
        assertTrue(radio.none { it.isPodcastEpisode })
        assertTrue(radio.any { it.id == "extra_same_artist" })
        // Same-artist tracks should rank ahead of unrelated artists
        assertEquals(seed.artistId, radio.first().artistId)
    }

    @Test
    fun roomV5PodcastAndLyricsDaosAndBackupRoundTrip_persistAndAutoMarkPlayedAt95Percent() = runBlocking {
        val repo = LibraryPersistenceRepository(database)
        val show = UiPodcastShow(
            id = "show_1",
            title = "Sound Craft",
            host = "Elena Vance",
            artworkRes = FakeCatalogRepository.tracks.first().artworkRes,
            description = "Deep audio engineering chats.",
            episodeCount = 1,
            preferredSpeed = 1.25f,
        )
        val episode = UiPodcastEpisode(
            id = "ep_1",
            showId = "show_1",
            showTitle = "Sound Craft",
            title = "Episode 1: Mastering",
            durationSeconds = 1000,
            artworkRes = FakeCatalogRepository.tracks.first().artworkRes,
        )

        repo.upsertPodcastShowAndEpisodes(show, listOf(episode))
        repo.setPodcastShowSubscribed("show_1", true)
        repo.setPodcastShowSpeed("show_1", 1.5f)
        repo.setPodcastShowAutoDownload("show_1", true)

        // Progress below 95% keeps resume position and isPlayed=false
        repo.updatePodcastEpisodeProgress("ep_1", positionMs = 500_000L, durationMs = 1_000_000L)
        val midEpisode = database.podcastDao().getEpisodeById("ep_1")!!
        assertEquals(500_000L, midEpisode.resumePositionMs)
        assertFalse(midEpisode.isPlayed)

        // Progress >= 95% auto-marks isPlayed=true and resets resume position to 0
        repo.updatePodcastEpisodeProgress("ep_1", positionMs = 960_000L, durationMs = 1_000_000L)
        val finishedEpisode = database.podcastDao().getEpisodeById("ep_1")!!
        assertTrue(finishedEpisode.isPlayed)
        assertEquals(0L, finishedEpisode.resumePositionMs)

        val storedShow = database.podcastDao().getShowById("show_1")!!
        assertTrue(storedShow.isSubscribed)
        assertEquals(1.5f, storedShow.preferredSpeed, 0.001f)
        assertTrue(storedShow.autoDownloadEnabled)

        database.lyricsCacheDao().upsert(
            LyricsCacheEntity(
                trackId = "sample:t1",
                title = "Neon Skyline",
                artistName = "Midnight Echo",
                source = "LRCLIB",
                syncedLrc = "[00:05.00]Hello",
                fetchedAtMs = 123456L,
            ),
        )
        assertEquals("[00:05.00]Hello", database.lyricsCacheDao().getByTrackId("sample:t1")?.syncedLrc)

        // Backup v4 normalization & v5 round-trip
        val v4Bundle = CadenceBackupBundle(
            format = CadenceBackupBundle.BACKUP_FORMAT_TAG,
            schemaVersion = 4,
            tracks = listOf(FakeCatalogRepository.tracks.first().toTrackEntity(isLiked = true)),
        )
        val parsedV4 = DatabaseBackupManager.validateAndParseBackup(
            DatabaseBackupManager.serializeBundle(v4Bundle),
        ).getOrThrow()
        assertEquals(CadenceDatabase.SCHEMA_VERSION, parsedV4.schemaVersion)
        assertTrue(parsedV4.podcastShows.isEmpty())
        assertTrue(parsedV4.lyricsCache.isEmpty())

        val exportedJson = DatabaseBackupManager.exportToJson(
            db = database,
            preferences = PersistedPreferencesSnapshot(
                podcastsTabEnabled = true,
                autoplayEnabled = true,
                playbackSpeed = 1.5f,
                playbackPitch = 1.1f,
            ),
        )
        val parsedV5 = DatabaseBackupManager.validateAndParseBackup(exportedJson).getOrThrow()
        assertEquals(1, parsedV5.podcastShows.size)
        assertEquals(1, parsedV5.podcastEpisodes.size)
        assertEquals(1, parsedV5.lyricsCache.size)
        assertEquals(true, parsedV5.preferences?.autoplayEnabled)
        assertEquals(1.5f, parsedV5.preferences?.playbackSpeed ?: 0f, 0.001f)
    }

    @Test
    fun migration4To5_createsPodcastAndLyricsTablesSafely() {
        val dbFile = File(context.cacheDir, "migration_4_5_test.db").apply { delete() }
        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `playlists` (`id` TEXT NOT NULL PRIMARY KEY, `title` TEXT NOT NULL)")
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        )
        try {
            val sqliteDb = openHelper.writableDatabase
            CadenceDatabase.MIGRATION_4_5.migrate(sqliteDb)

            sqliteDb.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('podcast_shows','podcast_episodes','lyrics_cache')").use { cursor ->
                val tables = mutableSetOf<String>()
                while (cursor.moveToNext()) {
                    tables += cursor.getString(0)
                }
                assertEquals(setOf("podcast_shows", "podcast_episodes", "lyrics_cache"), tables)
            }
        } finally {
            openHelper.close()
            dbFile.delete()
        }
    }

    @Test
    fun migration5To6_addsEnclosureColumnsAndPersistsPlaybackUri() = runBlocking {
        val dbFile = File(context.cacheDir, "migration_5_6_test.db").apply { delete() }
        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        CadenceDatabase.MIGRATION_4_5.migrate(db)
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        )
        try {
            val sqliteDb = openHelper.writableDatabase
            CadenceDatabase.MIGRATION_5_6.migrate(sqliteDb)
            sqliteDb.query("PRAGMA table_info(`podcast_episodes`)").use { cursor ->
                val cols = mutableSetOf<String>()
                val nameIdx = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) {
                    cols += cursor.getString(nameIdx)
                }
                assertTrue("enclosure_url" in cols)
                assertTrue("enclosure_mime_type" in cols)
                assertTrue("feed_url" in cols)
            }
        } finally {
            openHelper.close()
            dbFile.delete()
        }

        val repo = LibraryPersistenceRepository(database)
        val show = UiPodcastShow(
            id = "rss_show:abc123",
            title = "Audio Engineering Show",
            host = "Host",
            artworkRes = FakeCatalogRepository.tracks.first().artworkRes,
            description = "RSS: https://example.com/feed.xml",
        )
        val episode = UiPodcastEpisode(
            id = "rss_ep:ep999",
            showId = "rss_show:abc123",
            showTitle = "Audio Engineering Show",
            title = "Episode 999",
            durationSeconds = 1800,
            artworkRes = FakeCatalogRepository.tracks.first().artworkRes,
            enclosureUrl = "https://cdn.example.com/ep999.mp3",
            enclosureMimeType = "audio/mpeg",
            feedUrl = "https://example.com/feed.xml",
        )
        repo.upsertPodcastShowAndEpisodes(show, listOf(episode))
        val stored = database.podcastDao().getEpisodeById("rss_ep:ep999")
        assertEquals("https://cdn.example.com/ep999.mp3", stored?.enclosureUrl)
        assertEquals("https://example.com/feed.xml", stored?.feedUrl)
    }

    private fun int32BE(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun int32LE(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )

    private fun synchsafe(value: Int): ByteArray = byteArrayOf(
        ((value ushr 21) and 0x7F).toByte(),
        ((value ushr 14) and 0x7F).toByte(),
        ((value ushr 7) and 0x7F).toByte(),
        (value and 0x7F).toByte(),
    )

    private fun id3v23Frame(id: String, payload: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(id.toByteArray(StandardCharsets.US_ASCII))
        write(int32BE(payload.size))
        write(0)
        write(0)
        write(payload)
    }.toByteArray()

    private fun mp4ContainerAtom(type: String, child: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(int32BE(8 + child.size))
        write(type.toByteArray(StandardCharsets.US_ASCII))
        write(child)
    }.toByteArray()
}
