/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

import android.app.Application
import android.net.Uri
import chromahub.rhythm.app.core.domain.model.SourceType
import chromahub.rhythm.app.features.streaming.data.repository.StreamingMusicRepositoryImpl
import chromahub.rhythm.app.features.streaming.domain.model.StreamingSong
import chromahub.rhythm.app.shared.data.model.AppSettings
import com.google.gson.Gson
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VoiceStreamingSearchTest {
    @Test fun offlineVoiceSearchResolvesTheRequestedProvidersDownloadedTrack() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        AppSettings.getInstance(context).apply {
            setStreamingService("SUBSONIC")
            setOfflineMode(true)
        }
        val folder = File(context.filesDir, "streaming_downloads").apply { mkdirs() }
        val file = File(folder, "SUBSONIC__voice.wav").apply { writeBytes(byteArrayOf(1)) }
        val track = StreamingSong("SUBSONIC::voice", "Brave (Radio Edit)", "Fixture", "Voice album",
            60000, null, SourceType.SUBSONIC, null, null)
        File(folder, "downloaded_songs.json").writeText(Gson().toJson(listOf(track)))
        val repo = StreamingMusicRepositoryImpl(context)
        val selected = VoiceSearch(VoiceFocus.SONG, "Brave", artist = "Fixture").streamingMatches(repo, offline = true)
        assertEquals(track.id, selected.single().id)
        assertEquals(Uri.fromFile(file), selected.single().uri)
        val artistFirst = VoiceSearch.from("Play Fixture Brave on Rhythm", null).streamingMatches(repo, offline = true)
        assertEquals(track.id, artistFirst.single().id)
        assertEquals(emptyList<Any>(), VoiceSearch(VoiceFocus.SONG, "Missing").streamingMatches(repo, offline = true))
    }
}
