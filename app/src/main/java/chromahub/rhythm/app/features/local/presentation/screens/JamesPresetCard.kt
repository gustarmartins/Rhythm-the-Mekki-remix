// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.features.local.presentation.screens

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.delay
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.infrastructure.audio.james.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class Preview(val name: String, val xml: String, val profile: JamesProfile)

@Composable
internal fun JamesPresetCard() {
    val context = LocalContext.current
    val library = remember(context) { JamesLibrary.get(context) }
    val state by library.selection.collectAsState()
    var browsing by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var tree by remember { mutableStateOf(library.tree) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            library.tree = uri
            tree = uri
            error = null
            browsing = true
        }.onFailure { error = it.localizedMessage }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.james_library), style = MaterialTheme.typography.titleMedium)
            Text(state.preset?.name ?: stringResource(R.string.james_choose_hint))
            if (state.preset != null) {
                val active = state.active
                var meter by remember(active, state.songMatching) { mutableStateOf<JamesMeter?>(null) }
                LaunchedEffect(active, state.songMatching) {
                    if (active != null) while (true) {
                        meter = library.meter?.takeIf { (it.profile === active || state.songMatching) && SystemClock.elapsedRealtime() - it.at < 2500 }
                        delay(1000)
                    }
                }
                val status = when {
                    !state.preset!!.profile.enabled -> R.string.james_master_off
                    state.active != null -> R.string.james_applied_scope
                    state.scope == JamesScope.PROJECTION -> R.string.james_waiting_projection
                    else -> R.string.james_off
                }
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(stringResource(R.string.james_song_matching), Modifier.weight(1f))
                    Switch(checked = state.songMatching, onCheckedChange = library::setSongMatching)
                }
                val recent = meter
                if (state.songMatching && recent != null && recent.name.isNotBlank())
                    Text(recent.name, style = MaterialTheme.typography.bodySmall)
                Text(if (recent == null) stringResource(status) else stringResource(R.string.james_rendered,
                    recent.rate, recent.channels, recent.frames), style = MaterialTheme.typography.bodySmall)
                var modes by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { modes = true }) { Text(stringResource(modeText(state.scope))) }
                    DropdownMenu(expanded = modes, onDismissRequest = { modes = false }) {
                        JamesScope.entries.forEach { mode ->
                            DropdownMenuItem(text = { Text(stringResource(modeText(mode))) }, onClick = {
                                library.setScope(mode)
                                modes = false
                            })
                        }
                    }
                }
            }
            TextButton(onClick = {
                if (tree == null) folderPicker.launch(null) else browsing = true
            }) { Text(stringResource(R.string.james_browse)) }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    if (browsing) tree?.let { root ->
        PresetBrowser(root, changeFolder = { folderPicker.launch(root) }, close = { browsing = false }) { p ->
            library.select(p.name, p.xml, p.profile)
            browsing = false
        }
    }
}

private fun modeText(mode: JamesScope) = when (mode) {
    JamesScope.OFF -> R.string.james_off
    JamesScope.PROJECTION -> R.string.james_projection
    JamesScope.ALL -> R.string.james_all
}

@Composable
private fun PresetBrowser(tree: Uri, changeFolder: () -> Unit, close: () -> Unit, select: (Preview) -> Unit) {
    val context = LocalContext.current
    val root = remember(tree) { DocumentsContract.getTreeDocumentId(tree) }
    var stack by remember(tree) { mutableStateOf(listOf(PresetDocument(root, "", true))) }
    var query by rememberSaveable(tree.toString()) { mutableStateOf("") }
    var entries by remember(tree) { mutableStateOf<List<PresetDocument>?>(null) }
    var file by remember(tree) { mutableStateOf<PresetDocument?>(null) }
    var preview by remember(tree) { mutableStateOf<Preview?>(null) }
    var error by remember(tree) { mutableStateOf<String?>(null) }
    LaunchedEffect(tree, stack, file) {
        error = null
        preview = null
        try {
            val item = file
            if (item == null) {
                entries = null
                entries = withContext(Dispatchers.IO) { listPresetDocuments(context, tree, stack.last().id) }
            } else {
                preview = withContext(Dispatchers.IO) {
                    val xml = readPreset(context, tree, item)
                    val name = listOf(stack.last().name, item.name.removeSuffix(".xml")).filter { it.isNotEmpty() }.joinToString(" / ")
                    Preview(name, xml, JamesProfile.parse(xml))
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.localizedMessage ?: e.javaClass.simpleName }
    }
    val filtered = remember(entries, query) { entries.orEmpty().filter { it.name.contains(query, true) } }
    val p = preview
    AlertDialog(onDismissRequest = close, title = { Text(stack.last().name.ifBlank { stringResource(R.string.james_library) }) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (p != null) {
                    Text(p.name)
                    Text(stringResource(R.string.james_curve_summary, p.profile.tone.size, p.profile.graphic.size,
                        p.profile.gainDb.toString(), p.profile.ceilingDb.toString(), p.profile.releaseMs.toString()))
                    if (!p.profile.enabled) Text(stringResource(R.string.james_master_off))
                    if (p.profile.omitted.isNotEmpty())
                        Text(stringResource(R.string.james_omitted, p.profile.omitted.joinToString(", ")))
                } else if (file == null) {
                    OutlinedTextField(query, { query = it }, singleLine = true, label = { Text(stringResource(R.string.james_search)) })
                    if (entries == null && error == null) LinearProgressIndicator()
                    if (entries != null && filtered.isEmpty()) Text(stringResource(R.string.james_empty))
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                        items(filtered, key = { it.id }) { item ->
                            Text(item.name, Modifier.fillMaxWidth().clickable {
                                if (item.folder) { stack = stack + item; entries = null; query = "" } else file = item
                            }.padding(vertical = 12.dp))
                        }
                    }
                } else if (error == null) LinearProgressIndicator()
                if (file != null || stack.size > 1) {
                    TextButton(onClick = {
                        if (file != null) { file = null; preview = null } else { stack = stack.dropLast(1); entries = null }
                        query = ""
                    }) { Text(stringResource(R.string.james_back)) }
                }
            }
        }, dismissButton = { TextButton(onClick = close) { Text(stringResource(android.R.string.cancel)) } },
        confirmButton = {
            if (p != null) TextButton(onClick = { select(p) }) { Text(stringResource(R.string.james_use)) }
            else TextButton(onClick = changeFolder) { Text(stringResource(R.string.james_change_folder)) }
        })
}
