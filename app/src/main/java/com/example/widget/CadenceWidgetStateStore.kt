package com.example.widget

import android.content.Context
import com.example.R
import com.example.ui.model.ArtworkResResolver

data class WidgetPlaybackState(
    val trackId: String? = null,
    val title: String = "",
    val artist: String = "",
    val albumTitle: String = "",
    val qualityLabel: String = "",
    val isPlaying: Boolean = false,
    val artworkRes: Int = R.drawable.ic_widget_music_note,
)

/**
 * Lightweight SharedPreferences store for home-screen widget metadata.
 * Excluded from Auto Backup via backup_rules.xml (`cadence_widget_state.xml`).
 */
object CadenceWidgetStateStore {
    private const val PREFS_NAME = "cadence_widget_state"
    private const val KEY_TRACK_ID = "track_id"
    private const val KEY_TITLE = "title"
    private const val KEY_ARTIST = "artist"
    private const val KEY_ALBUM = "album"
    private const val KEY_QUALITY = "quality"
    private const val KEY_IS_PLAYING = "is_playing"
    private const val KEY_ARTWORK_RES = "artwork_res"

    fun save(context: Context, state: WidgetPlaybackState) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TRACK_ID, state.trackId)
            .putString(KEY_TITLE, state.title)
            .putString(KEY_ARTIST, state.artist)
            .putString(KEY_ALBUM, state.albumTitle)
            .putString(KEY_QUALITY, state.qualityLabel)
            .putBoolean(KEY_IS_PLAYING, state.isPlaying)
            .putInt(KEY_ARTWORK_RES, state.artworkRes)
            .apply()
    }

    fun load(context: Context): WidgetPlaybackState {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val trackId = prefs.getString(KEY_TRACK_ID, null)
        val storedRes = prefs.getInt(KEY_ARTWORK_RES, R.drawable.ic_widget_music_note)
        return WidgetPlaybackState(
            trackId = trackId,
            title = prefs.getString(KEY_TITLE, "").orEmpty(),
            artist = prefs.getString(KEY_ARTIST, "").orEmpty(),
            albumTitle = prefs.getString(KEY_ALBUM, "").orEmpty(),
            qualityLabel = prefs.getString(KEY_QUALITY, "").orEmpty(),
            isPlaying = prefs.getBoolean(KEY_IS_PLAYING, false),
            artworkRes = ArtworkResResolver.resolveWidgetArtwork(trackId, storedRes),
        )
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}
