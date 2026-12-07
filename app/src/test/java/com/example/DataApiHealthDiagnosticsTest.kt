package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.example.data.contract.HealthResponseDto
import com.example.diagnostics.DataApiDiagnosticsInfo
import com.example.diagnostics.DiagnosticsReportBuilder
import com.example.diagnostics.DiagnosticsSnapshot
import com.example.ui.screens.DiagnosticsScreen
import com.example.ui.theme.CadenceTheme
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DataApiHealthDiagnosticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun healthResponseWithDataApiBlockDecodesAndMapsToDiagnosticsInfo() {
        val raw = """
            {
              "status": "ok",
              "service": "cadence-backend",
              "version": "0.2.0",
              "contract_version": "1.0.0",
              "music_filter_active": true,
              "database_configured": false,
              "redis_configured": true,
              "data_api": {
                "enabled": true,
                "configured": true,
                "provider_status": "active",
                "circuit_state": "closed",
                "search_primary": "innertube",
                "quota_estimate": {
                  "window_date_pt": "2026-12-06",
                  "resets_at_utc": "2026-12-07T08:00:00Z",
                  "general_used": 42,
                  "general_limit": 10000,
                  "podcast_job_reserved": 1500,
                  "search_used": 3,
                  "search_limit": 100,
                  "search_user_reserved": 80
                },
                "last_error": null,
                "last_error_code": null,
                "last_error_at": null,
                "metadata_oldest_age_seconds": 7200,
                "metadata_newest_age_seconds": 45,
                "cached_entries_count": 128
              }
            }
        """.trimIndent()

        val decoded = json.decodeFromString<HealthResponseDto>(raw)
        assertNotNull(decoded.dataApi)
        val info = DataApiDiagnosticsInfo.fromHealth(decoded)
        assertTrue(info.backendReachable)
        assertTrue(info.enabled)
        assertEquals("active", info.providerStatus)
        assertEquals(42, info.generalUsed)
        assertEquals(10000, info.generalLimit)
        assertEquals(3, info.searchUsed)
        assertEquals(100, info.searchLimit)
        assertEquals(7200L, info.metadataOldestAgeSeconds)
        assertEquals(45L, info.metadataNewestAgeSeconds)
        assertEquals(128, info.cachedEntriesCount)
        assertNull(info.lastError)
    }

    @Test
    fun diagnosticsExportRedactsAccidentalApiKeyInErrorString() {
        val fakeKey = "AIzaSyFakeSecretMustNeverLeakIntoExport1234"
        val info = DataApiDiagnosticsInfo.unreachable("HTTP 400 key=$fakeKey")
        val snapshot = DiagnosticsSnapshot(
            generatedAtEpochMs = 1_700_000_000_000L,
            appVersion = "1.0.0",
            versionCode = 1,
            gitCommit = "abc1234",
            buildId = "test",
            contractVersion = "1.0.0",
            apiLevel = 35,
            androidRelease = "15",
            manufacturer = "Google",
            model = "Pixel",
            supportedAbis = listOf("arm64-v8a"),
            aaudioExclusiveSupported = true,
            proAudioFeature = true,
            hardwareSampleRateHz = 48000,
            framesPerBuffer = 192,
            usbDacConnected = false,
            usbBitPerfectSupported = false,
            rustFfiStatus = "Not bundled",
            activeEngineRoute = "ExoPlayer HTTPS Audio",
            activeQualityLabel = "High",
            batteryOptimizationExempt = true,
            extractorRulesVersion = 1,
            audioDecoders = emptyList(),
            recentLogs = emptyList(),
            dataApiStatus = info,
        )

        val serialized = DiagnosticsReportBuilder.serializeBundleJson(snapshot)
        assertFalse(serialized.contains(fakeKey))
        assertTrue(serialized.contains("data_api_status"))
        assertTrue(serialized.contains("unreachable"))
    }

    @Test
    fun diagnosticsScreenDisplaysDataApiProviderStatusQuotaAgesAndLastError() {
        val snapshot = DiagnosticsSnapshot(
            generatedAtEpochMs = 1_700_000_000_000L,
            appVersion = "1.0.0",
            versionCode = 1,
            gitCommit = "abc1234",
            buildId = "test",
            contractVersion = "1.0.0",
            apiLevel = 35,
            androidRelease = "15",
            manufacturer = "Google",
            model = "Pixel",
            supportedAbis = listOf("arm64-v8a"),
            aaudioExclusiveSupported = true,
            proAudioFeature = true,
            hardwareSampleRateHz = 48000,
            framesPerBuffer = 192,
            usbDacConnected = false,
            usbBitPerfectSupported = false,
            rustFfiStatus = "Not bundled",
            activeEngineRoute = "ExoPlayer HTTPS Audio",
            activeQualityLabel = "High",
            batteryOptimizationExempt = true,
            extractorRulesVersion = 1,
            audioDecoders = emptyList(),
            recentLogs = emptyList(),
            dataApiStatus = DataApiDiagnosticsInfo(
                backendReachable = true,
                enabled = false,
                configured = true,
                providerStatus = "degraded_fallback",
                circuitState = "open_quota_exceeded",
                searchPrimary = "innertube",
                windowDatePt = "2026-12-06",
                resetsAtUtc = "2026-12-07T08:00:00Z",
                generalUsed = 10000,
                generalLimit = 10000,
                podcastJobReserved = 1500,
                searchUsed = 14,
                searchLimit = 100,
                searchUserReserved = 80,
                lastError = "Quota exceeded; serving stale cache",
                lastErrorCode = "quotaExceeded",
                lastErrorAt = "2026-12-06T18:10:00Z",
                metadataOldestAgeSeconds = 5400L,
                metadataNewestAgeSeconds = 30L,
                cachedEntriesCount = 64,
            ),
        )

        composeRule.setContent {
            CadenceTheme {
                DiagnosticsScreen(
                    snapshot = snapshot,
                    onBack = {},
                    onRefresh = {},
                    onClearLogs = {},
                    onExportBundle = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("diagnostics_data_api_card").assertIsDisplayed()
        composeRule.onNodeWithTag("diagnostics_data_api_details_text")
            .assertTextContains("degraded_fallback", substring = true)
            .assertTextContains("10000/10000", substring = true)
            .assertTextContains("14/100", substring = true)
            .assertTextContains("oldest=1h 30m", substring = true)
            .assertTextContains("quotaExceeded", substring = true)
    }
}
