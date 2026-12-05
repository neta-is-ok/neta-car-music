package io.neta.music.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import io.neta.music.data.SavedSong
import io.neta.music.data.Song
import io.neta.music.ui.LocalPlaylistSummary
import io.neta.music.ui.MusicActions
import io.neta.music.ui.MusicUiState
import io.neta.music.ui.TrackActionsSheet
import io.neta.music.ui.isStarting
import io.neta.music.ui.components.LocalAppWindow
import io.neta.music.ui.components.SongRow
import io.neta.music.ui.components.tvFocusRing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal data class PlaylistSongHit(val song: Song, val playlists: List<String>)

@Composable
internal fun OwnPlaylistSearch(
    initialQuery: String,
    state: MusicUiState,
    favorites: List<SavedSong>,
    playlists: List<LocalPlaylistSummary>,
    actions: MusicActions,
    onBack: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf(initialQuery) }
    val keyword = query.trim()
    var hits by remember(keyword) { mutableStateOf<List<PlaylistSongHit>?>(null) }
    var failed by remember(keyword) { mutableStateOf(false) }
    var trackActions by remember { mutableStateOf<Song?>(null) }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val gutter = LocalAppWindow.current.gutter
    fun dismissKeyboard() {
        keyboard?.hide()
        focusManager.clearFocus()
    }

    LaunchedEffect(keyword, favorites, playlists, actions) {
        if (keyword.isNotEmpty()) {
            delay(180)
            try {
                hits = actions.searchOwnPlaylists(keyword)
                failed = false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                hits = emptyList()
                failed = true
            }
        }
    }

    val results = hits
    val queue = remember(results) { results.orEmpty().map { it.song } }
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = gutter, vertical = 12.dp)) {
        TextButton(
            onClick = { dismissKeyboard(); onBack() },
            modifier = Modifier.tvFocusRing(),
        ) { Text("切回全网搜索") }
        SearchField(
            value = query,
            onValueChange = { query = it },
            onSubmit = ::dismissKeyboard,
            onClear = { query = "" },
            onBack = null,
            focusRequester = focus,
            onFocused = {},
            onVoiceResult = { query = it; dismissKeyboard() },
            modifier = Modifier.fillMaxWidth(),
            placeholder = "在我的歌单中找歌",
        )
        val message = when {
            keyword.isEmpty() -> "搜索收藏和本机已有的歌单曲目"
            results == null -> "正在查找…"
            failed -> "读取歌单失败"
            results.isEmpty() -> "我的歌单里没有匹配的歌曲"
            else -> null
        }
        if (message != null) {
            Text(message, Modifier.padding(vertical = 16.dp), style = MaterialTheme.typography.bodyMedium)
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                itemsIndexed(results.orEmpty(), key = { _, hit -> hit.song.key }) { index, hit ->
                    val song = hit.song
                    SongRow(
                        title = song.title,
                        subtitle = listOf(song.artist, hit.playlists.joinToString("、"))
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        cover = song.cover,
                        index = index,
                        count = queue.size,
                        onClick = { dismissKeyboard(); actions.play(song, queue) },
                        onMore = { trackActions = song },
                        playing = state.current?.key == song.key && state.playing,
                        starting = state.isStarting(song),
                    )
                }
            }
        }
    }

    trackActions?.let { song ->
        TrackActionsSheet(
            song = song,
            favorite = favorites.any { it.key == song.key },
            playlists = playlists,
            onToggleFavorite = { actions.favorite(song) },
            onDownload = { actions.download(song) },
            onAddToPlaylist = { actions.addSongToPlaylist(it, song) },
            onOpenSource = null,
            onRemoveFromPlaylist = null,
            onDismiss = { trackActions = null },
            onOpenArtist = { actions.openArtistByName(it, song) },
        )
    }
}
