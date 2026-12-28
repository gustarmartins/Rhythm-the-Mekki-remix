/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.infrastructure.service

import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.util.LrcUtils
import chromahub.rhythm.app.util.RhythmLyricsParser
import chromahub.rhythm.app.util.SemanticLyrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class QueueAndLyricsAuditRegressionTest {

    @Test
    fun autoWordSyncAttachesSameTimestampTranslationAndRomanizationInsteadOfDuplicatingLines() {
        val lrc = """
            [00:10.00]光が差す朝に
            [00:10.00]Hikari ga sasu asa ni
            [00:10.00]In the morning light
            [00:14.00]君を待っているよ
            [00:14.00]Kimi wo matte iru yo
            [00:14.00]Waiting for you here
        """.trimIndent()

        val parsed = LrcUtils.parseLyrics(
            lyrics = lrc,
            audioMimeType = null,
            parserOptions = LrcUtils.LrcParserOptions(
                trim = true,
                multiLine = true,
                errorText = null,
                autoWordSync = true
            ),
            format = LrcUtils.LyricFormat.LRC
        ) as? SemanticLyrics.SyncedLyrics
        assertNotNull(parsed)

        // Because the main lines have no spaces, autoWordSync must not synthesize word timing
        // solely from translated/romanized lines.
        val convertedCjkOnly = LrcUtils.convertSemanticLyricsToWordByWord(parsed!!)
        assertNull(convertedCjkOnly)

        // When main lines DO have multiple words, same-timestamp translations must attach
        // to the main line rather than emitting standalone karaoke lines with "(...)" self-subtitles.
        val multiWordLrc = """
            [00:10.00]光 が 差す 朝に
            [00:10.00]Hikari ga sasu asa ni
            [00:10.00]In the morning light
            [00:14.00]君 を 待って いる
            [00:14.00]Kimi wo matte iru
            [00:14.00]Waiting for you here
        """.trimIndent()
        val parsedMulti = LrcUtils.parseLyrics(
            lyrics = multiWordLrc,
            audioMimeType = null,
            parserOptions = LrcUtils.LrcParserOptions(
                trim = true,
                multiLine = true,
                errorText = null,
                autoWordSync = true
            ),
            format = LrcUtils.LyricFormat.LRC
        ) as SemanticLyrics.SyncedLyrics
        val json = LrcUtils.convertSemanticLyricsToWordByWord(parsedMulti)
        assertNotNull(json)
        val wordLines = RhythmLyricsParser.parseWordByWordLyrics(json!!)
        assertEquals(2, wordLines.size)
        assertTrue(wordLines[0].words.joinToString(" ") { it.text }.contains("光"))
        assertFalse(wordLines.any { line -> line.translation?.startsWith("(") == true })
        assertTrue(!wordLines[0].romanization.isNullOrBlank() || !wordLines[0].translation.isNullOrBlank())
    }

    @Test
    fun trimFalsePreservesLeadingWhitespaceInLrcParser() {
        val lrc = "[00:05.00]   indented line  \n[00:08.00]next line"
        val untrimmed = LrcUtils.parseLyrics(
            lyrics = lrc,
            audioMimeType = null,
            parserOptions = LrcUtils.LrcParserOptions(trim = false, multiLine = true, errorText = null),
            format = LrcUtils.LyricFormat.LRC
        ) as SemanticLyrics.SyncedLyrics
        assertEquals("   indented line  ", untrimmed.text.first().text)

        val trimmed = LrcUtils.parseLyrics(
            lyrics = lrc,
            audioMimeType = null,
            parserOptions = LrcUtils.LrcParserOptions(trim = true, multiLine = true, errorText = null),
            format = LrcUtils.LyricFormat.LRC
        ) as SemanticLyrics.SyncedLyrics
        assertEquals("indented line", trimmed.text.first().text)
    }

    @Test
    fun screenOffLyricsChoiceIsOptInAndIndependentOfMasterAndStatus() {
        val settings = AppSettings.getInstance(RuntimeEnvironment.getApplication())
        assertFalse(settings.pauseMediaLyricsScreenOff.value)
        val master = settings.bluetoothLyricsEnabled.value
        val broadcast = settings.broadcastStatusEnabled.value
        settings.setPauseMediaLyricsScreenOff(true)
        assertTrue(settings.pauseMediaLyricsScreenOff.value)
        assertTrue(settings.prefs.getBoolean("pause_media_lyrics_screen_off", false))
        assertEquals(master, settings.bluetoothLyricsEnabled.value)
        assertEquals(broadcast, settings.broadcastStatusEnabled.value)
        settings.setPauseMediaLyricsScreenOff(false)
        assertFalse(settings.prefs.getBoolean("pause_media_lyrics_screen_off", true))
    }

    @Test
    fun mixChosenBeforeLastFmRadioExistedIsNotReplaced() {
        val context = RuntimeEnvironment.getApplication()
        // A fresh instance reads saved values the way the app does after an update.
        fun reload() = AppSettings::class.java.getDeclaredConstructor(android.content.Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
        val prefs = reload().prefs
        prefs.edit().putString("lastfm_api_key", "key").putBoolean("lastfm_recommendations_enabled", true)
            .remove("context_queue_pref_explicit").remove("context_queue_preference").commit()
        assertEquals("SMART", reload().effectiveContextQueuePreference)
        for (choice in listOf("RANDOM", "GENRE_FIRST")) {
            prefs.edit().putString("context_queue_preference", choice).commit()
            assertEquals(choice, reload().effectiveContextQueuePreference)
        }
        prefs.edit().remove("lastfm_api_key").remove("lastfm_recommendations_enabled")
            .remove("context_queue_preference").commit()
    }

    @Test
    fun defaultBluetoothLyricsProfileRetainsGlobalOffsetWhenNoDeviceIsConnected() {
        val context = RuntimeEnvironment.getApplication()
        val settings = AppSettings.getInstance(context)
        settings.setBluetoothLyricsOffsetMs(-500)

        // Effective profile with null device zeroes offset for non-BT playback,
        // while defaultBluetoothLyricsProfile() preserves the saved global offset for editing.
        assertEquals(0, settings.effectiveBluetoothLyricsProfile(null).offsetMs)
        assertEquals(-500, settings.defaultBluetoothLyricsProfile().offsetMs)
    }
}
