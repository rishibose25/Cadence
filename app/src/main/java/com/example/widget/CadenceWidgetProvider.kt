package com.example.widget

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.example.MainActivity
import com.example.R
import com.example.diagnostics.CadenceDiagnosticsLog
import com.example.playback.CadencePlaybackService

/**
 * Home-screen mini-player widget for Cadence.
 * Dispatches transport actions cleanly through Media3 MediaController without
 * crashing under Android 12+ background ForegroundServiceStartNotAllowedException limits.
 */
@OptIn(UnstableApi::class)
class CadenceWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val state = CadenceWidgetStateStore.load(context)
        appWidgetIds.forEach { appWidgetId ->
            val views = buildRemoteViews(context, state)
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (action !in TRANSPORT_ACTIONS) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        val token = SessionToken(appContext, ComponentName(appContext, CadencePlaybackService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()

        future.addListener(
            {
                var controller: MediaController? = null
                try {
                    controller = future.get()
                    when (action) {
                        ACTION_PLAY_PAUSE -> {
                            if (controller.isPlaying) {
                                controller.pause()
                            } else {
                                if (controller.playbackState == Player.STATE_IDLE && controller.mediaItemCount > 0) {
                                    controller.prepare()
                                }
                                controller.play()
                            }
                        }
                        ACTION_NEXT -> {
                            if (controller.hasNextMediaItem()) {
                                controller.seekToNextMediaItem()
                            }
                        }
                        ACTION_PREVIOUS -> {
                            if (controller.hasPreviousMediaItem() || controller.currentPosition > 3_000L) {
                                controller.seekToPrevious()
                            }
                        }
                    }
                    val current = CadenceWidgetStateStore.load(appContext)
                    val refreshed = current.copy(isPlaying = controller.isPlaying)
                    CadenceWidgetStateStore.save(appContext, refreshed)
                    requestUpdate(appContext)
                } catch (t: Throwable) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (t is ForegroundServiceStartNotAllowedException || t.cause is ForegroundServiceStartNotAllowedException)
                    ) {
                        CadenceDiagnosticsLog.warn("Widget", "Background FGS start blocked on widget action $action")
                        openAppFallback(appContext)
                    } else {
                        CadenceDiagnosticsLog.warn("Widget", "Widget action $action deferred: ${t.message}")
                    }
                } finally {
                    runCatching { controller?.let { MediaController.releaseFuture(future) } }
                    runCatching { pendingResult.finish() }
                }
            },
            ContextCompat.getMainExecutor(appContext),
        )
    }

    private fun openAppFallback(context: Context) {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
            )
        }
    }

    companion object {
        const val ACTION_PLAY_PAUSE = "com.example.cadence.widget.ACTION_PLAY_PAUSE"
        const val ACTION_NEXT = "com.example.cadence.widget.ACTION_NEXT"
        const val ACTION_PREVIOUS = "com.example.cadence.widget.ACTION_PREVIOUS"

        private val TRANSPORT_ACTIONS = setOf(
            ACTION_PLAY_PAUSE,
            ACTION_NEXT,
            ACTION_PREVIOUS,
        )

        fun requestUpdate(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext)
            val component = ComponentName(appContext, CadenceWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            val state = CadenceWidgetStateStore.load(appContext)
            ids.forEach { id ->
                manager.updateAppWidget(id, buildRemoteViews(appContext, state))
            }
        }

        fun buildRemoteViews(context: Context, state: WidgetPlaybackState): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_cadence_player)

            val title = state.title.ifBlank { context.getString(R.string.widget_idle_title) }
            val subtitle = state.artist.ifBlank { context.getString(R.string.widget_idle_subtitle) }
            val badge = state.qualityLabel.ifBlank { context.getString(R.string.quality_preview_badge) }

            views.setTextViewText(R.id.widget_title, title)
            views.setTextViewText(R.id.widget_subtitle, subtitle)
            views.setTextViewText(R.id.widget_quality_badge, badge)

            val artRes = state.artworkRes.takeIf { it != 0 } ?: R.drawable.ic_widget_music_note
            views.setImageViewResource(R.id.widget_artwork, artRes)

            val playPauseIcon = if (state.isPlaying) {
                R.drawable.ic_widget_pause
            } else {
                R.drawable.ic_widget_play
            }
            views.setImageViewResource(R.id.widget_btn_play_pause, playPauseIcon)
            views.setContentDescription(
                R.id.widget_btn_play_pause,
                context.getString(if (state.isPlaying) R.string.cd_pause else R.string.cd_play),
            )

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val launchPending = PendingIntent.getActivity(
                context,
                100,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, launchPending)
            views.setOnClickPendingIntent(R.id.widget_btn_prev, buildActionPendingIntent(context, ACTION_PREVIOUS, 101))
            views.setOnClickPendingIntent(R.id.widget_btn_play_pause, buildActionPendingIntent(context, ACTION_PLAY_PAUSE, 102))
            views.setOnClickPendingIntent(R.id.widget_btn_next, buildActionPendingIntent(context, ACTION_NEXT, 103))

            return views
        }

        fun buildActionPendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, CadenceWidgetProvider::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
