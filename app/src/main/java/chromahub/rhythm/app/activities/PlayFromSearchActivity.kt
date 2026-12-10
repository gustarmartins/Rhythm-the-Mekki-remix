/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.activities

import android.app.Activity
import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import chromahub.rhythm.app.infrastructure.service.MediaPlaybackService

/** Phone voice actions hand off to the same session that handles car and headset controls. */
class PlayFromSearchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (savedInstanceState == null && intent.action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
                val command = Intent(this, MediaPlaybackService::class.java)
                    .setAction(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                for (key in listOf(SearchManager.QUERY, MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.EXTRA_MEDIA_TITLE,
                    MediaStore.EXTRA_MEDIA_ARTIST, MediaStore.EXTRA_MEDIA_ALBUM, MediaStore.EXTRA_MEDIA_GENRE,
                    MediaStore.EXTRA_MEDIA_PLAYLIST)) {
                    intent.getStringExtra(key)?.let { command.putExtra(key, it) }
                }
                ContextCompat.startForegroundService(this, command)
            }
        } finally {
            finish()
        }
    }
}
