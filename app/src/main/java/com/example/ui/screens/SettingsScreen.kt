package com.example.ui.screens

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Cached
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.core.ffi.NativeBridgeResult
import com.example.data.contract.StreamQuality
import com.example.data.local.CacheManager
import com.example.data.local.DatabaseStatsSnapshot
import com.example.data.local.OfflineStorageStats
import com.example.playback.BatteryOptimizationHelper
import com.example.playback.BatteryOptimizationStatus
import com.example.playback.EqPreset
import com.example.playback.ResolutionStrategy
import com.example.playback.SpatializerMonitor
import com.example.playback.StudioCrossfadeSettingsStore
import com.example.ui.components.AudioOutputRouteCard
import com.example.ui.components.EqualizerDspCard
import com.example.ui.components.GaplessAndCrossfadeCard
import com.example.ui.components.SideTabItem
import com.example.ui.components.Spatial8dCard
import com.example.ui.components.SpeedAndPitchCard
import com.example.ui.components.StudioCrossfadeSettingsCard
import com.example.security.YtmAuthState
import com.example.security.YtmSessionCredentials
import com.example.ui.components.GoogleAccountSignInDialog
import com.example.ui.components.VerticalSideTabRail
import com.example.ui.model.AnimatedClipMode
import com.example.ui.model.ListeningStatsSnapshot
import com.example.ui.model.SettingsTab
import com.example.ui.viewmodel.BackupOperationStatus
import com.example.ui.viewmodel.CadenceShellUiState
import com.example.updater.ExtractorRulesManifest
import com.example.updater.UpdaterCheckState
import com.example.updater.VerifiedUpdateCandidate
import java.io.File

