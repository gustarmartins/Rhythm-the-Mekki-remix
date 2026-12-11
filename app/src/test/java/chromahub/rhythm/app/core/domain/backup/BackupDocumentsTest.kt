/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.core.domain.backup

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class BackupDocumentsTest {
    @Test
    fun aSavedSettingsDocumentSurvivesClipboardFailureAndHonorsSectionChoices() {
        val context = RuntimeEnvironment.getApplication()
        val settings = AppSettings.getInstance(context)
        val file = File.createTempFile("settings", ".json", context.cacheDir)
        val target = Uri.fromFile(file)
        val noClipboard = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.CLIPBOARD_SERVICE) throw IllegalStateException("Unavailable")
                return super.getSystemService(name)
            }
        }
        val before = settings.pauseMediaLyricsScreenOff.value
        try {
            settings.setPauseMediaLyricsScreenOff(true)
            val sections = AppSettings.BackupRestoreSections(
                includeLibraryData = false,
                includeStatsAndRhythmGuard = false
            )
            val saved = runBlocking { BackupDocuments.write(context, target, settings, sections) }
            assertFalse(BackupDocuments.copy(noClipboard, saved))
            assertEquals(saved, runBlocking { BackupDocuments.read(context, target) })
            val json = JSONObject(saved)
            assertTrue(json.getJSONObject("preferences").getBoolean("pause_media_lyrics_screen_off"))
            assertFalse(json.has("playlists_data"))
            assertFalse(json.has("playback_history"))
        } finally {
            settings.setPauseMediaLyricsScreenOff(before)
            file.delete()
        }
    }
}
