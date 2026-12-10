/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.activities

import android.app.Activity
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import chromahub.rhythm.app.infrastructure.service.MediaPlaybackService
import chromahub.rhythm.app.infrastructure.service.addressedVoiceQuery

/** Phone voice actions hand off to the same session that handles car and headset controls. */
class PlayFromSearchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (savedInstanceState == null) {
                when (intent.action) {
                    MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> startVoicePlayback(this, intent)
                    Intent.ACTION_PROCESS_TEXT, Intent.ACTION_SEND -> {
                        val field = if (intent.action == Intent.ACTION_SEND) Intent.EXTRA_TEXT else Intent.EXTRA_PROCESS_TEXT
                        val text = intent.getCharSequenceExtra(field)?.toString()?.trim()
                        if (!text.isNullOrEmpty() && intent.type == "text/plain") {
                            startVoicePlayback(this, Intent().putExtra(SearchManager.QUERY, text))
                        }
                    }
                }
            }
        } finally {
            finish()
        }
    }
}

// Android can replay a launcher intent from Recents. Only fresh launches carrying
// a media request should affect the queue.
internal fun Intent.launcherVoiceRequest(): Intent? {
    if (action != Intent.ACTION_MAIN || !hasCategory(Intent.CATEGORY_LAUNCHER) ||
        flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
    if (mediaSearchFields.any { !getStringExtra(it).isNullOrBlank() }) return this
    val spoken = getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: return null
    return addressedVoiceQuery(spoken)?.let { Intent().putExtra(SearchManager.QUERY, it) }
}

private val mediaSearchFields = listOf(SearchManager.QUERY, MediaStore.EXTRA_MEDIA_TITLE,
    MediaStore.EXTRA_MEDIA_ARTIST, MediaStore.EXTRA_MEDIA_ALBUM, MediaStore.EXTRA_MEDIA_GENRE,
    MediaStore.EXTRA_MEDIA_PLAYLIST)

internal fun startVoicePlayback(context: Context, request: Intent) {
    val command = Intent(context, MediaPlaybackService::class.java)
        .setAction(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
    for (key in mediaSearchFields + MediaStore.EXTRA_MEDIA_FOCUS) {
        request.getStringExtra(key)?.let { command.putExtra(key, it) }
    }
    ContextCompat.startForegroundService(context, command)
}


/** Closing a transient voice/share command task is part of starting playback. */
internal fun Intent?.isVoiceCommandTask(): Boolean = when (this?.component?.className) {
    PlayFromSearchActivity::class.java.name -> action == MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH
    "chromahub.rhythm.app.activities.PlayTextInRhythm" ->
        action == Intent.ACTION_PROCESS_TEXT || action == Intent.ACTION_SEND
    else -> false
}
