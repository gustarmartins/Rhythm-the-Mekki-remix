// SPDX-License-Identifier: GPL-3.0-or-later
package chromahub.rhythm.app.shared.presentation.screens.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Curve

@Composable
internal fun CrossfadeMixControls(settings: AppSettings) {
    val crossfade by settings.crossfade.collectAsState()
    val saver by settings.batterySaverActive.collectAsState()
    val offload by settings.batterySaverEnableOffload.collectAsState()
    val route by settings.audioRoutingMode.collectAsState()
    val usbConnected by settings.connectedUsbAudioOutput.collectAsState()
    val enabled = crossfade && !(saver && offload) && !(route == "app" && usbConnected)
    val smart by settings.smartCrossfade.collectAsState()
    val curve by settings.fadeCurve.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mix_transitions), style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.mix_analyze))
                    Text(stringResource(if (enabled) R.string.mix_explanation else R.string.mix_disabled),
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = smart, onCheckedChange = settings::setSmartCrossfade, enabled = enabled)
            }
            Box {
                OutlinedButton(onClick = { expanded = true }, enabled = enabled) {
                    Text(stringResource(R.string.mix_shape, stringResource(label(curve))))
                }
                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    Curve.entries.forEach { shape ->
                        DropdownMenuItem(text = { Text(stringResource(label(shape))) }, onClick = {
                            settings.setFadeCurve(shape)
                            expanded = false
                        })
                    }
                }
            }
        }
    }
}
private fun label(curve: Curve) = when (curve) {
    Curve.LINEAR -> R.string.mix_linear
    Curve.EQUAL_POWER -> R.string.mix_power
    Curve.EXP -> R.string.mix_slow
    Curve.LOG -> R.string.mix_fast
    Curve.S_CURVE -> R.string.mix_smooth
}
