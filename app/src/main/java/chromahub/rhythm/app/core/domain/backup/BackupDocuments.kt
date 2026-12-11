/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.core.domain.backup

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object BackupDocuments {
    suspend fun write(
        context: Context,
        uri: Uri,
        settings: AppSettings,
        sections: AppSettings.BackupRestoreSections = AppSettings.BackupRestoreSections()
    ): String = withContext(Dispatchers.IO) {
        // Complete and validate the Room snapshot before opening the destination.
        val json = settings.createBackup(sections)
        val out = checkNotNull(context.contentResolver.openOutputStream(uri)) {
            "Unable to open backup destination"
        }
        out.bufferedWriter(Charsets.UTF_8).use { it.write(json) }
        json
    }

    suspend fun read(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
    }

    /** A clipboard service failure cannot undo a successful document write. */
    fun copy(context: Context, json: String): Boolean = try {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.backup_clip_label), json))
        true
    } catch (_: RuntimeException) {
        false
    }
}
