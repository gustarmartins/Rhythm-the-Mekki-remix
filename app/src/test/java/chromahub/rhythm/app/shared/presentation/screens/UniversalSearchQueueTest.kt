/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.shared.presentation.screens

import android.app.Application
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import chromahub.rhythm.app.shared.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UniversalSearchQueueTest {
    @get:Rule val compose = createComposeRule()

    @Test fun tappingTheSecondResultSuppliesTheOrderedLocalMatches() {
        val first = Song(id = "first", title = "Test result A", artist = "Fixture", album = "Album",
            duration = 1000, uri = Uri.EMPTY)
        val second = first.copy(id = "second", title = "Test result B")
        val matches = listOf(first, second)
        var selectedId: String? = null
        var queueIds = emptyList<String>()
        compose.setContent {
            MaterialTheme {
                UniversalAllSongsPage(
                    query = "Test", localSongs = matches, streamingSongs = emptyList(),
                    onBack = {}, onOptionsClick = {},
                    onLocalSongClick = { song, results ->
                        selectedId = song.id
                        queueIds = results.map { it.id }
                    },
                    onStreamingSongClick = {}, haptics = LocalHapticFeedback.current
                )
            }
        }
        compose.onNodeWithText(second.title).performClick()
        compose.runOnIdle {
            assertEquals(second.id, selectedId)
            assertEquals(listOf(first.id, second.id), queueIds)
        }
    }
}
