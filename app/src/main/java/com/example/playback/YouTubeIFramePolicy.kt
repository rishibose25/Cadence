package com.example.playback

import java.net.URI

/**
 * Error classifications returned by the official YouTube IFrame Player API
 * and WebView wrapper.
 */
enum class YouTubeEmbedErrorKind(val userMessage: String) {
    INVALID_PARAM("This video identifier or configuration is invalid."),
    HTML5_ERROR("The video player encountered a playback error."),
    NOT_FOUND("This video was removed or is set to private."),
    EMBED_DISALLOWED("The video owner does not allow embedded playback."),
    MISSING_REFERER("Embedded playback requires a valid HTTPS origin."),
    RENDERER_CRASHED("The video renderer stopped unexpectedly. Try again or open in YouTube."),
    UNKNOWN("This video could not be played right now."),
    ;

    companion object {
        fun fromIFrameErrorCode(code: Int): YouTubeEmbedErrorKind = when (code) {
            2 -> INVALID_PARAM
            5 -> HTML5_ERROR
            100 -> NOT_FOUND
            101, 150 -> EMBED_DISALLOWED
            153 -> MISSING_REFERER
            else -> UNKNOWN
        }
    }
}

/**
 * Lifecycle state emitted by the embedded YouTube IFrame player.
 */
sealed interface YouTubeIFramePlaybackState {
    data object Idle : YouTubeIFramePlaybackState
    data object Loading : YouTubeIFramePlaybackState
    data object Ready : YouTubeIFramePlaybackState
    data object Playing : YouTubeIFramePlaybackState
    data object Paused : YouTubeIFramePlaybackState
    data object Ended : YouTubeIFramePlaybackState
    data class Failed(val kind: YouTubeEmbedErrorKind) : YouTubeIFramePlaybackState
}

/**
 * Immutable configuration for a YouTube IFrame embed session.
 */
data class YouTubeEmbedConfig(
    val videoId: String,
    val muted: Boolean = false,
    val loopEnabled: Boolean = false,
    val startSeconds: Int = 0,
    val endSeconds: Int? = null,
    val showControls: Boolean = true,
    val autoplay: Boolean = true,
    val originHost: String = YouTubeIFramePolicy.DEFAULT_ORIGIN_HOST,
    val useNoCookieHost: Boolean = false,
) {
    val stableRenderKey: String
        get() = listOf(
            videoId.trim(),
            muted,
            loopEnabled,
            startSeconds.coerceAtLeast(0),
            endSeconds ?: "",
            showControls,
            autoplay,
            YouTubeIFramePolicy.normalizeOriginHost(originHost),
            useNoCookieHost,
        ).joinToString("|")
}

/**
 * Policy helpers, allowlists, and HTML builder for the hardened YouTube
 * IFrame Player WebView host.
 */
object YouTubeIFramePolicy {
    const val MIN_VIEWPORT_DP = 200
    const val DEFAULT_ORIGIN_HOST = "https://www.youtube.com"

