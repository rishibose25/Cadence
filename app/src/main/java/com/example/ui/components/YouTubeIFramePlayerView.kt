package com.example.ui.components

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.playback.YouTubeEmbedConfig
import com.example.playback.YouTubeEmbedErrorKind
import com.example.playback.YouTubeIFramePlaybackState
import com.example.playback.YouTubeIFramePolicy

/**
 * Lifecycle-aware, hardened Android WebView wrapper hosting the official YouTube IFrame
 * Player API.
 *
 * Guardrails applied:
 * - Strict HTTPS allowlist & disabled file/content access.
 * - `loadDataWithBaseURL(originHost, ...)` + `strict-origin-when-cross-origin` to avoid Error 153.
 * - Keyed strictly on [YouTubeEmbedConfig.stableRenderKey] so progress ticks never recreate WebView.
 * - `rememberUpdatedState` on every JS bridge callback so recomposition never fires stale lambdas.
 * - Guaranteed `about:blank` + `cleanup()` + `destroy()` teardown on disposal.
 * - Enforces YouTube's >= 200.dp minimum viewport requirement.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YouTubeIFramePlayerView(
    config: YouTubeEmbedConfig,
    isPlaying: Boolean,
    seekRequestSeconds: Double? = null,
    onStateChanged: (YouTubeIFramePlaybackState) -> Unit = {},
    onTimeSeconds: (Double) -> Unit = {},
    onError: (YouTubeEmbedErrorKind) -> Unit = {},
    shape: Shape,
    modifier: Modifier = Modifier,
    testTag: String = "youtube_iframe_player",
) {
    val latestOnStateChanged by rememberUpdatedState(onStateChanged)
    val latestOnTimeSeconds by rememberUpdatedState(onTimeSeconds)
    val latestOnError by rememberUpdatedState(onError)

    var webViewRef by remember(config.stableRenderKey) { mutableStateOf<WebView?>(null) }
    var isPlayerReady by remember(config.stableRenderKey) { mutableStateOf(false) }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val embedHtml = remember(config.stableRenderKey) {
        runCatching { YouTubeIFramePolicy.buildEmbedHtml(config) }.getOrNull()
    }

    LaunchedEffect(config.stableRenderKey) {
        if (embedHtml == null) {
            val invalid = YouTubeEmbedErrorKind.INVALID_PARAM
            latestOnStateChanged(YouTubeIFramePlaybackState.Failed(invalid))
            latestOnError(invalid)
        } else {
            latestOnStateChanged(YouTubeIFramePlaybackState.Loading)
        }
    }

    LaunchedEffect(webViewRef, isPlayerReady, isPlaying) {
        val view = webViewRef ?: return@LaunchedEffect
        if (!isPlayerReady) return@LaunchedEffect
        val script = if (isPlaying) {
            "window.cadenceControl && window.cadenceControl.play();"
        } else {
            "window.cadenceControl && window.cadenceControl.pause();"
        }
        view.evaluateJavascript(script, null)
    }

    LaunchedEffect(webViewRef, isPlayerReady, seekRequestSeconds) {
        val view = webViewRef ?: return@LaunchedEffect
        val target = seekRequestSeconds ?: return@LaunchedEffect
        if (!isPlayerReady || target < 0.0) return@LaunchedEffect
        view.evaluateJavascript(
            "window.cadenceControl && window.cadenceControl.seekTo($target);",
            null,
        )
    }

    DisposableEffect(config.stableRenderKey) {
        onDispose {
            mainHandler.removeCallbacksAndMessages(null)
            val view = webViewRef
            webViewRef = null
            isPlayerReady = false
            if (view != null) {
                runCatching {
                    view.evaluateJavascript("window.cadenceControl && window.cadenceControl.cleanup();", null)
                    view.removeJavascriptInterface(BRIDGE_NAME)
                    view.stopLoading()
                    view.onPause()
                    view.loadUrl("about:blank")
                    view.removeAllViews()
                    view.destroy()
                }
            }
        }
    }

    Box(
        modifier = modifier
            .widthIn(min = YouTubeIFramePolicy.MIN_VIEWPORT_DP.dp)
            .heightIn(min = YouTubeIFramePolicy.MIN_VIEWPORT_DP.dp)
            .clip(shape)
            .testTag(testTag),
    ) {
        if (embedHtml != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    WebView(context).apply {
                        setBackgroundColor(Color.Black.toArgb())
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        @Suppress("DEPRECATION")
                        settings.allowFileAccessFromFileURLs = false
                        @Suppress("DEPRECATION")
                        settings.allowUniversalAccessFromFileURLs = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        settings.setSupportMultipleWindows(false)

                        val bridge = object {
                            @JavascriptInterface
                            fun onReady() {
                                mainHandler.post {
                                    isPlayerReady = true
                                    latestOnStateChanged(YouTubeIFramePlaybackState.Ready)
                                }
                            }

                            @JavascriptInterface
                            fun onStateChanged(stateCode: Int) {
                                mainHandler.post {
                                    val mapped = when (stateCode) {
                                        0 -> YouTubeIFramePlaybackState.Ended
                                        1 -> YouTubeIFramePlaybackState.Playing
                                        2 -> YouTubeIFramePlaybackState.Paused
                                        3 -> YouTubeIFramePlaybackState.Loading
                                        5 -> YouTubeIFramePlaybackState.Ready
                                        else -> YouTubeIFramePlaybackState.Idle
                                    }
                                    latestOnStateChanged(mapped)
                                }
                            }

                            @JavascriptInterface
                            fun onTimeSeconds(seconds: Double) {
                                mainHandler.post {
                                    if (seconds.isFinite() && seconds >= 0.0) {
                                        latestOnTimeSeconds(seconds)
                                    }
                                }
                            }

                            @JavascriptInterface
                            fun onError(errorCode: Int) {
                                mainHandler.post {
                                    val kind = YouTubeEmbedErrorKind.fromIFrameErrorCode(errorCode)
                                    latestOnStateChanged(YouTubeIFramePlaybackState.Failed(kind))
                                    latestOnError(kind)
                                }
                            }
                        }

                        addJavascriptInterface(bridge, BRIDGE_NAME)
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val url = request?.url?.toString()
                                return !YouTubeIFramePolicy.isAllowedNavigationUrl(url)
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?,
                            ) {
                                if (request?.isForMainFrame == true) {
                                    val kind = YouTubeEmbedErrorKind.HTML5_ERROR
                                    latestOnStateChanged(YouTubeIFramePlaybackState.Failed(kind))
                                    latestOnError(kind)
                                }
                            }
                        }

                        loadDataWithBaseURL(
                            config.originHost,
                            embedHtml,
                            "text/html",
                            "UTF-8",
                            null,
                        )
                        webViewRef = this
                    }
                },
            )
        }
    }
}

private const val BRIDGE_NAME = "CadenceYouTubeBridge"

/**
 * Interactive, visible foreground YouTube video stage with policy attribution notice
 * and graceful fallback card when a video owner disables embedding (Errors 101/150/153).
 */
