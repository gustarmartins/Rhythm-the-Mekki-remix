// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.infrastructure.audio.james

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import androidx.car.app.connection.CarConnection
import androidx.lifecycle.Observer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Coefficients are prepared once per stream rate, outside Media3's render threads. */
internal class JamesDesignCache(val profile: JamesProfile, private val worker: Executor) {
    private val results = ConcurrentHashMap<Int, JamesDesign>()
    private val pending = ConcurrentHashMap.newKeySet<Int>()
    fun forRate(rate: Int): JamesDesign? {
        results[rate]?.let { return it }
        if (pending.add(rate)) worker.execute { results[rate] = JamesDesign(profile, rate) }
        return null
    }
}

internal enum class JamesScope { OFF, PROJECTION, ALL }
internal data class JamesMeter(val profile: JamesProfile, val at: Long, val rate: Int, val channels: Int, val frames: Int)
internal data class SavedJamesPreset(val name: String, val profile: JamesProfile)
internal data class JamesSelection(
    val scope: JamesScope, val preset: SavedJamesPreset?, val projected: Boolean = false
) {
    val active: JamesProfile? get() = preset?.profile?.takeIf { it.enabled &&
        (scope == JamesScope.ALL || scope == JamesScope.PROJECTION && projected) }
}

/** Only the user-picked public preset is cached. Never opens another app's private preferences. */
internal class JamesLibrary private constructor(context: Context) : JamesPlaybackSource {
    private val prefs = context.getSharedPreferences("rhythm_james_presets", Context.MODE_PRIVATE)
    private val car by lazy { CarConnection(context).type }
    private val main = Handler(Looper.getMainLooper())
    private val selected = MutableStateFlow(JamesSelection(
        JamesScope.entries.find { it.name == prefs.getString("mode", null) } ?: JamesScope.OFF,
        prefs.getString("xml", null)?.let { xml -> runCatching {
            SavedJamesPreset(prefs.getString("name", "").orEmpty(), JamesProfile.parse(xml))
        }.getOrNull() }
    ))
    val selection = selected.asStateFlow()
    override val activeProfile: JamesProfile? get() = selection.value.active
    private val designWorker = Executors.newSingleThreadExecutor()
    private var cache: JamesDesignCache? = null
    @Synchronized override fun designs(profile: JamesProfile): JamesDesignCache {
        return cache?.takeIf { it.profile === profile }
            ?: JamesDesignCache(profile, designWorker).also { cache = it }
    }
    @Volatile var meter: JamesMeter? = null
        private set
    override fun rendered(profile: JamesProfile, rate: Int, channels: Int, frames: Int) {
        meter = JamesMeter(profile, SystemClock.elapsedRealtime(), rate, channels, frames)
    }
    private val carObserver = Observer<Int> { value ->
        selected.value = selected.value.copy(projected = value == CarConnection.CONNECTION_TYPE_PROJECTION)
    }
    private var watching = false
    init { main.post { watchCar() } }
    private fun watchCar() {
        val needed = selected.value.scope == JamesScope.PROJECTION && selected.value.preset != null
        if (needed == watching) return
        watching = needed
        if (needed) car.observeForever(carObserver) else {
            car.removeObserver(carObserver)
            selected.value = selected.value.copy(projected = false)
        }
    }
    fun setScope(mode: JamesScope) {
        prefs.edit().putString("mode", mode.name).apply()
        selected.value = selected.value.copy(scope = mode)
        watchCar()
    }
    fun select(name: String, xml: String, profile: JamesProfile) {
        prefs.edit().putString("name", name).putString("xml", xml).apply()
        selected.value = selected.value.copy(preset = SavedJamesPreset(name, profile))
        watchCar()
    }
    var tree: Uri?
        get() = prefs.getString("tree", null)?.let(Uri::parse)
        set(uri) { prefs.edit().putString("tree", uri?.toString()).apply() }

    companion object {
        @Volatile private var instance: JamesLibrary? = null
        fun get(context: Context): JamesLibrary = instance ?: synchronized(this) {
            instance ?: JamesLibrary(context.applicationContext).also { instance = it }
        }
    }
}

internal data class PresetDocument(val id: String, val name: String, val folder: Boolean)
internal fun listPresetDocuments(context: Context, tree: Uri, parent: String): List<PresetDocument> {
    val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
    val items = mutableListOf<PresetDocument>()
    val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE)
    requireNotNull(context.contentResolver.query(uri, columns, null, null, null)).use { cursor ->
        while (cursor.moveToNext()) {
            val isDir = cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
            val name = cursor.getString(1) ?: continue
            if (isDir || name.endsWith(".xml", true)) items += PresetDocument(cursor.getString(0), name, isDir)
        }
    }
    return items.sortedWith(compareBy<PresetDocument> { !it.folder }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}

internal fun readPreset(context: Context, tree: Uri, entry: PresetDocument): String {
    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, entry.id)
    return requireNotNull(context.contentResolver.openInputStream(uri)).bufferedReader(Charsets.UTF_8).use { r ->
        val xml = StringBuilder()
        val buffer = CharArray(8192)
        while (true) {
            val count = r.read(buffer)
            if (count == -1) break
            require(xml.length + count <= 524288) { "Preset XML exceeds 512 KiB" }
            xml.append(buffer, 0, count)
        }
        xml.toString()
    }
}
