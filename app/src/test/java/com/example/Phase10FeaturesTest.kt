package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.fake.FakeCatalogRepository
import com.example.data.local.DatabaseBackupManager
import com.example.data.local.PersistedPreferencesSnapshot
import com.example.data.local.PreferencesRepository
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.diagnostics.DiagnosticsReportBuilder
import com.example.playback.AndroidAutoCatalogData
import com.example.playback.AndroidAutoLibraryTree
import com.example.playback.PlaybackPreferencesStore
import com.example.security.KeystoreTokenVault
import com.example.security.SecretCipher
import com.example.ui.licenses.LicenseEcosystem
import com.example.ui.licenses.LicensesCatalog
import com.example.ui.model.UiTrack
import com.example.updater.ExtractorRulesManager
import com.example.updater.ExtractorRulesManifest
import com.example.updater.ReleaseUpdater
import com.example.widget.CadenceWidgetProvider
import com.example.widget.CadenceWidgetStateStore
import com.example.widget.WidgetPlaybackState
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase10FeaturesTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        CadenceDiagnosticsLog.clear()
        CadenceWidgetStateStore.clear(context)
    }

    @Test
    fun androidAutoLibraryTree_buildsMusicCategoriesAndIsolatesPodcasts() {
        val musicTrack = FakeCatalogRepository.tracks.first().copy(
            id = "ytm:auto_song_1",
            title = "Neon Skyline",
            artistName = "Kestrel",
            albumTitle = "Night Run",
            isPodcastEpisode = false,
        )
        val podcastEpisode = UiTrack(
            id = "sample_pod:ep1",
            title = "Audio Engineering Deep Dive Podcast",
            artistId = "pod_host",
            artistName = "Pod Host",
            albumId = "pod_show",
            albumTitle = "Pod Show",
            durationSeconds = 1800,
            artworkRes = musicTrack.artworkRes,
            isPodcastEpisode = true,
            podcastShowId = "pod_show",
        )
        val catalog = AndroidAutoCatalogData(
            tracks = listOf(musicTrack, podcastEpisode),
            albums = FakeCatalogRepository.albums,
            artists = FakeCatalogRepository.artists,
            playlists = FakeCatalogRepository.playlists,
        )
        val uriBuilder: (String) -> Uri = { id -> Uri.parse("cadence://stream/track/$id") }

        val rootItem = AndroidAutoLibraryTree.buildRootItem(context)
        assertEquals(AndroidAutoLibraryTree.ROOT_ID, rootItem.mediaId)
        assertTrue(rootItem.mediaMetadata.isBrowsable == true)

        val rootChildren = AndroidAutoLibraryTree.getChildren(
            context = context,
            parentId = AndroidAutoLibraryTree.ROOT_ID,
            page = 0,
            pageSize = 20,
            catalog = catalog,
            virtualUriBuilder = uriBuilder,
        )
        val rootIds = rootChildren.map { it.mediaId }
        assertEquals(
            listOf(
                AndroidAutoLibraryTree.NODE_QUICK_PICKS,
                AndroidAutoLibraryTree.NODE_SONGS,
                AndroidAutoLibraryTree.NODE_PLAYLISTS,
                AndroidAutoLibraryTree.NODE_ALBUMS,
                AndroidAutoLibraryTree.NODE_ARTISTS,
                AndroidAutoLibraryTree.NODE_FEATURED,
            ),
            rootIds,
        )

        val songs = AndroidAutoLibraryTree.getChildren(
            context = context,
            parentId = AndroidAutoLibraryTree.NODE_SONGS,
            page = 0,
            pageSize = 20,
            catalog = catalog,
            virtualUriBuilder = uriBuilder,
        )
        assertEquals(1, songs.size)
        assertEquals("ytm:auto_song_1", songs.first().mediaId)

        val resolvedItem = AndroidAutoLibraryTree.getItem(
            context = context,
            mediaId = "ytm:auto_song_1",
            catalog = catalog,
            virtualUriBuilder = uriBuilder,
        )
        assertNotNull(resolvedItem)
        assertEquals("Neon Skyline", resolvedItem?.mediaMetadata?.title?.toString())

        // Podcast episodes must never resolve via Android Auto music item/search lookups
        assertNull(
            AndroidAutoLibraryTree.getItem(
                context = context,
                mediaId = "sample_pod:ep1",
                catalog = catalog,
                virtualUriBuilder = uriBuilder,
            ),
        )
        val podcastSearch = AndroidAutoLibraryTree.search(
            query = "Podcast",
            page = 0,
            pageSize = 10,
            catalog = catalog,
            virtualUriBuilder = uriBuilder,
        )
        assertTrue(podcastSearch.isEmpty())

        val musicSearch = AndroidAutoLibraryTree.search(
            query = "Neon",
            page = 0,
            pageSize = 10,
            catalog = catalog,
            virtualUriBuilder = uriBuilder,
        )
        assertEquals(1, musicSearch.size)
        assertEquals("ytm:auto_song_1", musicSearch.first().mediaId)
    }

    @Test
    fun widgetStateStoreAndProvider_roundTripAndBuildRemoteViews() {
        val state = WidgetPlaybackState(
            trackId = "ytm:w1",
            title = "Midnight Echoes",
            artist = "Nadia Thorne",
            albumTitle = "Afterglow",
            qualityLabel = "Opus 160 kbps",
            isPlaying = true,
        )
        CadenceWidgetStateStore.save(context, state)
        val loaded = CadenceWidgetStateStore.load(context)
        assertEquals("ytm:w1", loaded.trackId)
        assertEquals("Midnight Echoes", loaded.title)
        assertEquals("Nadia Thorne", loaded.artist)
        assertEquals("Opus 160 kbps", loaded.qualityLabel)
        assertTrue(loaded.isPlaying)

        val remoteViews = CadenceWidgetProvider.buildRemoteViews(context, loaded)
        assertNotNull(remoteViews)
        assertEquals(R.layout.widget_cadence_player, remoteViews.layoutId)

        CadenceWidgetStateStore.clear(context)
        val cleared = CadenceWidgetStateStore.load(context)
        assertNull(cleared.trackId)
        assertFalse(cleared.isPlaying)
    }

    @Test
    fun keystoreTokenVaultAndDiagnosticsRedaction_protectSensitiveSecrets() {
        val deterministicCipher = object : SecretCipher {
            override fun encrypt(plaintext: String): String = "enc:${plaintext.reversed()}"
            override fun decrypt(encoded: String): String = encoded.removePrefix("enc:").reversed()
        }
        val vault = KeystoreTokenVault(context, deterministicCipher)
        vault.clearAll()

        vault.putSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN, "secret_provider_token_987")
        vault.putSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_LABEL, "Authorized Studio")
        assertTrue(vault.hasSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN))
        assertEquals("secret_provider_token_987", vault.getSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_TOKEN))
        assertEquals("Authorized Studio", vault.getSecret(KeystoreTokenVault.KEY_LICENSED_PROVIDER_LABEL))

        val rawOnDisk = File(context.filesDir, KeystoreTokenVault.VAULT_FILE_NAME).readText(Charsets.UTF_8)
        assertFalse(rawOnDisk.contains("secret_provider_token_987"))

        val redacted = CadenceDiagnosticsLog.redactSensitive(
            "POST api_sig=deadbeef1234 sk=mysession99 cookie=secretVal Bearer eyJhbGciOiJIUzI1NiJ9",
        )
        assertFalse(redacted.contains("deadbeef1234"))
        assertFalse(redacted.contains("mysession99"))
        assertFalse(redacted.contains("secretVal"))
        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(redacted.contains("[REDACTED]"))

        vault.clearAll()
    }

    @Test
    fun releaseUpdater_parsesVersionsChecksumsAndSigningFingerprint() {
        assertTrue(ReleaseUpdater.isNewerVersion("v0.2.0", "0.1.0"))
        assertTrue(ReleaseUpdater.isNewerVersion("1.0.0", "0.9.9"))
        assertFalse(ReleaseUpdater.isNewerVersion("v0.1.0", "0.1.0"))
        assertFalse(ReleaseUpdater.isNewerVersion("0.0.9", "0.1.0"))

        val fakeHash = "a".repeat(64)
        val notes = """
            Release highlights:
            $fakeHash  cadence-release.apk
            Signing-Cert-SHA256: AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89
        """.trimIndent()

        assertEquals(
            fakeHash,
            ReleaseUpdater.parseSha256FromReleaseNotesOrChecksums("cadence-release.apk", notes),
        )
        assertEquals(
            "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
            ReleaseUpdater.parseSigningFingerprintFromNotes(notes),
        )
    }

    @Test
    fun extractorRulesManager_validatesCanonicalChecksumAndRejectsTampering() {
        val manager = ExtractorRulesManager(context)
        manager.resetToBundledDefaults()

        val validBase = ExtractorRulesManifest(
            extractorId = "authorized_provider_policy",
            bundleVersion = 20261202,
            schemaVersion = "1.0.0",
            updatedAtIso = "2026-12-02T00:00:00Z",
            clientName = "CADENCE_OFFICIAL",
            clientVersion = "0.1.0",
            audioItagPreference = listOf(251, 250, 140),
            signatureParamKeys = emptyList(),
            streamUrlHosts = listOf("audio.licensed-catalog.example", "cdn.licensed-catalog.example"),
        )
        val validSigned = validBase.copy(sha256 = ExtractorRulesManager.computeCanonicalSha256(validBase))
        assertTrue(manager.verifyDescriptorChecksum(validSigned))
        assertTrue(manager.applyVerifiedManifest(validSigned).isSuccess)
        assertEquals(20261202, manager.currentManifest().bundleVersion)

        val tampered = validSigned.copy(audioItagPreference = listOf(999))
        assertFalse(manager.verifyDescriptorChecksum(tampered))
        assertTrue(manager.applyVerifiedManifest(tampered).isFailure)
        assertEquals(20261202, manager.currentManifest().bundleVersion)

        manager.resetToBundledDefaults()
    }

    @Test
    fun diagnosticsReportBuilderAndLicensesCatalog_coverAllRequiredMetadata() {
        CadenceDiagnosticsLog.init(context)
        CadenceDiagnosticsLog.info("Test", "Diagnostics initialized with api_sig=secret999")

        val snapshot = DiagnosticsReportBuilder.collect(
            context = context,
            extractorRulesVersion = 20261201,
        )
        assertEquals(BuildConfig.VERSION_NAME, snapshot.appVersion)
        assertEquals(20261201, snapshot.extractorRulesVersion)

        val exportedJson = DiagnosticsReportBuilder.serializeBundleJson(snapshot)
        assertTrue(exportedJson.contains("app_version"))
        assertTrue(exportedJson.contains("rust_ffi_status"))
        assertFalse(exportedJson.contains("secret999"))
        assertTrue(exportedJson.contains("[REDACTED]"))

        val ecosystems = LicensesCatalog.entries.map { it.ecosystem }.toSet()
        assertTrue(LicenseEcosystem.PROJECT in ecosystems)
        assertTrue(LicenseEcosystem.ANDROID in ecosystems)
        assertTrue(LicenseEcosystem.PYTHON in ecosystems)
        assertTrue(LicenseEcosystem.RUST in ecosystems)
        assertTrue(
            LicensesCatalog.entries.any {
                it.name.contains("ViMusic", ignoreCase = true) && it.licenseName.contains("GPL-3.0")
            },
        )
    }

    @Test
    fun phase10Preferences_defaultOffAndBackwardsCompatibleWithLegacyBackup() = runTest {
        val defaults = PersistedPreferencesSnapshot()
        assertEquals("cadence-audio/cadence", defaults.updaterRepoSlug)

        val prefsRepo = PreferencesRepository(context)
        val json = Json { ignoreUnknownKeys = true }
        val custom = PersistedPreferencesSnapshot(
            updaterRepoSlug = "custom-org/cadence-fork",
        )
        val roundTripped = json.decodeFromString<PersistedPreferencesSnapshot>(json.encodeToString(custom))
        assertEquals("custom-org/cadence-fork", roundTripped.updaterRepoSlug)

        prefsRepo.applySnapshotToRuntimeStore(roundTripped)
        assertEquals("custom-org/cadence-fork", PlaybackPreferencesStore.state.value.updaterRepoSlug)

        val legacyJson = """
            {
              "format": "cadence_db_backup",
              "schema_version": 4,
              "app_version": "0.1.0",
              "exported_at_ms": 1700000000000,
              "preferences": {
                "podcastsTabEnabled": false,
                "ytMusicSyncEnabled": true
              }
            }
        """.trimIndent()
        val restored = DatabaseBackupManager.validateAndParseBackup(legacyJson).getOrThrow()
        assertFalse(restored.preferences?.podcastsTabEnabled == true)

        // Reset runtime defaults
        prefsRepo.applySnapshotToRuntimeStore(PersistedPreferencesSnapshot())
    }
}