@Composable
fun ForegroundYouTubeVideoStage(
    videoId: String,
    originHost: String = YouTubeIFramePolicy.DEFAULT_ORIGIN_HOST,
    isVideoActive: Boolean = true,
    onOpenInYouTube: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val embedConfig = remember(videoId, originHost) {
        YouTubeEmbedConfig(
            videoId = videoId,
            muted = false,
            loopEnabled = false,
            startSeconds = 0,
            endSeconds = null,
            showControls = true,
            autoplay = true,
            originHost = YouTubeIFramePolicy.normalizeOriginHost(originHost),
            useNoCookieHost = false,
        )
    }
    var embedError by remember(videoId) { mutableStateOf<YouTubeEmbedErrorKind?>(null) }

    androidx.compose.foundation.layout.Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("full_player_youtube_video_stage"),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
    ) {
        val currentError = embedError
        if (currentError != null) {
            androidx.compose.material3.Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = YouTubeIFramePolicy.MIN_VIEWPORT_DP.dp)
                    .testTag("full_player_video_error_card"),
            ) {
                androidx.compose.foundation.layout.Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                    horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                ) {
                    androidx.compose.material3.Text(
                        text = androidx.compose.ui.res.stringResource(com.example.R.string.youtube_video_error_title),
                        style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    androidx.compose.material3.Text(
                        text = currentError.userMessage,
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        } else {
            YouTubeIFramePlayerView(
                config = embedConfig,
                isPlaying = isVideoActive,
                onError = { err -> embedError = err },
                onStateChanged = { state ->
                    if (state is YouTubeIFramePlaybackState.Failed) {
                        embedError = state.kind
                    }
                },
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .heightIn(min = YouTubeIFramePolicy.MIN_VIEWPORT_DP.dp),
                testTag = "full_player_youtube_video_webview",
            )
        }

        androidx.compose.material3.Surface(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
            color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f),
            modifier = Modifier
                .padding(top = 12.dp)
                .testTag("full_player_video_foreground_notice"),
        ) {
            androidx.compose.material3.Text(
                text = androidx.compose.ui.res.stringResource(com.example.R.string.youtube_video_foreground_notice),
                style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

