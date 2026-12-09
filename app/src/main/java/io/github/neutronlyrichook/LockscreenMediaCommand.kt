package io.github.neutronlyrichook

import android.media.MediaMetadata
import android.os.Bundle

internal object LockscreenMediaCommand {
    const val BRIDGE_TRANSLATION = "io.github.andrealtb.lockscreenlyrics.action.TOGGLE_TRANSLATION"
    const val BIND_HEART = "io.github.neutronlyrichook.action.BIND_LOCKSCREEN_HEART"
    const val TOGGLE_HEART = "io.github.neutronlyrichook.action.TOGGLE_LOCKSCREEN_HEART"
    const val REQUEST_TRANSLATION = "io.github.neutronlyrichook.action.REQUEST_LOCKSCREEN_TRANSLATION"
    const val LYRIC_INFO = "lyricInfo"

    data class Track(val id: String, val title: String, val artist: String, val album: String) {
        fun toExtras() = Bundle().apply {
            putString("id", id)
            putString("title", title)
            putString("artist", artist)
            putString("album", album)
        }
    }

    fun track(metadata: MediaMetadata): Track? {
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
            .ifBlank { metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).orEmpty() }
        if (title.isBlank()) return null
        return Track(
            metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty(),
            title,
            metadata.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
            metadata.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        )
    }

    fun track(extras: Bundle): Track? {
        val title = extras.getString("title").orEmpty()
        if (title.isBlank()) return null
        return Track(extras.getString("id").orEmpty(), title,
            extras.getString("artist").orEmpty(), extras.getString("album").orEmpty())
    }
}
