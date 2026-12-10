/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.activities

import android.app.SearchManager
import android.content.Intent
import android.provider.MediaStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LauncherVoiceRequestTest {
    private fun launch() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    @Test fun emptyUnrelatedAndHistoryLaunchesLeavePlaybackAlone() {
        assertNull(launch().launcherVoiceRequest())
        assertNull(launch().putExtra(Intent.EXTRA_TEXT, "an ordinary launch").launcherVoiceRequest())
        assertNull(launch().putExtra(SearchManager.QUERY, "a song")
            .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY).launcherVoiceRequest())
    }

    @Test fun aLauncherCanCarryStructuredMediaFieldsOrAnAddressedUtterance() {
        val query = launch().putExtra(SearchManager.QUERY, "Santana The Game of Love")
        assertSame(query, query.launcherVoiceRequest())
        val artist = launch().putExtra(MediaStore.EXTRA_MEDIA_ARTIST, "Santana")
        assertSame(artist, artist.launcherVoiceRequest())
        val text = launch().putExtra(Intent.EXTRA_TEXT, "Play Santana The Game of Love on Rhythm.")
        assertEquals("Santana The Game of Love", text.launcherVoiceRequest()?.getStringExtra(SearchManager.QUERY))
    }
}
