/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

import chromahub.rhythm.app.features.streaming.domain.model.StreamingPlaylist
import chromahub.rhythm.app.features.streaming.domain.model.StreamingSong
import chromahub.rhythm.app.features.streaming.domain.repository.StreamingMusicRepository
import chromahub.rhythm.app.features.streaming.presentation.screens.toLibrarySong
import chromahub.rhythm.app.shared.data.model.Song
import kotlinx.coroutines.flow.first

internal suspend fun VoiceSearch.streamingMatches(repo: StreamingMusicRepository, offline: Boolean): List<Song> {
    repo.awaitCatalogCacheLoaded()
    suspend fun tracks(title: String, performer: String): List<StreamingSong> {
        val artistKey = voiceKey(performer)
        val albumKey = voiceKey(album)
        val matches = repo.searchSongs(title).filterIsInstance<StreamingSong>().filter {
            (artistKey.isEmpty() || voiceKey(it.artist) == artistKey) &&
                (albumKey.isEmpty() || voiceKey(it.album) == albumKey)
        }
        return listOfNotNull(matches.voiceTrack(title, true, StreamingSong::title, StreamingSong::artist))
    }
    suspend fun songs(): List<StreamingSong> {
        val result = tracks(name, artist)
        if (result.isNotEmpty()) return result
        val by = splitVoiceArtist(name)
        if (by != null) return tracks(by.first, by.second)
        // Some providers only search a single tag. The synced catalog can still
        // resolve an artist and a partial title spoken together.
        val catalog = if (offline) repo.getDownloadedSongs().first()
            else repo.getSongs().first().filterIsInstance<StreamingSong>()
        val candidates = catalog.filter { it.sourceType == repo.currentService &&
            (artist.isBlank() || voiceKey(it.artist) == voiceKey(artist)) &&
            (album.isBlank() || voiceKey(it.album) == voiceKey(album)) }
        return listOfNotNull(candidates.voiceTrack(name, false, StreamingSong::title, StreamingSong::artist))
    }
    suspend fun albums(): List<StreamingSong> {
        val result = repo.searchAlbums(name).filter { artist.isBlank() || voiceKey(it.artist) == voiceKey(artist) }
            .voiceMatch(name) { it.title } ?: return emptyList()
        return repo.getAlbumSongs(result.id)
    }
    suspend fun artists(): List<StreamingSong> {
        val result = repo.searchArtists(name).voiceMatch(name) { it.name } ?: return emptyList()
        return repo.getArtistTopTracks(result.id)
    }
    suspend fun playlists(): List<StreamingSong> {
        val result = repo.searchPlaylists(name).filterIsInstance<StreamingPlaylist>()
            .voiceMatch(name) { it.name } ?: return emptyList()
        return repo.resolvePlaylist(result).getTracks()
    }
    suspend fun genres(): List<StreamingSong> = repo.getSongs().first().filterIsInstance<StreamingSong>()
        .filter { voiceKey(it.genre.orEmpty()) == voiceKey(name) }

    val selection = when {
        resume -> if (offline) repo.getDownloadedSongs().first().take(1) else repo.getRandomSongs(1)
        focus == VoiceFocus.SONG -> songs()
        focus == VoiceFocus.ARTIST -> artists()
        focus == VoiceFocus.ALBUM -> albums()
        focus == VoiceFocus.PLAYLIST -> playlists()
        focus == VoiceFocus.GENRE -> genres()
        else -> songs().ifEmpty { artists() }.ifEmpty { albums() }.ifEmpty { playlists() }.ifEmpty { genres() }
    }
    return selection.filter { it.isPlayable }.mapNotNull {
        if (offline && !repo.isDownloaded(it.id)) return@mapNotNull null
        val url = repo.getStreamingUrl(it.id)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        it.copy(streamingUrl = url).toLibrarySong()
    }
}
