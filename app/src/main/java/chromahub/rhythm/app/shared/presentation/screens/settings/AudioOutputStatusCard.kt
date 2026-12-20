/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.screens.settings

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import chromahub.rhythm.app.infrastructure.audio.evaluateAudioOutputStatus
import chromahub.rhythm.app.infrastructure.audio.formatSampleRate
import chromahub.rhythm.app.infrastructure.audio.formatSignedDb
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AudioOutputStatusCard(
    preferUsbOutput: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val snapshot by AudioOutputStatusHub.snapshot.collectAsState()
    var expanded by remember { mutableStateOf(false) }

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
        AudioOutputStatusHub.requestRefresh()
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
                        text = verdict.offloadTitle,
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
                text = verdict.routeSummary,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )

            verdict.btCodecLine?.let { codecLine ->
                Text(
                    text = codecLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            verdict.btCapabilitiesLine?.let { capsLine ->
                Text(
                    text = capsLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            verdict.clippingLine?.let { clipLine ->
                Text(
                    text = clipLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (verdict.healthLevel == AudioHealthLevel.WARNING) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    fontWeight = if (verdict.healthLevel == AudioHealthLevel.WARNING) {
                        FontWeight.SemiBold
                    } else {
                        FontWeight.Normal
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
                val offload = snapshot.offload
                val dsp = snapshot.dsp
                val sourceLine = buildString {
                    append(stringResource(R.string.audio_status_track_prefix))
                    append(": ")
                    append(track.formatMime?.removePrefix("audio/")?.uppercase() ?: "Idle")
                    if (track.sampleRateHz > 0) {
                        append(" · ")
                        append(formatSampleRate(track.sampleRateHz))
                    }
                    if (track.channelCount > 0) {
                        append(" · ")
                        append(if (track.channelCount == 1) "Mono" else "${track.channelCount} ch")
                    }
                    if (track.bitrateBps > 0) {
                        append(" · ")
                        append("${track.bitrateBps / 1000} kbps")
                    }
                    track.inputPcmLabel?.let { append(" ($it)") }
                }
                Text(
                    text = sourceLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val sinkLine = buildString {
                    append(stringResource(R.string.audio_status_output_prefix))
                    append(": ")
                    append(
                        when {
                            track.isActualOffload -> "Hardware Offload"
                            track.outputEncodingLabel != null -> "${track.outputEncodingLabel} (PCM mixer)"
                            else -> "Waiting for track"
                        }
                    )
                    if (track.audioSessionId > 0) append(" · Session #${track.audioSessionId}")
                }
                Text(
                    text = sinkLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                offload.directPlaybackMode?.let { mode ->
                    Text(
                        text = "${stringResource(R.string.audio_status_probe_prefix)}: ${offload.probedFormatLabel ?: "Audio"} → $mode",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                snapshot.btCodec?.codecSpecific1?.let { spec1 ->
                    Text(
                        text = "BT codecSpecific1: $spec1",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (dsp.jamesInAppPresetName != null) {
                    val gainSuffix = dsp.jamesInAppGainDb?.let { " (${formatSignedDb(it.toFloat())} dB)" }.orEmpty()
                    Text(
                        text = "In-app JamesDSP: ${dsp.jamesInAppScope} · ${dsp.jamesInAppPresetName}$gainSuffix",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (verdict.warnings.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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

                Text(
                    text = verdict.visibilityNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                )

                val launchableApps = dsp.installedDspApps.filter { it.hasLaunchOrPanel }
                if (launchableApps.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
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
            } else {
                Text(
                    text = stringResource(R.string.audio_status_tap_details),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