@Composable
fun SettingsScreen(
    uiState: CadenceShellUiState,
    onBack: () -> Unit,
    onSelectSettingsTab: (SettingsTab) -> Unit,
    onTogglePodcastsTab: (Boolean) -> Unit,
    onToggleDynamicColor: (Boolean) -> Unit,
    onToggleIncludeMusicVideos: (Boolean) -> Unit,
    onToggleOfflineMode: (Boolean) -> Unit,
    onSelectWifiQuality: (StreamQuality) -> Unit,
    onSelectMobileQuality: (StreamQuality) -> Unit,
    onToggleEq: (Boolean) -> Unit,
    onSelectEqPreset: (EqPreset) -> Unit,
    onEqBandGainChange: (Int, Float) -> Unit,
    onBassBoostChange: (Float) -> Unit,
    onPreampChange: (Float) -> Unit,
    onToggleGapless: (Boolean) -> Unit,
    onCrossfadeChange: (Int) -> Unit,
    onToggleLoudnessNorm: (Boolean) -> Unit,
    onToggleBitPerfectUsb: (Boolean) -> Unit,
    onSetSongCacheMaxMb: (Int) -> Unit,
    onSetImageCacheMaxMb: (Int) -> Unit,
    onClearSongCache: () -> Unit,
    onClearImageCache: () -> Unit,
    onClearAllDownloads: () -> Unit,
    onExportBackup: () -> Unit,
    onRestoreBackup: () -> Unit,
    onClearPlaybackHistory: () -> Unit,
    onClearSearchHistory: () -> Unit,
    onSpeedChange: (Float) -> Unit = {},
    onPitchChange: (Float) -> Unit = {},
    onResetSpeedPitch: () -> Unit = {},
    onToggleAutoplay: (Boolean) -> Unit = {},
    onSelectAnimatedClipMode: (AnimatedClipMode) -> Unit = {},
    onToggleAnimatedClipAudioSync: (Boolean) -> Unit = {},
    onToggleLockScreenCover: (Boolean) -> Unit = {},
    onToggleResumeOnDeviceConnect: (Boolean) -> Unit = {},
    onToggleStartPlayingOnLaunch: (Boolean) -> Unit = {},
    onToggleKeepPlayingOnTaskRemoved: (Boolean) -> Unit = {},
    onOpenOutputPicker: () -> Unit = {},
    onClearClipCache: () -> Unit = {},
    onRequestBatteryOptimizationExemption: () -> Unit = {},
    onOpenAppBatterySettings: () -> Unit = {},
    onCheckAppUpdates: (String) -> Unit = {},
    onDownloadAndVerifyUpdate: (VerifiedUpdateCandidate) -> Unit = {},
    onInstallVerifiedUpdate: (File) -> Unit = {},
    onRefreshExtractorRules: () -> Unit = {},
    onResetExtractorRules: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    onOpenLicenses: () -> Unit = {},
    onToggleAllowServerTranscoding: (Boolean) -> Unit = {},
    onToggleRustEngineForAllFormats: (Boolean) -> Unit = {},
    onSelectResolutionStrategy: (ResolutionStrategy) -> Unit = {},
    onSaveProviderToken: (String, String) -> Unit = { _, _ -> },
    onClearProviderToken: () -> Unit = {},
    onToggleSpatial8d: (Boolean) -> Unit = {},
    onSpatial8dIntensityChange: (Float) -> Unit = {},
    onSpatial8dSpeedChange: (Float) -> Unit = {},
    onResetSpatial8d: () -> Unit = {},
    onToggleDjMode: (Boolean) -> Unit = {},
    onDjDurationChange: (Int) -> Unit = {},
    onToggleDjBpmAware: (Boolean) -> Unit = {},
    onResetDjMode: () -> Unit = {},
    onTogglePreferDirectInnerTube: (Boolean) -> Unit = {},
    onSaveBackendBaseUrl: (String) -> Unit = {},
    onResetBackendBaseUrl: () -> Unit = {},
    onTestBackendConnection: () -> Unit = {},
    onSaveYtmSession: (YtmSessionCredentials) -> Unit = {},
    onVerifyYtmSession: () -> Unit = {},
    onSignOutYtmAccount: () -> Unit = {},
    onLaunchBrowserSignIn: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showGoogleSignInDialog by rememberSaveable { mutableStateOf(false) }
    val tabItems = listOf(
        SideTabItem(
            id = SettingsTab.APPEARANCE,
            label = stringResource(R.string.settings_tab_appearance),
            icon = Icons.Rounded.Palette,
            testTag = "settings_tab_appearance",
        ),
        SideTabItem(
            id = SettingsTab.ACCOUNT,
            label = stringResource(R.string.settings_tab_account),
            icon = Icons.Rounded.AccountCircle,
            testTag = "settings_tab_account",
        ),
        SideTabItem(
            id = SettingsTab.PLAYER,
            label = stringResource(R.string.settings_tab_player),
            icon = Icons.Rounded.PlayCircle,
            testTag = "settings_tab_player",
        ),
        SideTabItem(
            id = SettingsTab.CACHE,
            label = stringResource(R.string.settings_tab_cache),
            icon = Icons.Rounded.Cached,
            testTag = "settings_tab_cache",
        ),
        SideTabItem(
            id = SettingsTab.DATABASE,
            label = stringResource(R.string.settings_tab_database),
            icon = Icons.Rounded.Storage,
            testTag = "settings_tab_database",
        ),
        SideTabItem(
            id = SettingsTab.OTHER,
            label = stringResource(R.string.settings_tab_other),
            icon = Icons.Rounded.Tune,
            testTag = "settings_tab_other",
        ),
        SideTabItem(
            id = SettingsTab.ABOUT,
            label = stringResource(R.string.settings_tab_about),
            icon = Icons.Rounded.Info,
            testTag = "settings_tab_about",
        ),
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("settings_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.cd_back),
                )
            }

            Text(
                text = stringResource(R.string.settings_title),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
            )
        }

        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            VerticalSideTabRail(
                items = tabItems,
                selectedId = uiState.activeSettingsTab,
                onSelect = onSelectSettingsTab,
            )

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize(),
                contentPadding = PaddingValues(end = 16.dp, bottom = 92.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (uiState.activeSettingsTab) {
                    SettingsTab.APPEARANCE -> {
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_dynamic_color_title),
                                description = stringResource(R.string.setting_dynamic_color_desc),
                                checked = uiState.dynamicColorEnabled,
                                enabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                                onCheckedChange = onToggleDynamicColor,
                                testTag = "setting_dynamic_color_switch",
                            )
                        }
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_podcasts_tab_title),
                                description = stringResource(R.string.setting_podcasts_tab_desc),
                                checked = uiState.podcastsTabEnabled,
                                enabled = true,
                                onCheckedChange = onTogglePodcastsTab,
                                testTag = "setting_podcasts_tab_switch",
                            )
                        }
                    }

                    SettingsTab.ACCOUNT -> {
                        item {
                            GoogleAccountCard(
                                authState = uiState.ytmAuthState,
                                accountLabel = uiState.ytmAccountLabel,
                                statusMessage = uiState.ytmAuthStatusMessage,
                                isVerifying = uiState.ytmAuthChecking,
                                onBrowserSignInClick = onLaunchBrowserSignIn,
                                onInAppSignInClick = { showGoogleSignInDialog = true },
                                onVerifyClick = onVerifyYtmSession,
                                onSignOutClick = onSignOutYtmAccount,
                            )
                        }
                    }

                    SettingsTab.PLAYER -> {
                        item {
                            val selectedOutputLabel = uiState.availableOutputDevices
                                .firstOrNull { it.id == uiState.selectedOutputDeviceId }
                                ?.name
                            AudioOutputRouteCard(
                                activeRoute = uiState.activeEngineRoute,
                                activeQualityLabel = uiState.activeQualityLabel,
                                capabilities = uiState.audioCapabilities,
                                bitPerfectRequested = uiState.dspSettings.bitPerfectUsbRequested,
                                onToggleBitPerfect = onToggleBitPerfectUsb,
                                activeOutputDeviceLabel = selectedOutputLabel,
                                onOpenOutputPicker = onOpenOutputPicker,
                            )
                        }
                        item {
                            Spatial8dCard(
                                dsp = uiState.dspSettings,
                                onToggleEnabled = onToggleSpatial8d,
                                onIntensityChange = onSpatial8dIntensityChange,
                                onSpeedChange = onSpatial8dSpeedChange,
                                onBypassReset = onResetSpatial8d,
                                effectsDisabled = uiState.currentTrack?.isMetadataOnly == true,
                            )
                        }
                        item {
                            val settingsContext = LocalContext.current
                            val studioSettings by StudioCrossfadeSettingsStore.state.collectAsStateWithLifecycle()
                            val spatialMonitor = remember(settingsContext) {
                                SpatializerMonitor(settingsContext)
                            }
                            val spatialDecision by spatialMonitor.decision.collectAsStateWithLifecycle()
                            DisposableEffect(spatialMonitor) {
                                spatialMonitor.startListening()
                                onDispose { spatialMonitor.close() }
                            }
                            StudioCrossfadeSettingsCard(
                                settings = studioSettings,
                                spatialDecision = spatialDecision,
                                effectsDisabled = uiState.currentTrack?.isMetadataOnly == true,
                                onSettingsChange = { updated ->
                                    val prev = studioSettings
                                    StudioCrossfadeSettingsStore.set(updated)
                                    if (updated.enabled != prev.enabled) {
                                        onToggleDjMode(updated.enabled)
                                        onCrossfadeChange(if (updated.enabled) updated.durationSeconds else 0)
                                    }
                                    if (updated.durationSeconds != prev.durationSeconds) {
                                        onDjDurationChange(updated.durationSeconds)
                                        if (updated.enabled) {
                                            onCrossfadeChange(updated.durationSeconds)
                                        }
                                    }
                                    if (updated.beatAlignEnabled != prev.beatAlignEnabled) {
                                        onToggleDjBpmAware(updated.beatAlignEnabled)
                                    }
                                },
                                onResetDefaults = {
                                    StudioCrossfadeSettingsStore.resetDefaults()
                                    onResetDjMode()
                                    onCrossfadeChange(0)
                                },
                            )
                        }
                        item {
                            GaplessAndCrossfadeCard(
                                dsp = uiState.dspSettings,
                                onToggleGapless = onToggleGapless,
                                onCrossfadeChange = onCrossfadeChange,
                                onToggleLoudnessNorm = onToggleLoudnessNorm,
                                autoplayEnabled = uiState.autoplayEnabled,
                                onToggleAutoplay = onToggleAutoplay,
                                showCrossfadeSlider = false,
                            )
                        }
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_allow_transcoding_title),
                                description = stringResource(R.string.setting_allow_transcoding_desc),
                                checked = uiState.allowServerTranscoding,
                                enabled = true,
                                onCheckedChange = onToggleAllowServerTranscoding,
                                testTag = "allow_server_transcoding_switch",
                            )
                        }
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_rust_all_formats_title),
                                description = stringResource(R.string.setting_rust_all_formats_desc),
                                checked = uiState.rustEngineForAllFormats,
                                enabled = true,
                                onCheckedChange = onToggleRustEngineForAllFormats,
                                testTag = "rust_engine_all_formats_switch",
                            )
                        }
                        item {
                            DirectInnerTubeAndServerCard(
                                preferDirectInnerTube = uiState.preferDirectInnerTube,
                                backendBaseUrl = uiState.backendBaseUrl,
                                connectionStatus = uiState.backendConnectionStatus,
                                onTogglePreferDirect = onTogglePreferDirectInnerTube,
                                onSaveBaseUrl = onSaveBackendBaseUrl,
                                onResetBaseUrl = onResetBackendBaseUrl,
                                onTestConnection = onTestBackendConnection,
                            )
                        }
                        item {
                            ResolutionStrategySelectorCard(
                                selected = uiState.resolutionStrategy,
                                onSelect = onSelectResolutionStrategy,
                            )
                        }
                        item {
                            SpeedAndPitchCard(
                                speed = uiState.dspSettings.playbackSpeed,
                                pitch = uiState.dspSettings.playbackPitch,
                                onSpeedChange = onSpeedChange,
                                onPitchChange = onPitchChange,
                                onReset = onResetSpeedPitch,
                            )
                        }
                        item {
                            EqualizerDspCard(
                                dsp = uiState.dspSettings,
                                onToggleEq = onToggleEq,
                                onSelectPreset = onSelectEqPreset,
                                onBandGainChange = onEqBandGainChange,
                                onBassBoostChange = onBassBoostDbChangeCompat(onBassBoostChange),
                                onPreampChange = onPreampChange,
                                eqStatusSummary = uiState.eqStatusSummary,
                            )
                        }
                        item {
                            StreamQualitySelectorCard(
                                title = stringResource(R.string.setting_wifi_quality_title),
                                description = stringResource(R.string.setting_wifi_quality_desc),
                                selected = uiState.wifiStreamQuality,
                                onSelect = onSelectWifiQuality,
                                tagPrefix = "wifi_quality",
                            )
                        }
                        item {
                            StreamQualitySelectorCard(
                                title = stringResource(R.string.setting_mobile_quality_title),
                                description = stringResource(R.string.setting_mobile_quality_desc),
                                selected = uiState.mobileStreamQuality,
                                onSelect = onSelectMobileQuality,
                                tagPrefix = "mobile_quality",
                            )
                        }
                        item {
                            AnimatedClipsCard(
                                mode = uiState.animatedClipMode,
                                audioSync = uiState.animatedClipAudioSync,
                                onSelectMode = onSelectAnimatedClipMode,
                                onToggleAudioSync = onToggleAnimatedClipAudioSync,
                            )
                        }
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_lock_cover_title),
                                description = stringResource(R.string.setting_lock_cover_desc),
                                checked = uiState.lockScreenCoverEnabled,
                                enabled = true,
                                onCheckedChange = onToggleLockScreenCover,
                                testTag = "setting_lock_cover_switch",
                            )
                        }
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_resume_bt_title),
                                description = stringResource(R.string.setting_resume_bt_desc),
                                checked = uiState.resumeOnDeviceConnect,
                                enabled = true,
                                onCheckedChange = onToggleResumeOnDeviceConnect,
                                testTag = "setting_resume_bt_switch",
                            )
                        }
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_start_playing_title),
                                description = stringResource(R.string.setting_start_playing_desc),
                                checked = uiState.startPlayingOnLaunch,
                                enabled = true,
                                onCheckedChange = onToggleStartPlayingOnLaunch,
                                testTag = "setting_start_playing_switch",
                            )
                        }
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_keep_playing_title),
                                description = stringResource(R.string.setting_keep_playing_desc),
                                checked = uiState.keepPlayingOnTaskRemoved,
                                enabled = true,
                                onCheckedChange = onToggleKeepPlayingOnTaskRemoved,
                                testTag = "setting_keep_playing_switch",
                            )
                        }
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_offline_mode_title),
                                description = stringResource(R.string.setting_offline_mode_desc),
                                checked = uiState.offlineModeEnabled,
                                enabled = true,
                                onCheckedChange = onToggleOfflineMode,
                                testTag = "setting_offline_mode_switch",
                            )
                        }
                        item {
                            SettingToggleCard(
                                title = stringResource(R.string.setting_include_videos_title),
                                description = stringResource(R.string.setting_include_videos_desc),
                                checked = uiState.includeMusicVideosInSearch,
                                enabled = true,
                                onCheckedChange = onToggleIncludeMusicVideos,
                                testTag = "setting_include_videos_switch",
                            )
                        }
                    }

                    SettingsTab.CACHE -> {
                        item {
                            OfflineStorageCard(
                                stats = uiState.offlineStorageStats,
                                onClearAll = onClearAllDownloads,
                            )
                        }
                        item {
                            LruCacheCard(
                                title = stringResource(R.string.cache_song_title),
                                description = stringResource(R.string.cache_song_desc),
                                usedMb = uiState.cacheStats.songCacheUsedMb,
                                maxMb = uiState.songCacheMaxMb,
                                presetLimitsMb = listOf(128, 256, 512, 1024, 2048),
                                clearLabel = stringResource(R.string.action_clear_song_cache),
                                onSelectLimitMb = onSetSongCacheMaxMb,
                                onClear = onClearSongCache,
                                tagPrefix = "song_cache",
                            )
                        }
                        item {
                            LruCacheCard(
                                title = stringResource(R.string.cache_image_title),
                                description = stringResource(R.string.cache_image_desc),
                                usedMb = uiState.cacheStats.imageCacheUsedMb,
                                maxMb = uiState.imageCacheMaxMb,
                                presetLimitsMb = listOf(64, 128, 256, 512),
                                clearLabel = stringResource(R.string.action_clear_image_cache),
                                onSelectLimitMb = onSetImageCacheMaxMb,
                                onClear = onClearImageCache,
                                tagPrefix = "image_cache",
                            )
                        }
                        item {
                            ClipCacheCard(
                                usedMb = uiState.cacheStats.clipCacheUsedMb,
                                maxMb = CacheManager.CLIP_CACHE_MAX_MB,
                                onClear = onClearClipCache,
                            )
                        }
                    }

                    SettingsTab.DATABASE -> {
                        item {
                            DatabaseOverviewCard(
                                stats = uiState.databaseStats,
                                listeningStats = uiState.listeningStats,
                            )
                        }
                        item {
                            DatabaseBackupCard(
                                backupStatus = uiState.backupStatus,
                                onExport = onExportBackup,
                                onRestore = onRestoreBackup,
                            )
                        }
                        item {
                            DatabaseHistoryMaintenanceCard(
                                onClearPlayHistory = onClearPlaybackHistory,
                                onClearSearchHistory = onClearSearchHistory,
                            )
                        }
                    }

                    SettingsTab.OTHER -> {
                        item {
                            AuthorizedProviderTokenCard(
                                tokenConfigured = uiState.providerTokenConfigured,
                                providerLabel = uiState.providerAccountLabel,
                                statusMessage = uiState.providerTokenMessage,
                                onSaveToken = onSaveProviderToken,
                                onClearToken = onClearProviderToken,
                            )
                        }
                        item {
                            val context = LocalContext.current
                            val batteryStatus = uiState.batteryOptimizationStatus
                                ?: BatteryOptimizationHelper.inspectStatus(context)
                            BatteryOptimizationAndOemCard(
                                status = batteryStatus,
                                onRequestExemption = onRequestBatteryOptimizationExemption,
                                onOpenAppBatterySettings = onOpenAppBatterySettings,
                            )
                        }
                    }

                    SettingsTab.ABOUT -> {
                        item {
                            SettingInfoCard(
                                title = stringResource(R.string.app_name),
                                subtitle = "v${BuildConfig.VERSION_NAME} · Commit ${BuildConfig.GIT_COMMIT} · Contract v${BuildConfig.CONTRACT_VERSION} · API ${Build.VERSION.SDK_INT}",
                            )
                        }
                        item {
                            val rustText = when (val res = uiState.rustBridgeResult) {
                                is NativeBridgeResult.Connected -> stringResource(
                                    R.string.rust_status_connected,
                                    res.handshake.greeting,
                                )
                                is NativeBridgeResult.LibraryNotBundled -> stringResource(
                                    R.string.rust_status_unbundled,
                                )
                                is NativeBridgeResult.Error -> res.message
                            }
                            SettingInfoCard(
                                title = stringResource(R.string.setting_rust_ffi_title),
                                subtitle = rustText,
                            )
                        }
                        item {
                            ReleaseUpdaterCard(
                                repoSlug = uiState.updaterRepoSlug,
                                checkState = uiState.updaterCheckState,
                                onCheckUpdates = onCheckAppUpdates,
                                onDownloadAndVerify = onDownloadAndVerifyUpdate,
                                onInstallApk = onInstallVerifiedUpdate,
                            )
                        }
                        item {
                            ExtractorRulesCard(
                                manifest = uiState.extractorManifest,
                                statusMessage = uiState.extractorSyncMessage,
                                onRefresh = onRefreshExtractorRules,
                                onResetDefaults = onResetExtractorRules,
                            )
                        }
                        item {
                            DiagnosticsAndLicensesNavCard(
                                onOpenDiagnostics = onOpenDiagnostics,
                                onOpenLicenses = onOpenLicenses,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showGoogleSignInDialog) {
        GoogleAccountSignInDialog(
            onCredentialsCaptured = { creds ->
                showGoogleSignInDialog = false
                onSaveYtmSession(creds)
            },
            onFallbackToBrowser = {
                showGoogleSignInDialog = false
                onLaunchBrowserSignIn()
            },
            onDismiss = {
                showGoogleSignInDialog = false
            },
        )
    }
}

private fun onBassBoostDbChangeCompat(fn: (Float) -> Unit): (Float) -> Unit = fn

@Composable
private fun OfflineStorageCard(
    stats: OfflineStorageStats,
    onClearAll: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.offline_storage_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.offline_storage_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(
                    R.string.offline_storage_usage_fmt,
                    stats.downloadedCount,
                    stats.totalMb,
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("offline_storage_usage_text"),
            )
            OutlinedButton(
                onClick = onClearAll,
                enabled = stats.downloadedCount > 0,
                modifier = Modifier.testTag("offline_clear_all_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp).padding(end = 4.dp),
                )
                Text(stringResource(R.string.action_clear_all_downloads))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LruCacheCard(
    title: String,
    description: String,
    usedMb: Float,
    maxMb: Int,
    presetLimitsMb: List<Int>,
    clearLabel: String,
    onSelectLimitMb: (Int) -> Unit,
    onClear: () -> Unit,
    tagPrefix: String,
) {
    val fraction = if (maxMb > 0) (usedMb / maxMb.toFloat()).coerceIn(0f, 1f) else 0f

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(R.string.cache_usage_fmt, usedMb, maxMb),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("${tagPrefix}_usage_text"),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                presetLimitsMb.forEach { limitMb ->
                    val label = if (limitMb >= 1024) {
                        stringResource(R.string.cache_limit_gb_fmt, limitMb / 1024)
                    } else {
                        stringResource(R.string.cache_limit_mb_fmt, limitMb)
                    }
                    FilterChip(
                        selected = limitMb == maxMb,
                        onClick = { onSelectLimitMb(limitMb) },
                        label = { Text(label) },
                        modifier = Modifier.testTag("${tagPrefix}_limit_${limitMb}"),
                    )
                }
            }
            OutlinedButton(
                onClick = onClear,
                modifier = Modifier.testTag("${tagPrefix}_clear_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp).padding(end = 4.dp),
                )
                Text(clearLabel)
            }
        }
    }
}

