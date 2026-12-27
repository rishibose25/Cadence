package com.example.ui.components

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.security.YtmAuthSigner
import com.example.security.YtmSessionCredentials
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.net.URI

private const val GOOGLE_SIGN_IN_URL =
    "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com%2F&service=youtube"
private const val YTM_ORIGIN = "https://music.youtube.com"
private const val YOUTUBE_ORIGIN = "https://www.youtube.com"
private const val YOUTUBE_APEX_ORIGIN = "https://youtube.com"
private const val COOKIE_POLL_INTERVAL_MS = 200L
private const val YTCFG_GRACE_TIMEOUT_MS = 250L

/**
 * Full-screen isolated ephemeral WebView for Google account sign-in into YouTube Music.
 *
 * Optimised for instant post-credential completion:
 * 1. Waits for stale cookie wipe callback before starting login (prevents cookie-wipe races).
 * 2. Detects valid `SAPISID` / `__Secure-3PAPISID` session cookies immediately during auth
 *    redirect (`onPageStarted`, `onPageCommitVisible`, `doUpdateVisitedHistory`, and a 200 ms
 *    redirect poll) instead of waiting for the full YouTube Music SPA `onPageFinished`.
 * 3. Blocks heavy image/font/media/stylesheet subresources on `music.youtube.com` so the
 *    post-login landing finishes in milliseconds.
 * 4. Caps optional `ytcfg` JS extraction at 250 ms and invokes [onCredentialsCaptured] BEFORE
 *    tearing down WebView caches/cookies so the UI never freezes after signing in.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun GoogleAccountSignInDialog(
    onCredentialsCaptured: (YtmSessionCredentials) -> Unit,
    onDismiss: () -> Unit,
    onFallbackToBrowser: (() -> Unit)? = null,
) {
    val latestCaptured by rememberUpdatedState(onCredentialsCaptured)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val latestFallbackToBrowser by rememberUpdatedState(onFallbackToBrowser)

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var currentHost by remember { mutableStateOf("accounts.google.com") }
    var completingSignIn by remember { mutableStateOf(false) }
    var captureAttempted by remember { mutableStateOf(false) }
    var sessionCaptured by remember { mutableStateOf(false) }
    var leftLoginPage by remember { mutableStateOf(false) }
    var disposed by remember { mutableStateOf(false) }
    var rendererCrashed by remember { mutableStateOf(false) }
    var useSoftwareLayer by remember { mutableStateOf(false) }
    var renderAttempt by remember { mutableIntStateOf(0) }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val json = remember { Json { ignoreUnknownKeys = true } }

    fun readBestYtmCookieHeader(): String {
        val cm = CookieManager.getInstance()
        val candidates = listOf(
            runCatching { cm.getCookie(YTM_ORIGIN) }.getOrNull().orEmpty(),
            runCatching { cm.getCookie(YOUTUBE_ORIGIN) }.getOrNull().orEmpty(),
            runCatching { cm.getCookie(YOUTUBE_APEX_ORIGIN) }.getOrNull().orEmpty(),
        )
        return candidates.firstOrNull { YtmAuthSigner.extractCredentials(it) != null }
            ?: candidates.firstOrNull { it.isNotBlank() }.orEmpty()
    }

    fun finishWithCredentials(view: WebView, creds: YtmSessionCredentials) {
        if (sessionCaptured || disposed) return
        sessionCaptured = true
        completingSignIn = true
        mainHandler.removeCallbacksAndMessages(null)
        // Deliver credentials FIRST so the dialog closes immediately with zero UI-thread stall.
        latestCaptured(creds)
        webViewRef = null
        mainHandler.post {
            wipeAndDestroyWebView(view, isRendererDead = rendererCrashed, clearEphemeralData = true)
        }
    }

    fun captureFromWebView(
        view: WebView,
        forceEvenIfEarly: Boolean,
        tryExtractYtCfg: Boolean,
    ) {
        if (sessionCaptured || disposed || rendererCrashed || webViewRef !== view) return
        val cookieHeader = readBestYtmCookieHeader()
        val fastCreds = YtmAuthSigner.extractCredentials(cookieHeader) ?: return

        if (captureAttempted && !forceEvenIfEarly) return
        captureAttempted = true
        completingSignIn = true

        // Fast path: when redirected or forced without waiting for JS, finish immediately.
        if (!tryExtractYtCfg) {
            finishWithCredentials(view, fastCreds)
            return
        }

        // Bounded grace window (250 ms) for optional visitorData / dataSyncId from ytcfg.
        var resolved = false
        val timeoutRunnable = Runnable {
            if (!resolved && !sessionCaptured && !disposed) {
                resolved = true
                val latestHeader = readBestYtmCookieHeader().ifBlank { cookieHeader }
                val creds = YtmAuthSigner.extractCredentials(latestHeader) ?: fastCreds
                finishWithCredentials(view, creds)
            }
        }
        mainHandler.postDelayed(timeoutRunnable, YTCFG_GRACE_TIMEOUT_MS)

        val cfgScript = """
            (function() {
                try {
                    var cfg = (window.ytcfg && typeof window.ytcfg.get === 'function') ? window.ytcfg : null;
                    return JSON.stringify({
                        visitorData: cfg ? (cfg.get('VISITOR_DATA') || '') : '',
                        dataSyncId: cfg ? (cfg.get('DATASYNC_ID') || '') : ''
                    });
                } catch (e) {
                    return JSON.stringify({ visitorData: '', dataSyncId: '' });
                }
            })();
        """.trimIndent()

        runCatching {
            view.evaluateJavascript(cfgScript) { rawResult ->
                if (resolved || sessionCaptured || disposed) return@evaluateJavascript
                resolved = true
                mainHandler.removeCallbacks(timeoutRunnable)
                var visitorData: String? = null
                var dataSyncId: String? = null
                runCatching {
                    val decoded = rawResult?.let {
                        json.decodeFromString<String>(it)
                    } ?: "{}"
                    val obj = json.parseToJsonElement(decoded).jsonObject
                    visitorData = obj["visitorData"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    dataSyncId = obj["dataSyncId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                }
                val finalCookies = readBestYtmCookieHeader().ifBlank { cookieHeader }
                val creds = YtmAuthSigner.extractCredentials(
                    rawCookieHeader = finalCookies,
                    visitorData = visitorData,
                    dataSyncId = dataSyncId,
                ) ?: fastCreds
                finishWithCredentials(view, creds)
            }
        }.onFailure {
            if (!resolved) {
                resolved = true
                mainHandler.removeCallbacks(timeoutRunnable)
                finishWithCredentials(view, fastCreds)
            }
        }
    }

    val pollRunnable = remember {
        object : Runnable {
            override fun run() {
                if (sessionCaptured || disposed || rendererCrashed) return
                val view = webViewRef ?: return
                if (leftLoginPage) {
                    val cookieHeader = readBestYtmCookieHeader()
                    if (YtmAuthSigner.extractCredentials(cookieHeader) != null) {
                        val isOnYtm = currentHost == "music.youtube.com"
                        captureFromWebView(
                            view = view,
                            forceEvenIfEarly = false,
                            tryExtractYtCfg = isOnYtm,
                        )
                        return
                    }
                }
                mainHandler.postDelayed(this, COOKIE_POLL_INTERVAL_MS)
            }
        }
    }

    fun startRedirectPolling() {
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, COOKIE_POLL_INTERVAL_MS)
    }

    fun updateNavigationHostAndCheck(view: WebView?, rawUrl: String?, pageCommitted: Boolean) {
        if (view == null || rawUrl.isNullOrBlank() || sessionCaptured || disposed) return
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path?.lowercase().orEmpty()
        if (host.isNotBlank()) {
            currentHost = host
        }
        val isRedirectPhase = isAuthRedirectUrl(host, path)
        if (isRedirectPhase && !leftLoginPage) {
            leftLoginPage = true
            startRedirectPolling()
        }
        if (isYouTubeTargetHost(host)) {
            completingSignIn = true
            captureFromWebView(
                view = view,
                forceEvenIfEarly = false,
                tryExtractYtCfg = pageCommitted && host == "music.youtube.com",
            )
        } else if (isRedirectPhase) {
            // Check immediately during SetSID / CheckCookie hops as cookies arrive before landing.
            val cookieHeader = readBestYtmCookieHeader()
            if (YtmAuthSigner.extractCredentials(cookieHeader) != null) {
                captureFromWebView(
                    view = view,
                    forceEvenIfEarly = false,
                    tryExtractYtCfg = false,
                )
            }
        }
    }

    fun dismissAndCleanup() {
        disposed = true
        mainHandler.removeCallbacksAndMessages(null)
        val view = webViewRef
        webViewRef = null
        latestDismiss()
        if (view != null) {
            mainHandler.post {
                wipeAndDestroyWebView(view, isRendererDead = rendererCrashed, clearEphemeralData = true)
            }
        }
    }

    Dialog(
        onDismissRequest = { dismissAndCleanup() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BackHandler {
            val view = webViewRef
            if (view != null && view.canGoBack() && !completingSignIn) {
                view.goBack()
            } else {
                dismissAndCleanup()
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                disposed = true
                mainHandler.removeCallbacksAndMessages(null)
                webViewRef?.let { view ->
                    webViewRef = null
                    mainHandler.post {
                        wipeAndDestroyWebView(view, isRendererDead = rendererCrashed, clearEphemeralData = true)
                    }
                }
            }
        }

        Surface(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .testTag("google_signin_dialog"),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(
                        onClick = { dismissAndCleanup() },
                        modifier = Modifier.testTag("google_signin_close_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.cd_close),
                        )
                    }

                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Column {
                            Text(
                                text = stringResource(R.string.account_signin_dialog_title),
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (completingSignIn) {
                                    stringResource(R.string.account_signin_completing)
                                } else {
                                    currentHost
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (completingSignIn) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    TextButton(
                        onClick = {
                            webViewRef?.let {
                                captureFromWebView(
                                    view = it,
                                    forceEvenIfEarly = true,
                                    tryExtractYtCfg = false,
                                )
                            }
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("google_signin_done_button"),
                    ) {
                        Text(stringResource(R.string.account_signin_action_done))
                    }
                }

                if (completingSignIn) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else if (loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Text(
                    text = stringResource(R.string.account_signin_isolation_notice),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                )

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (rendererCrashed) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp)
                                .testTag("google_signin_renderer_crashed_card"),
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = stringResource(R.string.account_signin_renderer_crashed_title),
                                style = MaterialTheme.typography.titleMedium,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = stringResource(R.string.account_signin_renderer_crashed_desc),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                            Button(
                                onClick = {
                                    rendererCrashed = false
                                    useSoftwareLayer = true
                                    captureAttempted = false
                                    completingSignIn = false
                                    leftLoginPage = false
                                    loadProgress = 0
                                    renderAttempt += 1
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("google_signin_retry_compat_button"),
                            ) {
                                Text(stringResource(R.string.action_retry))
                            }
                            if (latestFallbackToBrowser != null) {
                                OutlinedButton(
                                    onClick = {
                                        disposed = true
                                        mainHandler.removeCallbacksAndMessages(null)
                                        val view = webViewRef
                                        webViewRef = null
                                        latestFallbackToBrowser?.invoke()
                                        if (view != null) {
                                            mainHandler.post {
                                                wipeAndDestroyWebView(view, isRendererDead = true, clearEphemeralData = true)
                                            }
                                        }
                                    },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("google_signin_fallback_browser_button"),
                                ) {
                                    Text(stringResource(R.string.account_action_sign_in_browser))
                                }
                            }
                        }
                    } else {
                        key(renderAttempt) {
                            AndroidView(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("google_signin_webview"),
                                factory = { context ->
                                    val cm = CookieManager.getInstance()
                                    cm.setAcceptCookie(true)

                                    WebView(context).apply {
                                        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
                                        if (useSoftwareLayer) {
                                            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                                        }
                                        cm.setAcceptThirdPartyCookies(this, true)
                                        settings.javaScriptEnabled = true
                                        settings.domStorageEnabled = true
                                        settings.databaseEnabled = false
                                        settings.allowFileAccess = false
                                        settings.allowContentAccess = false
                                        settings.cacheMode = WebSettings.LOAD_DEFAULT
                                        @Suppress("DEPRECATION")
                                        settings.allowFileAccessFromFileURLs = false
                                        @Suppress("DEPRECATION")
                                        settings.allowUniversalAccessFromFileURLs = false
                                        @Suppress("DEPRECATION")
                                        settings.saveFormData = false
                                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                        settings.setSupportMultipleWindows(false)

                                        val instance = this
                                        webChromeClient = object : WebChromeClient() {
                                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                                loadProgress = newProgress.coerceIn(0, 100)
                                            }
                                        }

                                        webViewClient = object : WebViewClient() {
                                            override fun shouldOverrideUrlLoading(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                            ): Boolean {
                                                val url = request?.url?.toString() ?: return true
                                                if (!isAllowedAuthNavigation(url)) return true
                                                updateNavigationHostAndCheck(view, url, pageCommitted = false)
                                                return false
                                            }

                                            override fun shouldInterceptRequest(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                            ): WebResourceResponse? {
                                                val reqUrl = request?.url ?: return null
                                                val host = reqUrl.host?.lowercase().orEmpty()
                                                val path = reqUrl.path?.lowercase().orEmpty()
                                                // Only prune heavy SPA artwork, media, fonts, and beacons once
                                                // credentials have been accepted and redirect starts.
                                                if (leftLoginPage && shouldDropPostAuthSubresource(host, path, request.isForMainFrame)) {
                                                    return WebResourceResponse(
                                                        "text/plain",
                                                        "utf-8",
                                                        204,
                                                        "No Content",
                                                        emptyMap(),
                                                        ByteArrayInputStream(ByteArray(0)),
                                                    )
                                                }
                                                return null
                                            }

                                            override fun onPageStarted(
                                                view: WebView?,
                                                url: String?,
                                                favicon: android.graphics.Bitmap?,
                                            ) {
                                                super.onPageStarted(view, url, favicon)
                                                updateNavigationHostAndCheck(view, url, pageCommitted = false)
                                            }

                                            override fun doUpdateVisitedHistory(
                                                view: WebView?,
                                                url: String?,
                                                isReload: Boolean,
                                            ) {
                                                super.doUpdateVisitedHistory(view, url, isReload)
                                                updateNavigationHostAndCheck(view, url, pageCommitted = false)
                                            }

                                            override fun onPageCommitVisible(view: WebView?, url: String?) {
                                                super.onPageCommitVisible(view, url)
                                                updateNavigationHostAndCheck(view, url, pageCommitted = true)
                                            }

                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                super.onPageFinished(view, url)
                                                updateNavigationHostAndCheck(view, url, pageCommitted = true)
                                            }

                                            override fun onRenderProcessGone(
                                                view: WebView?,
                                                detail: RenderProcessGoneDetail?,
                                            ): Boolean {
                                                val didCrash = detail?.didCrash() == true
                                                Log.w(TAG, "Sign-in WebView renderer gone (didCrash=$didCrash, swLayer=$useSoftwareLayer)")
                                                mainHandler.removeCallbacksAndMessages(null)
                                                if (webViewRef === view) {
                                                    webViewRef = null
                                                }
                                                view?.let {
                                                    wipeAndDestroyWebView(
                                                        view = it,
                                                        isRendererDead = true,
                                                        clearEphemeralData = false,
                                                    )
                                                }
                                                if (!disposed && !sessionCaptured) {
                                                    if (!useSoftwareLayer) {
                                                        useSoftwareLayer = true
                                                        captureAttempted = false
                                                        completingSignIn = false
                                                        leftLoginPage = false
                                                        loadProgress = 0
                                                        renderAttempt += 1
                                                    } else {
                                                        completingSignIn = false
                                                        rendererCrashed = true
                                                    }
                                                }
                                                // Always return true so Android does not kill the host app process.
                                                return true
                                            }
                                        }

                                        webViewRef = instance
                                        if (renderAttempt == 0) {
                                            // Ensure stale cookie removal finishes BEFORE loading login so it never
                                            // races against and wipes freshly issued auth cookies.
                                            cm.removeAllCookies {
                                                mainHandler.post {
                                                    if (!disposed && !sessionCaptured && !rendererCrashed && webViewRef === instance) {
                                                        runCatching { WebStorage.getInstance().deleteAllData() }
                                                        runCatching { instance.loadUrl(GOOGLE_SIGN_IN_URL) }
                                                    }
                                                }
                                            }
                                        } else {
                                            runCatching { instance.loadUrl(GOOGLE_SIGN_IN_URL) }
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun isYouTubeTargetHost(host: String): Boolean =
    host == "music.youtube.com" || host == "www.youtube.com" || host == "youtube.com"

private fun isAuthRedirectUrl(host: String, path: String): Boolean {
    if (isYouTubeTargetHost(host)) return true
    if (host == "accounts.youtube.com" && (path.contains("setsid") || path.contains("checkconnection"))) {
        return true
    }
    if (host == "accounts.google.com" && (path.contains("checkcookie") || path.contains("setsid"))) {
        return true
    }
    return false
}

private fun shouldDropPostAuthSubresource(
    host: String,
    path: String,
    isMainFrame: Boolean,
): Boolean {
    if (isMainFrame) return false
    // Never touch Google Sign-In challenge / CAPTCHA / 2FA assets on accounts.google.com.
    if (host == "accounts.google.com" || host.endsWith(".accounts.google.com")) return false
    if (host.endsWith(".googlevideo.com") || host == "googlevideo.com") return true
    if (host == "i.ytimg.com" || host.endsWith(".ytimg.com") || host.endsWith(".ggpht.com")) return true
    if (host == "fonts.gstatic.com" || host == "lh3.googleusercontent.com") return true
    if (host == "music.youtube.com") {
        return path.endsWith(".png") ||
            path.endsWith(".jpg") ||
            path.endsWith(".jpeg") ||
            path.endsWith(".webp") ||
            path.endsWith(".woff2") ||
            path.endsWith(".woff") ||
            path.endsWith(".css") ||
            path.startsWith("/youtubei/v1/log_event") ||
            path.startsWith("/api/stats/")
    }
    return false
}

private fun isAllowedAuthNavigation(rawUrl: String): Boolean {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
    if (uri.scheme?.lowercase() != "https") return false
    val host = uri.host?.lowercase() ?: return false
    return host == "music.youtube.com" ||
        host == "youtube.com" ||
        host == "www.youtube.com" ||
        host == "accounts.youtube.com" ||
        host == "accounts.google.com" ||
        host == "myaccount.google.com" ||
        host == "gds.google.com" ||
        host.endsWith(".accounts.google.com") ||
        host.endsWith(".youtube.com")
}

private const val TAG = "GoogleAccountSignIn"

private fun wipeAndDestroyWebView(
    view: WebView,
    isRendererDead: Boolean,
    clearEphemeralData: Boolean,
) {
    runCatching {
        if (!isRendererDead) {
            view.stopLoading()
            view.onPause()
            view.clearHistory()
        }
        view.webViewClient = WebViewClient()
        view.webChromeClient = null
        (view.parent as? ViewGroup)?.removeView(view)
        view.removeAllViews()
        view.destroy()
    }
    if (clearEphemeralData) {
        // Clear ephemeral WebView cookies/storage asynchronously after teardown so the UI thread stays responsive.
        runCatching {
            WebStorage.getInstance().deleteAllData()
            val cm = CookieManager.getInstance()
            cm.removeAllCookies {
                runCatching { cm.flush() }
            }
        }
    }
}
