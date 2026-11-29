// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.audio.james

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Each crossfade deck selects against its own track and shares only immutable presets. */
internal class JamesSongDeck(private val library: JamesLibrary) : JamesPlaybackSource by library {
    private data class Match(val base: SavedJamesPreset, val song: JamesSong, val preset: SavedJamesPreset)
    private val song = MutableStateFlow(JamesSong("", "", ""))
    @Volatile private var match: Match? = null
    private fun current(): Match? {
        val state = library.selection.value
        return match?.takeIf { state.songMatching && it.base === state.preset && it.song == song.value }
    }
    override val activeProfile: JamesProfile? get() = library.activeProfile?.let { current()?.preset?.profile ?: it }

    override fun rendered(profile: JamesProfile, rate: Int, channels: Int, frames: Int) {
        val applied = current()?.preset ?: library.selection.value.preset
        if (applied?.profile === profile) library.reportPreset(applied, rate, channels, frames)
    }

    fun observe(player: Player, scope: CoroutineScope): Job {
        fun update(md: MediaMetadata) {
            song.value = JamesSong(md.title?.toString().orEmpty(), md.artist?.toString().orEmpty(), md.genre?.toString().orEmpty())
        }
        fun updateItem() {
            val md = player.currentMediaItem?.mediaMetadata ?: MediaMetadata.EMPTY
            val live = player.mediaMetadata
            // The controller can display synchronized lyrics; the playlist retains the recording title.
            update(live.buildUpon().setTitle(md.title ?: live.title).setArtist(md.artist ?: live.artist)
                .setGenre(md.genre ?: live.genre).build())
        }
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { updateItem() }
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) { updateItem() }
        }
        player.addListener(listener)
        updateItem()
        return scope.launch {
            try {
                combine(song, library.selection, library.folder) { track, state, tree -> Triple(track,state,tree) }
                    .collectLatest { (track,state,tree) ->
                        match = null
                        val base = state.preset ?: return@collectLatest
                        if (!state.songMatching || state.active == null || tree == null ||
                            track.title.isBlank() && track.artist.isBlank()) return@collectLatest
                        val candidate = withContext(Dispatchers.IO) { library.lookupSong(tree, base, track) }
                        if (candidate != null) match = Match(base, track, candidate)
                    }
            } finally { player.removeListener(listener); match = null }
        }
    }
}
