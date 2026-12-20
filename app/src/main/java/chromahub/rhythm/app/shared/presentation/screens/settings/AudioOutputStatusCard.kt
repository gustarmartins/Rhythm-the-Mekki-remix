/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.screens.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.infrastructure.audio.AudioHealthLevel
import chromahub.rhythm.app.infrastructure.audio.AudioOutputDiagnosticsCollector
import chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub
import chromahub.rhythm.app.infrastructure.audio.RootAudioDiagnostics
import chromahub.rhythm.app.infrastructure.audio.RootAudioSnapshot
import chromahub.rhythm.app.infrastructure.audio.evaluateAudioOutputStatus
import chromahub.rhythm.app.infrastructure.audio.formatSampleRate
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AudioOutputStatusCard(
    preferUsbOutput: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appSettings = remember(context) { AppSettings.getInstance(context) }
    val rootEnabled by appSettings.rootAudioEcosystemEnabled.collectAsState()
    val snapshot by AudioOutputStatusHub.snapshot.collectAsState()
    val coroutineScope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }

    fun collectRootFallbackIfUnbound(route: chromahub.rhythm.app.infrastructure.audio.AudioOutputRouteSnapshot) {
        if (!rootEnabled || AudioOutputStatusHub.hasRefreshHandler()) return
        coroutineScope.launch {
            val result = withContext(Dispatchers.IO) {
                RootAudioDiagnostics.collect(route, route.deviceName)
            }
            if (appSettings.rootAudioEcosystemEnabled.value) {
                AudioOutputStatusHub.updateRootStatus(result)
            }
        }
    }

    fun refreshNow() {
        val route = AudioOutputDiagnosticsCollector.readRouteSnapshot(context, preferUsbOutput)
        val systemEffects = AudioOutputDiagnosticsCollector.querySystemEffectLabels()
        val installedApps = AudioOutputDiagnosticsCollector.findInstalledDspApps(context)
        val currentTrack = AudioOutputStatusHub.snapshot.value.track
        val (supported, directMode, probedFormat) = AudioOutputDiagnosticsCollector.probeOffloadSupport(
            context = context,
            formatMime = currentTrack.formatMime,
            sampleRateHz = currentTrack.sampleRateHz,
            channelCount = currentTrack.channelCount
        )
        AudioOutputStatusHub.update { current ->
            current.copy(
                route = route,
                offload = current.offload.copy(
                    routeSupportsOffload = supported,
                    directPlaybackMode = directMode,
                    probedFormatLabel = probedFormat
                ),
                dsp = current.dsp.copy(
                    systemEffectDescriptors = systemEffects,
                    installedDspApps = installedApps,
                    lastUpdatedMs = System.currentTimeMillis()
                )
            )
        }
        if (AudioOutputStatusHub.hasRefreshHandler()) {
            AudioOutputStatusHub.requestRefresh()
        } else {
            collectRootFallbackIfUnbound(route)
        }
    }

    LaunchedEffect(preferUsbOutput) {
        refreshNow()
    }

    val verdict = remember(snapshot) { evaluateAudioOutputStatus(snapshot) }
    val statusContainerColor = when (verdict.healthLevel) {
        AudioHealthLevel.GOOD -> MaterialTheme.colorScheme.secondaryContainer
        AudioHealthLevel.CAUTION -> MaterialTheme.colorScheme.tertiaryContainer
        AudioHealthLevel.WARNING -> MaterialTheme.colorScheme.errorContainer
    }
    val statusContentColor = when (verdict.healthLevel) {
        AudioHealthLevel.GOOD -> MaterialTheme.colorScheme.onSecondaryContainer
        AudioHealthLevel.CAUTION -> MaterialTheme.colorScheme.onTertiaryContainer
        AudioHealthLevel.WARNING -> MaterialTheme.colorScheme.onErrorContainer
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(),
        shape = RoundedCornerShape(
            topStart = 6.dp,
            topEnd = 6.dp,
            bottomStart = 24.dp,
            bottomEnd = 24.dp
        ),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        color = statusContainerColor,
                        contentColor = statusContentColor,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(statusContentColor)
                            )
                            Text(
                                text = verdict.healthLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    Text(
                        text = verdict.summaryHeader,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { refreshNow() },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = MaterialSymbolIcon("refresh", filled = false),
                            contentDescription = stringResource(R.string.audio_status_refresh),
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        imageVector = MaterialSymbolIcon(
                            if (expanded) "expand_less" else "expand_more",
                            filled = false
                        ),
                        contentDescription = stringResource(
                            if (expanded) R.string.audio_status_collapse else R.string.audio_status_expand
                        ),
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = verdict.summaryDetail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            verdict.actionHint?.let { hint ->
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = if (verdict.healthLevel == AudioHealthLevel.WARNING) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
            }

            if (expanded) {
                Spacer(modifier = Modifier.height(2.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Spacer(modifier = Modifier.height(2.dp))

                Text(
                    text = verdict.offloadDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val track = snapshot.track
                val dsp = snapshot.dsp
                val pathLine = buildString {
                    append(track.formatMime?.removePrefix("audio/")?.uppercase() ?: "Idle")
                    if (track.sampleRateHz > 0) {
                        append(" ")
                        append(formatSampleRate(track.sampleRateHz))
                    }
                    append(" → ")
                    append(
                        when {
                            track.isActualOffload -> "Hardware Offload"
                            track.outputEncodingLabel != null -> "${track.outputEncodingLabel} PCM"
                            else -> "PCM"
                        }
                    )
                }
                Text(
                    text = pathLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                verdict.clippingLine?.let { clipLine ->
                    Text(
                        text = clipLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (verdict.healthLevel == AudioHealthLevel.WARNING) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }

                Text(
                    text = verdict.rhythmDspSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = verdict.externalDspSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val rootPolicy = snapshot.rootStatus.policy
                if (snapshot.rootStatus.available && rootPolicy.mixerFormat != null) {
                    val mixerLine = buildString {
                        append(stringResource(R.string.audio_status_mixer_prefix))
                        append(": ")
                        if (rootPolicy.mixerSampleRateHz > 0) {
                            append(formatSampleRate(rootPolicy.mixerSampleRateHz))
                            append(" · ")
                        }
                        append(rootPolicy.mixerFormat)
                    }
                    Text(
                        text = mixerLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (verdict.warnings.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        verdict.warnings.forEach { warning ->
                            Text(
                                text = "• $warning",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (verdict.healthLevel == AudioHealthLevel.WARNING) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                }
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = stringResource(R.string.audio_status_root_reads),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.audio_status_root_reads_desc),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = rootEnabled,
                        onCheckedChange = { enabled ->
                            appSettings.setRootAudioEcosystemEnabled(enabled)
                            if (enabled) {
                                if (AudioOutputStatusHub.hasRefreshHandler()) {
                                    AudioOutputStatusHub.requestRefresh()
                                } else {
                                    val route = snapshot.route
                                    coroutineScope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            RootAudioDiagnostics.collect(route, route.deviceName)
                                        }
                                        if (appSettings.rootAudioEcosystemEnabled.value) {
                                            AudioOutputStatusHub.updateRootStatus(result)
                                        }
                                    }
                                }
                            } else {
                                AudioOutputStatusHub.updateRootStatus(RootAudioSnapshot())
                            }
                        }
                    )
                }

                Text(
                    text = verdict.visibilityNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                )

                val launchableApps = dsp.installedDspApps.filter { it.hasLaunchOrPanel }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AssistChip(
                        onClick = {
                            val report = RootAudioDiagnostics.formatDiagnosticReport(snapshot, verdict)
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(ClipData.newPlainText("Rhythm audio status", report))
                            Toast.makeText(context, R.string.audio_status_report_copied, Toast.LENGTH_SHORT).show()
                        },
                        label = { Text(stringResource(R.string.audio_status_copy_report)) }
                    )
                    launchableApps.forEach { app ->
                        AssistChip(
                            onClick = {
                                val intent = AudioOutputDiagnosticsCollector.buildOpenDspIntent(context, app.packageName)
                                if (intent != null) {
                                    runCatching { context.startActivity(intent) }
                                        .onFailure {
                                            Toast.makeText(context, R.string.audio_status_open_failed, Toast.LENGTH_SHORT).show()
                                        }
                                }
                            },
                            label = { Text(stringResource(R.string.audio_status_open_app, app.label)) }
                        )
                    }
                }
            }
        }
    }
}
