/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

import android.os.Bundle
import android.provider.MediaStore
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import java.text.Normalizer
import java.util.Locale

internal enum class VoiceFocus { ANY, SONG, ARTIST, ALBUM, PLAYLIST, GENRE }

private val accents = Regex("\\p{M}+")
private val artistSeparator = Regex(" (?:by|de|do|da|dos|das) ", RegexOption.IGNORE_CASE)
private val addressedCommand = Regex(
    """^(?:play|tocar|toque)\s+(.+?)\s+(?:on|in|no)\s+rhythm[.!?]*$""", RegexOption.IGNORE_CASE
)
internal fun addressedVoiceQuery(text: String): String? = addressedCommand.matchEntire(text.trim())?.groupValues?.get(1)

private val separators = Regex("[^\\p{L}\\p{N}]+")
internal fun voiceKey(value: String): String =
    Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(accents, "").replace(separators, " ").trim()

internal data class VoiceSearch(val focus: VoiceFocus, val name: String, val artist: String = "", val album: String = "") {
    val resume get() = focus == VoiceFocus.ANY && name.isBlank()

    companion object {
        fun from(query: String, extras: Bundle?): VoiceSearch {
            fun field(key: String) = extras?.getString(key)?.trim().orEmpty()
            val title = field(MediaStore.EXTRA_MEDIA_TITLE)
            val artist = field(MediaStore.EXTRA_MEDIA_ARTIST)
            val album = field(MediaStore.EXTRA_MEDIA_ALBUM)
            val playlist = field(MediaStore.EXTRA_MEDIA_PLAYLIST)
            val genre = field(MediaStore.EXTRA_MEDIA_GENRE)
            val focus = when (field(MediaStore.EXTRA_MEDIA_FOCUS)) {
                MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> VoiceFocus.ARTIST
                MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> VoiceFocus.ALBUM
                MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE -> VoiceFocus.PLAYLIST
                MediaStore.Audio.Genres.ENTRY_CONTENT_TYPE -> VoiceFocus.GENRE
                MediaStore.Audio.Media.ENTRY_CONTENT_TYPE, "audio/*" -> VoiceFocus.SONG
                else -> when {
                    title.isNotBlank() -> VoiceFocus.SONG
                    playlist.isNotBlank() -> VoiceFocus.PLAYLIST
                    album.isNotBlank() -> VoiceFocus.ALBUM
                    artist.isNotBlank() -> VoiceFocus.ARTIST
                    genre.isNotBlank() -> VoiceFocus.GENRE
                    else -> VoiceFocus.ANY
                }
            }
            val name = when (focus) {
                VoiceFocus.SONG -> title
                VoiceFocus.ARTIST -> artist
                VoiceFocus.ALBUM -> album
                VoiceFocus.PLAYLIST -> playlist
                VoiceFocus.GENRE -> genre
                VoiceFocus.ANY -> ""
            }
            val raw = query.trim()
            val requestName = name.ifBlank { addressedVoiceQuery(raw) ?: raw }
            return VoiceSearch(focus, requestName, artist, album)
        }
    }
}

internal fun <T> Iterable<T>.voiceMatch(name: String, label: (T) -> String): T? {
    val key = voiceKey(name)
    if (key.isEmpty()) return null
    var partial: T? = null
    for (item in this) {
        val candidate = voiceKey(label(item))
        if (candidate == key) return item
        if (partial == null && " $candidate ".contains(" $key ")) partial = item
    }
    return partial
}

/** Match an artist and title in either spoken order, including edition suffixes in the tags. */
internal fun <T> Iterable<T>.voiceTrack(name: String, partialTitle: Boolean,
    title: (T) -> String, artist: (T) -> String): T? {
    val key = voiceKey(name)
    if (key.isEmpty()) return null
    var exactPair: T? = null
    var qualified: T? = null
    var partial: T? = null
    for (item in this) {
        val track = voiceKey(title(item))
        if (track == key) return item
        val performer = voiceKey(artist(item))
        val spokenTitle = when {
            performer.isEmpty() -> ""
            key.startsWith("$performer ") -> key.removePrefix("$performer ")
            key.endsWith(" $performer") -> key.removeSuffix(" $performer")
            else -> ""
        }
        if (spokenTitle.isNotEmpty() && track == spokenTitle && exactPair == null) exactPair = item
        if (spokenTitle.isNotEmpty() && " $track ".contains(" $spokenTitle ") && qualified == null) qualified = item
        if (partialTitle && partial == null && " $track ".contains(" $key ")) partial = item
    }
    return exactPair ?: qualified ?: partial
}

internal suspend fun VoiceSearch.localMatches(
    rows: List<SongEntity>, playlist: suspend (String) -> List<SongEntity>
): List<SongEntity> {
    if (resume) return rows.take(1)
    val artistKey = voiceKey(artist)
    val albumKey = voiceKey(album)
    val candidates = rows.filter {
        (artistKey.isEmpty() || voiceKey(it.artist) == artistKey || voiceKey(it.albumArtist.orEmpty()) == artistKey) &&
            (albumKey.isEmpty() || voiceKey(it.album) == albumKey)
    }
    val order = compareBy<SongEntity>({ it.album }, { it.discNumber }, { it.trackNumber }, { it.title })
    fun tracks(partial: Boolean): List<SongEntity> {
        candidates.voiceTrack(name, partialTitle = false, SongEntity::title, SongEntity::artist)?.let {
            return listOf(it)
        }
        val by = splitVoiceArtist(name)
        if (by != null) {
            val match = candidates.filter { voiceKey(it.artist) == voiceKey(by.second) }
                .voiceMatch(by.first) { it.title }
            if (match != null) return listOf(match)
        }
        return if (partial) listOfNotNull(candidates.voiceMatch(name) { it.title }) else emptyList()
    }
    fun albumTracks(): List<SongEntity> {
        val first = candidates.voiceMatch(name) { it.album } ?: return emptyList()
        return candidates.filter { it.albumId == first.albumId && it.album == first.album }.sortedWith(order)
    }
    fun artistTracks(): List<SongEntity> {
        val performer = candidates.voiceMatch(name) { it.artist }?.artist
            ?: candidates.voiceMatch(name) { it.albumArtist.orEmpty() }?.albumArtist ?: return emptyList()
        val key = voiceKey(performer)
        return candidates.filter { voiceKey(it.artist) == key || voiceKey(it.albumArtist.orEmpty()) == key }.sortedWith(order)
    }
    fun genreTracks(): List<SongEntity> {
        val first = candidates.voiceMatch(name) { it.genre.orEmpty() } ?: return emptyList()
        return candidates.filter { voiceKey(it.genre.orEmpty()) == voiceKey(first.genre.orEmpty()) }.sortedWith(order)
    }
    return when (focus) {
        VoiceFocus.SONG -> tracks(partial = true)
        VoiceFocus.ARTIST -> artistTracks()
        VoiceFocus.ALBUM -> albumTracks()
        VoiceFocus.PLAYLIST -> playlist(name)
        VoiceFocus.GENRE -> genreTracks()
        VoiceFocus.ANY -> tracks(partial = false).ifEmpty { artistTracks() }.ifEmpty { albumTracks() }
            .ifEmpty { playlist(name) }.ifEmpty { genreTracks() }.ifEmpty { tracks(partial = true) }
    }
}

internal fun splitVoiceArtist(text: String): Pair<String, String>? {
    val separator = artistSeparator.findAll(text).lastOrNull() ?: return null
    return text.substring(0, separator.range.first) to text.substring(separator.range.last + 1)
}