@Composable
private fun DatabaseOverviewCard(
    stats: DatabaseStatsSnapshot,
    listeningStats: ListeningStatsSnapshot,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.db_overview_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.db_schema_subtitle, stats.schemaVersion),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(
                    R.string.db_stats_summary_fmt,
                    stats.trackCount,
                    stats.likedTrackCount,
                    stats.savedAlbumCount,
                    stats.queueCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("db_stats_summary"),
            )
            Text(
                text = stringResource(
                    R.string.db_history_summary_fmt,
                    stats.searchHistoryCount,
                    stats.playHistoryCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("db_history_summary"),
            )
            Text(
                text = stringResource(
                    R.string.db_listening_summary_fmt,
                    listeningStats.totalListenedMinutes,
                    listeningStats.totalPlays,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("db_listening_summary"),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DatabaseBackupCard(
    backupStatus: BackupOperationStatus,
    onExport: () -> Unit,
    onRestore: () -> Unit,
) {
    val isBusy = backupStatus is BackupOperationStatus.InProgress

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.db_backup_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.db_backup_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onExport,
                    enabled = !isBusy,
                    modifier = Modifier.testTag("db_export_backup_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Upload,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp).padding(end = 4.dp),
                    )
                    Text(stringResource(R.string.action_export_backup))
                }
                OutlinedButton(
                    onClick = onRestore,
                    enabled = !isBusy,
                    modifier = Modifier.testTag("db_restore_backup_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp).padding(end = 4.dp),
                    )
                    Text(stringResource(R.string.action_restore_backup))
                }
            }

            val statusMessage = when (backupStatus) {
                BackupOperationStatus.Idle -> null
                BackupOperationStatus.InProgress -> stringResource(R.string.search_status_loading)
                BackupOperationStatus.ExportSuccess -> stringResource(R.string.backup_export_success)
                is BackupOperationStatus.RestoreSuccess -> stringResource(
                    R.string.backup_restore_success,
                    backupStatus.summary.tracksRestored,
                    backupStatus.summary.albumsRestored,
                    backupStatus.summary.queueRestored,
                    backupStatus.summary.sourceSchemaVersion,
                )
                is BackupOperationStatus.Failed -> stringResource(
                    R.string.backup_operation_failed,
                    backupStatus.message,
                )
            }
            if (statusMessage != null) {
                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (backupStatus) {
                        is BackupOperationStatus.Failed -> MaterialTheme.colorScheme.error
                        is BackupOperationStatus.ExportSuccess,
                        is BackupOperationStatus.RestoreSuccess -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.testTag("db_backup_status_text"),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DatabaseHistoryMaintenanceCard(
    onClearPlayHistory: () -> Unit,
    onClearSearchHistory: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.db_history_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.db_history_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onClearPlayHistory,
                    modifier = Modifier.testTag("db_clear_play_history_button"),
                ) {
                    Text(stringResource(R.string.action_clear_play_history))
                }
                OutlinedButton(
                    onClick = onClearSearchHistory,
                    modifier = Modifier.testTag("db_clear_search_history_button"),
                ) {
                    Text(stringResource(R.string.action_clear_search_history))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StreamQualitySelectorCard(
    title: String,
    description: String,
    selected: StreamQuality,
    onSelect: (StreamQuality) -> Unit,
    tagPrefix: String,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StreamQuality.entries.forEach { quality ->
                    val label = when (quality) {
                        StreamQuality.LOW -> stringResource(R.string.quality_low)
                        StreamQuality.NORMAL -> stringResource(R.string.quality_normal)
                        StreamQuality.HIGH -> stringResource(R.string.quality_high)
                        StreamQuality.BEST -> stringResource(R.string.quality_best)
                    }
                    FilterChip(
                        selected = quality == selected,
                        onClick = { onSelect(quality) },
                        label = { Text(label) },
                        modifier = Modifier.testTag("${tagPrefix}_${quality.name.lowercase()}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingToggleCard(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(text = title, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = onCheckedChange,
                modifier = Modifier.testTag(testTag),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DirectInnerTubeAndServerCard(
    preferDirectInnerTube: Boolean,
    backendBaseUrl: String,
    connectionStatus: String?,
    onTogglePreferDirect: (Boolean) -> Unit,
    onSaveBaseUrl: (String) -> Unit,
    onResetBaseUrl: () -> Unit,
    onTestConnection: () -> Unit,
) {
    var draftUrl by remember(backendBaseUrl) { mutableStateOf(backendBaseUrl) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.setting_direct_innertube_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.setting_direct_innertube_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = preferDirectInnerTube,
                    onCheckedChange = onTogglePreferDirect,
                    modifier = Modifier.testTag("prefer_direct_innertube_switch"),
                )
            }

            HorizontalDivider()

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.setting_backend_url_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.setting_backend_url_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = draftUrl,
                    onValueChange = { draftUrl = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.setting_backend_url_hint)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("backend_url_input"),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { onSaveBaseUrl(draftUrl) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("backend_url_save_button"),
                    ) {
                        Text(stringResource(R.string.action_save_url))
                    }
                    OutlinedButton(
                        onClick = onResetBaseUrl,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("backend_url_reset_button"),
                    ) {
                        Text(stringResource(R.string.action_reset_url))
                    }
                    OutlinedButton(
                        onClick = onTestConnection,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("backend_url_test_button"),
                    ) {
                        Text(stringResource(R.string.action_test_connection))
                    }
                }
                if (!connectionStatus.isNullOrBlank()) {
                    Text(
                        text = connectionStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("backend_connection_status_text"),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResolutionStrategySelectorCard(
    selected: ResolutionStrategy,
    onSelect: (ResolutionStrategy) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.setting_resolution_strategy_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.setting_resolution_strategy_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ResolutionStrategy.entries.forEach { strategy ->
                    FilterChip(
                        selected = selected == strategy,
                        onClick = { onSelect(strategy) },
                        label = { Text(strategy.label) },
                        modifier = Modifier.testTag("resolution_strategy_${strategy.serializedName}"),
                    )
                }
            }
            Text(
                text = selected.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun SettingInfoCard(
    title: String,
    subtitle: String,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnimatedClipsCard(
    mode: AnimatedClipMode,
    audioSync: Boolean,
    onSelectMode: (AnimatedClipMode) -> Unit,
    onToggleAudioSync: (Boolean) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.setting_clips_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.setting_clips_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val modes = listOf(
                    AnimatedClipMode.OFF to stringResource(R.string.setting_clips_mode_off),
                    AnimatedClipMode.WIFI_ONLY to stringResource(R.string.setting_clips_mode_wifi),
                    AnimatedClipMode.ALWAYS to stringResource(R.string.setting_clips_mode_always),
                )
                modes.forEach { (candidate, label) ->
                    FilterChip(
                        selected = mode == candidate,
                        onClick = { onSelectMode(candidate) },
                        label = { Text(label) },
                        modifier = Modifier.testTag("setting_clip_mode_${candidate.name.lowercase()}"),
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.setting_clips_audio_sync_title),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = stringResource(R.string.setting_clips_audio_sync_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = audioSync,
                    enabled = mode != AnimatedClipMode.OFF,
                    onCheckedChange = onToggleAudioSync,
                    modifier = Modifier.testTag("setting_clip_audio_sync_switch"),
                )
            }
        }
    }
}

@Composable
private fun ClipCacheCard(
    usedMb: Float,
    maxMb: Int,
    onClear: () -> Unit,
) {
    val fraction = if (maxMb > 0) (usedMb / maxMb.toFloat()).coerceIn(0f, 1f) else 0f
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.cache_clip_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.cache_clip_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(R.string.cache_usage_fmt, usedMb, maxMb),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("clip_cache_usage_text"),
            )
            OutlinedButton(
                onClick = onClear,
                modifier = Modifier.testTag("clip_cache_clear_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp).padding(end = 4.dp),
                )
                Text(stringResource(R.string.action_clear_clip_cache))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatteryOptimizationAndOemCard(
    status: BatteryOptimizationStatus,
    onRequestExemption: () -> Unit,
    onOpenAppBatterySettings: () -> Unit,
) {
    var expandedBrandKey by rememberSaveable(status.detectedGuide.brandKey) {
        mutableStateOf(status.detectedGuide.brandKey)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.BatteryChargingFull,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(R.string.battery_opt_title),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Text(
                text = stringResource(R.string.battery_opt_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (status.isIgnoringBatteryOptimizations) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ) {
                    Text(
                        text = if (status.isIgnoringBatteryOptimizations) {
                            stringResource(R.string.battery_opt_exempt)
                        } else {
                            stringResource(R.string.battery_opt_restricted)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (status.isIgnoringBatteryOptimizations) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                            .testTag("battery_opt_status_badge"),
                    )
                }
            }
            Text(
                text = stringResource(R.string.battery_opt_manufacturer_fmt, status.manufacturerName),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!status.isIgnoringBatteryOptimizations) {
                    Button(
                        onClick = onRequestExemption,
                        modifier = Modifier.testTag("battery_opt_request_button"),
                    ) {
                        Text(stringResource(R.string.action_request_battery_exempt))
                    }
                }
                OutlinedButton(
                    onClick = onOpenAppBatterySettings,
                    modifier = Modifier.testTag("battery_opt_app_settings_button"),
                ) {
                    Text(stringResource(R.string.action_open_app_battery_settings))
                }
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.oem_help_heading),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )

            status.allGuides.forEach { guide ->
                val isExpanded = expandedBrandKey == guide.brandKey
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (guide.brandKey == status.detectedGuide.brandKey) {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f)
                        },
                    ),
                    onClick = {
                        expandedBrandKey = if (isExpanded) "" else guide.brandKey
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("oem_guide_${guide.brandKey}"),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = guide.brandDisplayName,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (isExpanded) {
                                    Icons.Rounded.ExpandLess
                                } else {
                                    Icons.Rounded.ExpandMore
                                },
                                contentDescription = null,
                            )
                        }
                        if (isExpanded) {
                            guide.steps.forEachIndexed { idx, step ->
                                Text(
                                    text = "${idx + 1}. $step",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AuthorizedProviderTokenCard(
    tokenConfigured: Boolean,
    providerLabel: String?,
    statusMessage: String?,
    onSaveToken: (String, String) -> Unit,
    onClearToken: () -> Unit,
) {
    var draftToken by rememberSaveable { mutableStateOf("") }
    var draftLabel by rememberSaveable { mutableStateOf("") }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.provider_auth_card_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.provider_auth_card_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (tokenConfigured) {
                    stringResource(
                        R.string.provider_auth_status_configured_fmt,
                        providerLabel ?: "Authorized Catalog",
                    )
                } else {
                    stringResource(R.string.provider_auth_status_empty)
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("provider_auth_status_text"),
            )
            OutlinedTextField(
                value = draftLabel,
                onValueChange = { draftLabel = it },
                singleLine = true,
                placeholder = { Text(stringResource(R.string.provider_auth_label_hint)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("provider_auth_label_input"),
            )
            OutlinedTextField(
                value = draftToken,
                onValueChange = { draftToken = it },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                placeholder = { Text(stringResource(R.string.provider_auth_token_hint)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("provider_auth_token_input"),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        onSaveToken(draftToken, draftLabel)
                        draftToken = ""
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("provider_auth_save_button"),
                ) {
                    Text(stringResource(R.string.provider_auth_action_save))
                }
                if (tokenConfigured) {
                    OutlinedButton(
                        onClick = onClearToken,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("provider_auth_clear_button"),
                    ) {
                        Text(stringResource(R.string.provider_auth_action_clear))
                    }
                }
            }
            if (!statusMessage.isNullOrBlank()) {
                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReleaseUpdaterCard(
    repoSlug: String,
    checkState: UpdaterCheckState,
    onCheckUpdates: (String) -> Unit,
    onDownloadAndVerify: (VerifiedUpdateCandidate) -> Unit,
    onInstallApk: (File) -> Unit,
) {
    var draftRepo by rememberSaveable(repoSlug) { mutableStateOf(repoSlug) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SystemUpdate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(R.string.updater_card_title),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Text(
                text = stringResource(R.string.updater_card_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = draftRepo,
                onValueChange = { draftRepo = it },
                singleLine = true,
                placeholder = { Text(stringResource(R.string.updater_repo_hint)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("updater_repo_input"),
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { onCheckUpdates(draftRepo) },
                    enabled = checkState !is UpdaterCheckState.Checking,
                    modifier = Modifier.testTag("updater_check_button"),
                ) {
                    Text(stringResource(R.string.updater_action_check))
                }
                if (checkState is UpdaterCheckState.UpdateAvailable) {
                    OutlinedButton(
                        onClick = { onDownloadAndVerify(checkState.candidate) },
                        modifier = Modifier.testTag("updater_download_button"),
                    ) {
                        Text(stringResource(R.string.updater_action_download_verify))
                    }
                }
                if (checkState is UpdaterCheckState.VerifiedReadyToInstall) {
                    Button(
                        onClick = { onInstallApk(checkState.apkFile) },
                        modifier = Modifier.testTag("updater_install_button"),
                    ) {
                        Text(stringResource(R.string.updater_action_install))
                    }
                }
            }

            val statusText = when (checkState) {
                UpdaterCheckState.Idle -> null
                UpdaterCheckState.Checking -> stringResource(R.string.updater_status_checking)
                is UpdaterCheckState.UpToDate -> stringResource(
                    R.string.updater_status_up_to_date_fmt,
                    checkState.currentVersion,
                )
                is UpdaterCheckState.UpdateAvailable -> stringResource(
                    R.string.updater_status_available_fmt,
                    checkState.candidate.latestVersion,
                )
                is UpdaterCheckState.VerifiedReadyToInstall -> stringResource(
                    R.string.updater_status_ready_fmt,
                    checkState.sha256.take(12),
                )
                is UpdaterCheckState.Error -> checkState.message
            }
            if (statusText != null) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (checkState is UpdaterCheckState.Error) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.testTag("updater_status_text"),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtractorRulesCard(
    manifest: ExtractorRulesManifest?,
    statusMessage: String?,
    onRefresh: () -> Unit,
    onResetDefaults: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.extractor_card_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.extractor_card_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (manifest != null) {
                Text(
                    text = stringResource(
                        R.string.extractor_version_fmt,
                        manifest.bundleVersion,
                        manifest.clientName,
                        manifest.sha256.take(12),
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("extractor_version_text"),
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("extractor_refresh_button"),
                ) {
                    Text(stringResource(R.string.extractor_action_update))
                }
                OutlinedButton(
                    onClick = onResetDefaults,
                    modifier = Modifier.testTag("extractor_reset_button"),
                ) {
                    Text(stringResource(R.string.extractor_action_reset))
                }
            }
            if (!statusMessage.isNullOrBlank()) {
                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticsAndLicensesNavCard(
    onOpenDiagnostics: () -> Unit,
    onOpenLicenses: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onOpenDiagnostics,
                    modifier = Modifier.testTag("about_open_diagnostics_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BugReport,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp).padding(end = 4.dp),
                    )
                    Text(stringResource(R.string.about_open_diagnostics))
                }
                OutlinedButton(
                    onClick = onOpenLicenses,
                    modifier = Modifier.testTag("about_open_licenses_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VerifiedUser,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp).padding(end = 4.dp),
                    )
                    Text(stringResource(R.string.about_open_licenses))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GoogleAccountCard(
    authState: YtmAuthState,
    accountLabel: String?,
    statusMessage: String?,
    isVerifying: Boolean,
    onBrowserSignInClick: () -> Unit,
    onInAppSignInClick: () -> Unit,
    onVerifyClick: () -> Unit,
    onSignOutClick: () -> Unit,
) {
    val hasStoredSession = authState == YtmAuthState.SESSION_ACTIVE ||
        authState == YtmAuthState.SESSION_EXPIRED ||
        authState == YtmAuthState.BOT_CHALLENGED ||
        authState == YtmAuthState.NETWORK_ERROR

    val headlineStatus = when {
        isVerifying -> stringResource(R.string.account_status_checking)
        authState == YtmAuthState.SESSION_ACTIVE -> stringResource(
            R.string.account_status_active_fmt,
            accountLabel?.takeIf { it.isNotBlank() } ?: "Google Account",
        )
        authState == YtmAuthState.BROWSER_AUTH_PENDING -> stringResource(R.string.account_status_browser_pending)
        authState == YtmAuthState.SESSION_EXPIRED -> stringResource(R.string.account_status_expired)
        authState == YtmAuthState.BOT_CHALLENGED -> stringResource(R.string.account_status_challenged)
        authState == YtmAuthState.NETWORK_ERROR -> stringResource(R.string.account_status_network_error)
        else -> stringResource(R.string.account_status_signed_out)
    }

    val statusColor = when (authState) {
        YtmAuthState.SESSION_ACTIVE -> MaterialTheme.colorScheme.primary
        YtmAuthState.BROWSER_AUTH_PENDING -> MaterialTheme.colorScheme.tertiary
        YtmAuthState.SESSION_EXPIRED,
        YtmAuthState.BOT_CHALLENGED -> MaterialTheme.colorScheme.error
        YtmAuthState.NETWORK_ERROR -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp)
            .testTag("settings_google_account_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.AccountCircle,
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(28.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.account_card_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = headlineStatus,
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColor,
                        modifier = Modifier.testTag("account_auth_status_text"),
                    )
                }
            }

            Text(
                text = stringResource(R.string.account_card_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.account_keyring_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (isVerifying) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onBrowserSignInClick,
                    enabled = !isVerifying,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("account_google_sign_in_button"),
                ) {
                    Text(stringResource(R.string.account_action_sign_in_browser))
                }
                OutlinedButton(
                    onClick = onInAppSignInClick,
                    enabled = !isVerifying,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("account_google_inapp_sign_in_button"),
                ) {
                    Text(stringResource(R.string.account_action_sign_in_inapp))
                }
                if (hasStoredSession) {
                    OutlinedButton(
                        onClick = onVerifyClick,
                        enabled = !isVerifying,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("account_verify_session_button"),
                    ) {
                        Text(stringResource(R.string.account_action_verify))
                    }
                    OutlinedButton(
                        onClick = onSignOutClick,
                        enabled = !isVerifying,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("account_sign_out_button"),
                    ) {
                        Text(stringResource(R.string.account_action_sign_out))
                    }
                }
            }

            if (!statusMessage.isNullOrBlank()) {
                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("account_auth_message_text"),
                )
            }
        }
    }
}

