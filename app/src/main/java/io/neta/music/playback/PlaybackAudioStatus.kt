package io.neta.music.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow

internal data class PlaybackAudioFormat(val songKey: String, val url: String, val bitrate: Int) {
    @UnstableApi
    fun matches(item: MediaItem?): Boolean =
        item?.mediaId == songKey && item.localConfiguration?.uri?.toString() == url
}

internal object PlaybackAudioStatus {
    val current = MutableStateFlow<PlaybackAudioFormat?>(null)
}