    private val videoIdRegex = Regex("^[A-Za-z0-9_-]{11}$")
    private val allowedNavigationHosts = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "music.youtube.com",
        "www.youtube-nocookie.com",
        "youtu.be",
    )

    fun isValidVideoId(rawVideoId: String): Boolean = videoIdRegex.matches(rawVideoId.trim())

    fun normalizeOriginHost(rawOrigin: String): String {
        val candidate = rawOrigin.trim().removeSuffix("/")
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return DEFAULT_ORIGIN_HOST
        val scheme = uri.scheme?.lowercase() ?: return DEFAULT_ORIGIN_HOST
        val host = uri.host?.lowercase() ?: return DEFAULT_ORIGIN_HOST
        if (scheme != "https") return DEFAULT_ORIGIN_HOST
        val portPart = if (uri.port in 1..65535 && uri.port != 443) ":${uri.port}" else ""
        return "https://$host$portPart"
    }

    fun isAllowedNavigationUrl(rawUrl: String?): Boolean {
        val candidate = rawUrl?.trim().orEmpty()
        if (candidate.isEmpty()) return false
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() != "https") return false
        val host = uri.host?.lowercase() ?: return false
        return host in allowedNavigationHosts
    }

    fun buildEmbedHtml(config: YouTubeEmbedConfig): String {
        val safeVideoId = config.videoId.trim()
        require(isValidVideoId(safeVideoId)) { "Invalid YouTube video ID" }
        val start = config.startSeconds.coerceAtLeast(0)
        val end = config.endSeconds?.takeIf { it > start }
        val safeOrigin = normalizeOriginHost(config.originHost)
        val embedHost = if (config.useNoCookieHost) {
            "https://www.youtube-nocookie.com"
        } else {
            "https://www.youtube.com"
        }

        val endVarEntry = if (end != null) ",\n                    end: $end" else ""
        val playlistEntry = if (config.loopEnabled) {
            ",\n                    playlist: '${escapeJsSingleQuoted(safeVideoId)}'"
        } else {
            ""
        }

        return """
            <!DOCTYPE html>
            <html lang="en">
            <head>
                <meta charset="utf-8" />
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
                <meta name="referrer" content="strict-origin-when-cross-origin" />
                <style>
                    html, body, #player {
                        margin: 0;
                        padding: 0;
                        width: 100%;
                        height: 100%;
                        background-color: #000000;
                        overflow: hidden;
                    }
                </style>
            </head>
            <body>
                <div id="player"></div>
                <script src="https://www.youtube.com/iframe_api"></script>
                <script>
                    (function () {
                        var player = null;
                        var progressTimer = null;
                        var destroyed = false;

                        function stopTimer() {
                            if (progressTimer !== null) {
                                clearInterval(progressTimer);
                                progressTimer = null;
                            }
                        }

                        function startTimer() {
                            stopTimer();
                            progressTimer = setInterval(function () {
                                if (destroyed || !player || typeof player.getCurrentTime !== 'function') return;
                                try {
                                    var t = player.getCurrentTime();
                                    if (typeof t === 'number' && isFinite(t) && t >= 0) {
                                        window.CadenceYouTubeBridge && window.CadenceYouTubeBridge.onTimeSeconds(t);
                                    }
                                } catch (_) {}
                            }, 500);
                        }

                        window.cadenceControl = {
                            play: function () {
                                if (destroyed || !player || typeof player.playVideo !== 'function') return;
                                try { player.playVideo(); } catch (_) {}
                            },
                            pause: function () {
                                if (destroyed || !player || typeof player.pauseVideo !== 'function') return;
                                try { player.pauseVideo(); } catch (_) {}
                            },
                            seekTo: function (seconds) {
                                if (destroyed || !player || typeof player.seekTo !== 'function') return;
                                try { player.seekTo(Number(seconds) || 0, true); } catch (_) {}
                            },
                            cleanup: function () {
                                destroyed = true;
                                stopTimer();
                                if (player && typeof player.destroy === 'function') {
                                    try { player.destroy(); } catch (_) {}
                                }
                                player = null;
                            }
                        };

                        window.onYouTubeIframeAPIReady = function () {
                            if (destroyed) return;
                            player = new YT.Player('player', {
                                width: '100%',
                                height: '100%',
                                host: '${escapeJsSingleQuoted(embedHost)}',
                                videoId: '${escapeJsSingleQuoted(safeVideoId)}',
                                playerVars: {
                                    autoplay: ${if (config.autoplay) 1 else 0},
                                    controls: ${if (config.showControls) 1 else 0},
                                    loop: ${if (config.loopEnabled) 1 else 0},
                                    mute: ${if (config.muted) 1 else 0},
                                    start: $start,
                                    playsinline: 1,
                                    rel: 0,
                                    modestbranding: 1,
                                    enablejsapi: 1,
                                    origin: '${escapeJsSingleQuoted(safeOrigin)}'$endVarEntry$playlistEntry
                                },
                                events: {
                                    onReady: function () {
                                        if (destroyed) return;
                                        window.CadenceYouTubeBridge && window.CadenceYouTubeBridge.onReady();
                                    },
                                    onStateChange: function (event) {
                                        if (destroyed || !event) return;
                                        var code = Number(event.data);
                                        if (code === 1) {
                                            startTimer();
                                        } else {
                                            stopTimer();
                                        }
                                        window.CadenceYouTubeBridge && window.CadenceYouTubeBridge.onStateChanged(code);
                                    },
                                    onError: function (event) {
                                        if (destroyed || !event) return;
                                        stopTimer();
                                        window.CadenceYouTubeBridge && window.CadenceYouTubeBridge.onError(Number(event.data));
                                    }
                                }
                            });
                        };
                    })();
                </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun escapeJsSingleQuoted(value: String): String =
        value
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\r", "")
            .replace("\n", "")
            .replace("<", "\\u003C")
            .replace(">", "\\u003E")
}
