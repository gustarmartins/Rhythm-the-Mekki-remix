/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package chromahub.rhythm.app.shared.presentation.screens.settings



import chromahub.rhythm.app.ui.LocalMiniPlayerPadding
import androidx.compose.foundation.layout.PaddingValues
import chromahub.rhythm.app.shared.presentation.components.icons.RhythmIcons
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import chromahub.rhythm.app.shared.presentation.components.icons.Icon

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import chromahub.rhythm.app.R
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.*
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Slider
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import chromahub.rhythm.app.BuildConfig
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.BluetoothLyricsTextMode
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.shared.data.repository.StatsTimeRange
import chromahub.rhythm.app.util.BluetoothLyricsAutoPlan
import chromahub.rhythm.app.util.BluetoothLyricsFormatter
import chromahub.rhythm.app.util.BluetoothLyricsProfile
import chromahub.rhythm.app.util.GsonUtils
import chromahub.rhythm.app.util.HapticUtils
import chromahub.rhythm.app.util.HapticType
import coil.compose.AsyncImage
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import kotlin.system.exitProcess
import chromahub.rhythm.app.shared.presentation.components.common.CollapsibleHeaderScreen
import chromahub.rhythm.app.shared.presentation.components.common.ButtonGroupStyle
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveScrollBar
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveButtonGroup
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveGroupButton
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.StandardBottomSheetHeader
import chromahub.rhythm.app.shared.presentation.components.common.StyledProgressBar
import chromahub.rhythm.app.shared.presentation.components.common.ProgressStyle
import chromahub.rhythm.app.shared.presentation.components.common.ThumbStyle
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.LicensesBottomSheet
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.UpdateBottomSheet
import chromahub.rhythm.app.ui.utils.LazyListStateSaver
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveShapeProvider
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveShapes
import chromahub.rhythm.app.shared.presentation.components.common.buildSplashBackdropShapes
import chromahub.rhythm.app.shared.presentation.components.common.SplashBackgroundOrbs
import chromahub.rhythm.app.shared.presentation.viewmodel.AppUpdaterViewModel
import chromahub.rhythm.app.shared.presentation.viewmodel.AppVersion
import chromahub.rhythm.app.ui.theme.getFontPreviewStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.File
import chromahub.rhythm.app.utils.FontLoader
import chromahub.rhythm.app.ui.theme.parseCustomColorScheme
import androidx.compose.ui.viewinterop.AndroidView
import android.widget.TextView
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.core.text.HtmlCompat
import chromahub.rhythm.app.shared.presentation.components.common.M3FourColorCircularLoader
import chromahub.rhythm.app.shared.presentation.components.player.PlayingEqIcon
import chromahub.rhythm.app.shared.presentation.components.dialogs.CreatePlaylistDialog
import chromahub.rhythm.app.shared.presentation.components.dialogs.BulkPlaylistExportDialog
import chromahub.rhythm.app.shared.presentation.components.dialogs.PlaylistImportDialog
import chromahub.rhythm.app.shared.presentation.components.common.rememberExpressiveShape
import chromahub.rhythm.app.shared.presentation.components.dialogs.PlaylistOperationProgressDialog
import chromahub.rhythm.app.shared.presentation.components.dialogs.PlaylistOperationResultDialog
import chromahub.rhythm.app.shared.presentation.components.dialogs.AppRestartDialog
import chromahub.rhythm.app.shared.presentation.components.player.PlayerChipOrderBottomSheet
import chromahub.rhythm.app.features.local.presentation.components.settings.HomeSectionOrderBottomSheet
import chromahub.rhythm.app.features.local.presentation.components.settings.LibraryTabOrderBottomSheet
import chromahub.rhythm.app.shared.presentation.components.Material3SettingsGroup
import chromahub.rhythm.app.shared.presentation.components.Material3SettingsItem

import chromahub.rhythm.app.shared.presentation.screens.settings.TunerSettingRow
import chromahub.rhythm.app.shared.presentation.screens.settings.TunerAnimatedSwitch
import chromahub.rhythm.app.shared.presentation.screens.settings.TunerSettingCard
import chromahub.rhythm.app.shared.presentation.screens.settings.SettingItem
import chromahub.rhythm.app.shared.presentation.screens.settings.SettingGroup


@Composable
fun ExperimentalFeaturesScreen(
    onBackClick: () -> Unit,
    onNavigateTo: (String) -> Unit = {},
    onNavigateToGoSettings: (() -> Unit)? = null
) {
    LabsSettingsScreen(
        onBackClick = onBackClick,
        onNavigateTo = onNavigateTo,
        onNavigateToGoSettings = onNavigateToGoSettings
    )
}

@Composable
fun LabsSettingsScreen(
    onBackClick: () -> Unit,
    onNavigateTo: (String) -> Unit = {},
    onNavigateToGoSettings: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val appSettings = AppSettings.getInstance(context)
    val appMode by appSettings.appMode.collectAsState()
    val hapticFeedbackEnabled by appSettings.hapticFeedbackEnabled.collectAsState()
    val enableAlbumEditing by appSettings.enableAlbumEditing.collectAsState()
    val haptic = LocalHapticFeedback.current
    
    // Third-party integrations states
    val broadcastStatusEnabled by appSettings.broadcastStatusEnabled.collectAsState()
    val bluetoothLyricsEnabled by appSettings.bluetoothLyricsEnabled.collectAsState()
    val legacyCompatibilityDefault by appSettings.bluetoothLyricsLegacyCarModeEnabled.collectAsState()
    val compatibilityProfiles by appSettings.bluetoothDisplayCompatibilityProfiles.collectAsState()
    val currentBtDisplayDevice by appSettings.currentBluetoothDisplayDevice.collectAsState()
    val offsetProfiles by appSettings.bluetoothLyricsOffsetPresets.collectAsState()
    val bluetoothLyricsLegacyCarModeEnabled = currentBtDisplayDevice != null &&
        chromahub.rhythm.app.util.bluetoothDisplayCompatibilityEnabled(currentBtDisplayDevice, compatibilityProfiles, legacyCompatibilityDefault)
    val bluetoothLyricsTextMode by appSettings.bluetoothLyricsTextMode.collectAsState()
    val bluetoothLyricsOffsetMs by appSettings.bluetoothLyricsOffsetMs.collectAsState()
    val bluetoothLyricsMaxChunkChars by appSettings.bluetoothLyricsMaxChunkChars.collectAsState()
    val bluetoothLyricsScrollCharsPerSecond by appSettings.bluetoothLyricsScrollCharsPerSecond.collectAsState()
    val bluetoothLyricsMinChunkHoldMs by appSettings.bluetoothLyricsMinChunkHoldMs.collectAsState()
    val bluetoothLyricsMetadataUpdateIntervalMs by
        appSettings.bluetoothLyricsMetadataUpdateIntervalMs.collectAsState()
    val lyricProfiles by appSettings.bluetoothLyricsProfiles.collectAsState()
    val activeLyricProfile = chromahub.rhythm.app.util.resolveBluetoothLyricsProfile(
        currentBtDisplayDevice, lyricProfiles,
        chromahub.rhythm.app.util.BluetoothLyricsProfile(bluetoothLyricsOffsetMs,
            bluetoothLyricsMaxChunkChars, bluetoothLyricsScrollCharsPerSecond,
            bluetoothLyricsMinChunkHoldMs, bluetoothLyricsMetadataUpdateIntervalMs, bluetoothLyricsTextMode),
        offsetProfiles)
    val forcePlayerCompactMode by appSettings.forcePlayerCompactMode.collectAsState()
    
    val updaterViewModel: AppUpdaterViewModel = viewModel()
    val latestVersion by updaterViewModel.latestVersion.collectAsState()

    var showRestartDialog by remember { mutableStateOf(false) }
    var restartDialogMessage by remember { mutableStateOf("") }
    var showBluetoothLyricsTuningDialog by remember { mutableStateOf(false) }
    var showBluetoothLyricsTextModeDialog by remember { mutableStateOf(false) }

    val audioRoutingMode by appSettings.audioRoutingMode.collectAsState()
    var showAudioRoutingDialog by remember { mutableStateOf(false) }

    CollapsibleHeaderScreen(
        title = context.getString(R.string.settings_labs),
        showBackButton = true,
        onBackClick = onBackClick
    ) { modifier ->
        val settingGroups = buildList {
            add(
                SettingGroup(
                    title = context.getString(R.string.settings_metadata_editing),
                    items = listOf(
                        SettingItem(
                            MaterialSymbolIcon("edit"),
                            context.getString(R.string.settings_enable_album_editing),
                            context.getString(R.string.settings_enable_album_editing_desc),
                            toggleState = enableAlbumEditing,
                            onToggleChange = { appSettings.setEnableAlbumEditing(it) }
                        )
                    )
                )
            )
            
            // Developer/Debugging features group
            add(
                SettingGroup(
                    title = context.getString(R.string.exp_developer_debugging),
                    items = listOf(
                        SettingItem(
                            icon = RhythmIcons.Devices.Usb,
                            title = context.getString(R.string.settings_audio_routing_mode),
                            description = when (audioRoutingMode) {
                                "app" -> context.getString(R.string.audio_routing_app)
                                "system" -> context.getString(R.string.audio_routing_system)
                                else -> context.getString(R.string.audio_routing_default)
                            },
                            onClick = { showAudioRoutingDialog = true }
                        ),
                        SettingItem(
                            MaterialSymbolIcon("running_with_errors"),
                            context.getString(R.string.exp_track_error_checker),
                            context.getString(R.string.exp_track_error_checker_desc),
                            toggleState = appSettings.trackErrorCheckerEnabled.collectAsState().value,
                            onToggleChange = { appSettings.setTrackErrorCheckerEnabled(it) }
                        ),
                        SettingItem(
                            RhythmIcons.Code,
                            context.getString(R.string.exp_codec_monitoring),
                            context.getString(R.string.exp_codec_monitoring_desc),
                            toggleState = appSettings.codecMonitoringEnabled.collectAsState().value,
                            onToggleChange = { appSettings.setCodecMonitoringEnabled(it) }
                        ),
                        SettingItem(
                            RhythmIcons.Headphones,
                            context.getString(R.string.exp_audio_device_logging),
                            context.getString(R.string.exp_audio_device_logging_desc),
                            toggleState = appSettings.audioDeviceLoggingEnabled.collectAsState().value,
                            onToggleChange = { appSettings.setAudioDeviceLoggingEnabled(it) }
                        ),
                        SettingItem(
                            RhythmIcons.BugReport,
                            context.getString(R.string.exp_test_crash),
                            context.getString(R.string.exp_test_crash_desc),
                            onClick = { chromahub.rhythm.app.util.CrashReporter.testCrash() }
                        ),
                        SettingItem(
                            MaterialSymbolIcon("smartphone"),
                            context.getString(R.string.exp_force_player_compact_mode),
                            context.getString(R.string.exp_force_player_compact_mode_desc),
                            toggleState = forcePlayerCompactMode,
                            onToggleChange = { appSettings.setForcePlayerCompactMode(it) }
                        ),
                        SettingItem(
                            MaterialSymbolIcon("cloud_queue"),
                            context.getString(R.string.exp_go_mode),
                            context.getString(R.string.exp_go_mode_desc),
                            toggleState = appMode == "STREAMING",
                            onToggleChange = { enabled ->
                                appSettings.setAppMode(if (enabled) "STREAMING" else "LOCAL")
                            },
                            onClick = { onNavigateToGoSettings?.invoke() }
                        )
                    )
                )
            )
            
            // Third-Party Integrations group
            add(
                SettingGroup(
                    title = context.getString(R.string.exp_third_party_integrations),
                    items = listOf(
                        SettingItem(
                            MaterialSymbolIcon("wifi"),
                            context.getString(R.string.broadcast_status_enabled),
                            context.getString(R.string.broadcast_status_desc),
                            toggleState = broadcastStatusEnabled,
                            onToggleChange = { appSettings.setBroadcastStatusEnabled(it) }
                        ),
                        SettingItem(
                            MaterialSymbolIcon("lyrics"),
                            context.getString(R.string.bluetooth_lyrics_enabled),
                            context.getString(R.string.bluetooth_lyrics_desc),
                            toggleState = bluetoothLyricsEnabled,
                            onToggleChange = { appSettings.setBluetoothLyricsEnabled(it) }
                        ),
                        SettingItem(
                            MaterialSymbolIcon("bluetooth_connected"),
                            context.getString(R.string.bluetooth_lyrics_legacy_car_mode),
                            if (currentBtDisplayDevice == null) context.getString(R.string.bluetooth_display_connect_to_configure)
                            else context.getString(R.string.bluetooth_lyrics_legacy_car_mode_desc),
                            enabled = bluetoothLyricsEnabled && currentBtDisplayDevice != null,
                            toggleState = bluetoothLyricsLegacyCarModeEnabled,
                            onToggleChange = { appSettings.setBluetoothDisplayCompatibility(currentBtDisplayDevice, it) }
                        ),
                        SettingItem(
                            MaterialSymbolIcon("language"),
                            context.getString(R.string.bluetooth_lyrics_text_mode),
                            bluetoothLyricsTextModeSummary(context, activeLyricProfile.textMode),
                            enabled = bluetoothLyricsEnabled,
                            onClick = { showBluetoothLyricsTextModeDialog = true }
                        ),
                        SettingItem(
                            MaterialSymbolIcon("sync_alt"),
                            context.getString(R.string.bluetooth_lyrics_tuning_title),
                            if (activeLyricProfile.auto) context.getString(
                                R.string.bluetooth_lyrics_auto_summary,
                                formatBluetoothLyricsOffsetValue(activeLyricProfile.offsetMs),
                                BluetoothLyricsAutoPlan.rulerMark(activeLyricProfile.panelDigits)
                            ) else context.getString(
                                R.string.bluetooth_lyrics_tuning_summary,
                                formatBluetoothLyricsOffsetValue(
                                    activeLyricProfile.offsetMs
                                ),
                                activeLyricProfile.maxChunkChars,
                                activeLyricProfile.scrollCharsPerSecond,
                                activeLyricProfile.metadataUpdateIntervalMs
                            ),
                            enabled = bluetoothLyricsEnabled,
                            onClick = { showBluetoothLyricsTuningDialog = true }
                        )
                    )
                )
            )
        }

        val lazyListState = rememberSaveable(
            saver = LazyListStateSaver
        ) {
            LazyListState()
        }

        LazyColumn(
            state = lazyListState,
            contentPadding = PaddingValues(bottom = 24.dp + LocalMiniPlayerPadding.current.calculateBottomPadding()),
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = 24.dp)
        ) {
            items(settingGroups, key = { "setting_${it.title}_${settingGroups.indexOf(it)}" }) { group ->
                Spacer(modifier = Modifier.height(24.dp))

                val materialItems = group.items.map { item ->
                    toMaterial3SettingsItem(context = context, item = item)
                }

                Material3SettingsGroup(
                    title = group.title,
                    items = materialItems,
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            }




            
            item {
                Spacer(modifier = Modifier.height(16.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp)
                ) {
                    Row(
                            verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                                imageVector = MaterialSymbolIcon("lightbulb", filled = true),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            contentDescription = null,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = context.getString(R.string.updates_experimental_coming),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }
            }

            item { Spacer(modifier = Modifier.height(40.dp)) }
        }
    }

    if (showRestartDialog) {
        AppRestartDialog(
            onDismiss = { showRestartDialog = false },
            onRestart = {
                showRestartDialog = false
                chromahub.rhythm.app.util.AppRestarter.restartApp(context)
            },
            onContinue = {
                showRestartDialog = false
            },
            message = restartDialogMessage
        )
    }

    if (showBluetoothLyricsTuningDialog) {
        val deviceForThisDialog = remember { currentBtDisplayDevice }
        val initialProfile = remember {
            if (deviceForThisDialog == null) appSettings.defaultBluetoothLyricsProfile()
            else appSettings.effectiveBluetoothLyricsProfile(deviceForThisDialog)
        }
        BluetoothLyricsTuningDialog(
            initial = initialProfile,
            deviceLabel = deviceForThisDialog?.name,
            onShowRuler = appSettings::showBluetoothRuler,
            onApply = { edited ->
                val latest = if (deviceForThisDialog == null) appSettings.defaultBluetoothLyricsProfile()
                    else appSettings.effectiveBluetoothLyricsProfile(deviceForThisDialog)
                appSettings.setBluetoothLyricsProfile(deviceForThisDialog, edited.copy(textMode = latest.textMode))
            },
            onDismiss = { showBluetoothLyricsTuningDialog = false }
        )
    }

    if (showBluetoothLyricsTextModeDialog) {
        val deviceForThisDialog = remember { currentBtDisplayDevice }
        BluetoothLyricsTextModeDialog(
            currentMode = appSettings.effectiveBluetoothLyricsProfile(deviceForThisDialog).textMode,
            onSelect = { appSettings.setBluetoothDisplayTextMode(deviceForThisDialog, it) },
            onDismiss = { showBluetoothLyricsTextModeDialog = false }
        )
    }

    // Show update bottomsheet - removed, now handled globally in LocalNavigation
    if (showAudioRoutingDialog) {
        AudioRoutingDialog(
            onDismiss = { showAudioRoutingDialog = false },
            appSettings = appSettings,
            context = context,
            haptic = haptic
        )
    }
}

internal fun bluetoothLyricsTextModeLabel(
    context: Context,
    mode: BluetoothLyricsTextMode
): String = context.getString(
    when (mode) {
        BluetoothLyricsTextMode.ORIGINAL -> R.string.bluetooth_lyrics_text_original
        BluetoothLyricsTextMode.TRANSLATION -> R.string.bluetooth_lyrics_text_translation
        BluetoothLyricsTextMode.ROMANIZATION -> R.string.bluetooth_lyrics_text_romanization
    }
)

internal fun bluetoothLyricsTextModeDescription(
    context: Context,
    mode: BluetoothLyricsTextMode
): String = context.getString(
    when (mode) {
        BluetoothLyricsTextMode.ORIGINAL -> R.string.bluetooth_lyrics_text_original_desc
        BluetoothLyricsTextMode.TRANSLATION -> R.string.bluetooth_lyrics_text_translation_desc
        BluetoothLyricsTextMode.ROMANIZATION -> R.string.bluetooth_lyrics_text_romanization_desc
    }
)

internal fun bluetoothLyricsTextModeSummary(
    context: Context,
    mode: BluetoothLyricsTextMode
): String = "${bluetoothLyricsTextModeLabel(context, mode)} — ${
    bluetoothLyricsTextModeDescription(
        context,
        mode
    )
}"

@Composable
internal fun BluetoothLyricsTextModeDialog(
    currentMode: BluetoothLyricsTextMode,
    onSelect: (BluetoothLyricsTextMode) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = MaterialSymbolIcon("language"),
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
        },
        title = { Text(stringResource(R.string.bluetooth_lyrics_text_mode)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.bluetooth_lyrics_text_mode_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                BluetoothLyricsTextMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onSelect(mode)
                                onDismiss()
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = currentMode == mode,
                            onClick = {
                                onSelect(mode)
                                onDismiss()
                            }
                        )
                        Column(modifier = Modifier.padding(start = 8.dp)) {
                            Text(
                                text = bluetoothLyricsTextModeLabel(context, mode),
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                text = bluetoothLyricsTextModeDescription(context, mode),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_cancel))
            }
        }
    )
}


@Composable
internal fun BluetoothLyricsTuningDialog(
    initial: BluetoothLyricsProfile,
    deviceLabel: String?,
    onShowRuler: (Long) -> Unit,
    onApply: (BluetoothLyricsProfile) -> Unit,
    onDismiss: () -> Unit,
    title: String? = null,
    quickControls: @Composable () -> Unit = {}
) {
    var draftOffsetMs by remember(initial) { mutableIntStateOf(initial.offsetMs) }
    var draftMaxChunkChars by remember(initial) { mutableIntStateOf(initial.maxChunkChars) }
    var draftScrollCharsPerSecond by remember(initial) { mutableIntStateOf(initial.scrollCharsPerSecond) }
    var draftMinChunkHoldMs by remember(initial) { mutableIntStateOf(initial.minChunkHoldMs) }
    var draftMetadataUpdateIntervalMs by remember(initial) { mutableIntStateOf(initial.metadataUpdateIntervalMs) }
    // Auto is saved per device, so it needs one to be connected.
    var draftAuto by remember(initial) { mutableStateOf(initial.auto && deviceLabel != null) }
    var draftPanelDigits by remember(initial) { mutableIntStateOf(initial.panelDigits) }
    var draftPanelScrolls by remember(initial) { mutableStateOf(initial.panelScrolls) }
    var draftShowNextLine by remember(initial) { mutableStateOf(initial.showNextLine) }
    DisposableEffect(Unit) { onDispose { onShowRuler(0L) } }
    val minOffset = AppSettings.BLUETOOTH_LYRICS_OFFSET_MIN_MS
    val maxOffset = AppSettings.BLUETOOTH_LYRICS_OFFSET_MAX_MS
    val presets = listOf(-1000, -500, -200, 0, 200, 500, 1000)
    val tuningPresets = listOf(
        BluetoothLyricsTuningPreset(
            label = stringResource(R.string.bluetooth_lyrics_preset_fast_singing),
            maxChunkChars = 19,
            scrollCharsPerSecond = 0,
            minChunkHoldMs = 350,
            metadataUpdateIntervalMs = 350
        ),
        BluetoothLyricsTuningPreset(
            label = stringResource(R.string.bluetooth_lyrics_preset_short),
            maxChunkChars = 26,
            scrollCharsPerSecond = 1,
            minChunkHoldMs = 900,
            metadataUpdateIntervalMs = BluetoothLyricsFormatter.DEFAULT_METADATA_UPDATE_INTERVAL_MS
        ),
        BluetoothLyricsTuningPreset(
            label = stringResource(R.string.bluetooth_lyrics_preset_scroll),
            maxChunkChars = 38,
            scrollCharsPerSecond = 6,
            minChunkHoldMs = 1200,
            metadataUpdateIntervalMs = BluetoothLyricsFormatter.DEFAULT_METADATA_UPDATE_INTERVAL_MS
        )
    )

    fun resetDrafts() {
        draftOffsetMs = 0
        draftMaxChunkChars = BluetoothLyricsFormatter.DEFAULT_MAX_CHUNK_CHARS
        draftScrollCharsPerSecond = BluetoothLyricsFormatter.DEFAULT_SCROLL_CHARS_PER_SECOND
        draftMinChunkHoldMs = BluetoothLyricsFormatter.DEFAULT_MIN_CHUNK_HOLD_MS
        draftMetadataUpdateIntervalMs = BluetoothLyricsFormatter.DEFAULT_METADATA_UPDATE_INTERVAL_MS
        draftAuto = false
        draftPanelDigits = BluetoothLyricsAutoPlan.DEFAULT_PANEL_DIGITS
        draftPanelScrolls = true
        draftShowNextLine = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = MaterialSymbolIcon("sync_alt"),
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
        },
        title = { Text(title ?: stringResource(R.string.bluetooth_lyrics_tuning_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = stringResource(R.string.bluetooth_lyrics_tuning_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (deviceLabel != null) {
                    Text(
                        text = stringResource(R.string.bluetooth_lyrics_profile_device, deviceLabel),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Text(
                        text = stringResource(R.string.bluetooth_lyrics_profile_default),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                quickControls()
                if (deviceLabel != null) {
                    BluetoothLyricsAutoControls(
                        auto = draftAuto,
                        onAutoChange = { draftAuto = it },
                        panelDigits = draftPanelDigits,
                        onPanelDigitsChange = { draftPanelDigits = BluetoothLyricsAutoPlan.coercePanelDigits(it) },
                        panelScrolls = draftPanelScrolls,
                        onPanelScrollsChange = { draftPanelScrolls = it },
                        showNextLine = draftShowNextLine,
                        onShowNextLineChange = { draftShowNextLine = it },
                        onShowRuler = { onShowRuler(BLUETOOTH_RULER_MS) }
                    )
                }
                if (!draftAuto) BluetoothLyricsGuidance()

                if (!draftAuto) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.bluetooth_lyrics_presets_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        tuningPresets.forEach { preset ->
                            FilterChip(
                                selected = draftMaxChunkChars == preset.maxChunkChars &&
                                    draftScrollCharsPerSecond == preset.scrollCharsPerSecond &&
                                    draftMinChunkHoldMs == preset.minChunkHoldMs &&
                                    draftMetadataUpdateIntervalMs == preset.metadataUpdateIntervalMs,
                                onClick = {
                                    draftMaxChunkChars = preset.maxChunkChars
                                    draftScrollCharsPerSecond = preset.scrollCharsPerSecond
                                    draftMinChunkHoldMs = preset.minChunkHoldMs
                                    draftMetadataUpdateIntervalMs = preset.metadataUpdateIntervalMs
                                },
                                label = { Text(preset.label) }
                            )
                        }
                    }
                }

                BluetoothLyricsTuningSlider(
                    title = stringResource(R.string.bluetooth_lyrics_offset_title),
                    description = stringResource(R.string.bluetooth_lyrics_offset_help),
                    valueLabel = formatBluetoothLyricsOffsetValue(draftOffsetMs),
                    value = draftOffsetMs,
                    valueRange = minOffset..maxOffset,
                    step = AppSettings.BLUETOOTH_LYRICS_OFFSET_STEP_MS,
                    onValueChange = { draftOffsetMs = it }
                )

                if (!draftAuto) BluetoothLyricsTuningSlider(
                    title = stringResource(R.string.bluetooth_lyrics_metadata_interval_title),
                    description = stringResource(R.string.bluetooth_lyrics_metadata_interval_help),
                    valueLabel = stringResource(
                        R.string.bluetooth_lyrics_metadata_interval_value,
                        draftMetadataUpdateIntervalMs
                    ),
                    value = draftMetadataUpdateIntervalMs,
                    valueRange = BluetoothLyricsFormatter.MIN_METADATA_UPDATE_INTERVAL_MS..
                        BluetoothLyricsFormatter.MAX_METADATA_UPDATE_INTERVAL_MS,
                    step = 50,
                    onValueChange = {
                        draftMetadataUpdateIntervalMs =
                            BluetoothLyricsFormatter.coerceMetadataUpdateIntervalMs(it)
                    }
                )

                if (!draftAuto) BluetoothLyricsTuningSlider(
                    title = stringResource(R.string.bluetooth_lyrics_max_chunk_title),
                    description = stringResource(R.string.bluetooth_lyrics_max_chunk_help),
                    valueLabel = stringResource(
                        R.string.bluetooth_lyrics_max_chunk_value,
                        draftMaxChunkChars
                    ),
                    value = draftMaxChunkChars,
                    valueRange = BluetoothLyricsFormatter.MIN_MAX_CHUNK_CHARS..
                        BluetoothLyricsFormatter.MAX_MAX_CHUNK_CHARS,
                    step = 1,
                    onValueChange = { draftMaxChunkChars = BluetoothLyricsFormatter.coerceMaxChunkChars(it) }
                )

                if (!draftAuto) BluetoothLyricsTuningSlider(
                    title = stringResource(R.string.bluetooth_lyrics_scroll_title),
                    description = stringResource(R.string.bluetooth_lyrics_scroll_help),
                    valueLabel = stringResource(
                        R.string.bluetooth_lyrics_scroll_value,
                        draftScrollCharsPerSecond
                    ),
                    value = draftScrollCharsPerSecond,
                    valueRange = BluetoothLyricsFormatter.MIN_SCROLL_CHARS_PER_SECOND..
                        BluetoothLyricsFormatter.MAX_SCROLL_CHARS_PER_SECOND,
                    step = 1,
                    onValueChange = {
                        draftScrollCharsPerSecond = BluetoothLyricsFormatter.coerceScrollCharsPerSecond(it)
                    }
                )

                if (!draftAuto) BluetoothLyricsTuningSlider(
                    title = stringResource(R.string.bluetooth_lyrics_min_chunk_hold_title),
                    description = stringResource(R.string.bluetooth_lyrics_min_chunk_hold_help),
                    valueLabel = formatBluetoothLyricsHoldValue(draftMinChunkHoldMs),
                    value = draftMinChunkHoldMs,
                    valueRange = BluetoothLyricsFormatter.MIN_MIN_CHUNK_HOLD_MS..
                        BluetoothLyricsFormatter.MAX_MIN_CHUNK_HOLD_MS,
                    step = 100,
                    onValueChange = { draftMinChunkHoldMs = BluetoothLyricsFormatter.coerceMinChunkHoldMs(it) }
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    presets.forEach { preset ->
                        FilterChip(
                            selected = draftOffsetMs == preset,
                            onClick = { draftOffsetMs = preset },
                            label = { Text(formatBluetoothLyricsOffsetValue(preset)) }
                        )
                    }
                }

                TextButton(onClick = ::resetDrafts) {
                    Text(stringResource(R.string.ui_reset))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onApply(
                        initial.copy(
                            offsetMs = draftOffsetMs,
                            maxChunkChars = draftMaxChunkChars,
                            scrollCharsPerSecond = draftScrollCharsPerSecond,
                            minChunkHoldMs = draftMinChunkHoldMs,
                            metadataUpdateIntervalMs = draftMetadataUpdateIntervalMs,
                            auto = draftAuto,
                            panelDigits = draftPanelDigits,
                            panelScrolls = draftPanelScrolls,
                            showNextLine = draftShowNextLine
                        )
                    )
                    onDismiss()
                }
            ) {
                Text(stringResource(R.string.ui_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_cancel))
            }
        }
    )
}

private data class BluetoothLyricsTuningPreset(
    val label: String,
    val maxChunkChars: Int,
    val scrollCharsPerSecond: Int,
    val minChunkHoldMs: Int,
    val metadataUpdateIntervalMs: Int
)

private const val BLUETOOTH_RULER_MS = 30_000L

@Composable
private fun BluetoothLyricsAutoControls(
    auto: Boolean,
    onAutoChange: (Boolean) -> Unit,
    panelDigits: Int,
    onPanelDigitsChange: (Int) -> Unit,
    panelScrolls: Boolean,
    onPanelScrollsChange: (Boolean) -> Unit,
    showNextLine: Boolean,
    onShowNextLineChange: (Boolean) -> Unit,
    onShowRuler: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        BluetoothLyricsSwitchRow(
            title = stringResource(R.string.bluetooth_lyrics_auto_title),
            description = stringResource(R.string.bluetooth_lyrics_auto_desc),
            checked = auto,
            onCheckedChange = onAutoChange
        )
        if (auto) {
            BluetoothLyricsTuningSlider(
                title = stringResource(R.string.bluetooth_lyrics_auto_width_title),
                description = stringResource(R.string.bluetooth_lyrics_auto_width_desc),
                valueLabel = BluetoothLyricsAutoPlan.rulerMark(panelDigits),
                value = panelDigits,
                valueRange = BluetoothLyricsAutoPlan.MIN_PANEL_DIGITS..BluetoothLyricsAutoPlan.MAX_PANEL_DIGITS - 1,
                step = 1,
                onValueChange = onPanelDigitsChange
            )
            OutlinedButton(onClick = onShowRuler, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.bluetooth_lyrics_auto_ruler))
            }
            BluetoothLyricsSwitchRow(
                title = stringResource(R.string.bluetooth_lyrics_auto_scroll_title),
                description = stringResource(R.string.bluetooth_lyrics_auto_scroll_desc),
                checked = panelScrolls,
                onCheckedChange = onPanelScrollsChange
            )
            BluetoothLyricsSwitchRow(
                title = stringResource(R.string.bluetooth_lyrics_auto_next_title),
                description = stringResource(R.string.bluetooth_lyrics_auto_next_desc),
                checked = showNextLine,
                onCheckedChange = onShowNextLineChange
            )
        }
    }
}

@Composable
private fun BluetoothLyricsSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun BluetoothLyricsGuidance() {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = stringResource(R.string.bluetooth_lyrics_how_to_title),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(R.string.bluetooth_lyrics_how_to_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun BluetoothLyricsTuningSlider(
    title: String,
    description: String,
    valueLabel: String,
    value: Int,
    valueRange: IntRange,
    step: Int,
    onValueChange: (Int) -> Unit
) {
    val safeStep = step.coerceAtLeast(1)
    val sliderSteps = ((valueRange.last - valueRange.first) / safeStep - 1).coerceAtLeast(0)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Slider(
            value = value.toFloat(),
            onValueChange = { rawValue ->
                onValueChange(roundBluetoothLyricsSliderValue(rawValue, valueRange, safeStep))
            },
            valueRange = valueRange.first.toFloat()..valueRange.last.toFloat(),
            steps = sliderSteps,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun roundBluetoothLyricsSliderValue(
    rawValue: Float,
    valueRange: IntRange,
    step: Int
): Int {
    val min = valueRange.first
    val roundedSteps = kotlin.math.round((rawValue - min) / step).toInt()
    return (min + roundedSteps * step).coerceIn(valueRange.first, valueRange.last)
}

private fun formatBluetoothLyricsOffsetValue(offsetMs: Int): String {
    return when {
        offsetMs > 0 -> "+${offsetMs}ms"
        else -> "${offsetMs}ms"
    }
}

private fun formatBluetoothLyricsHoldValue(holdMs: Int): String {
    return if (holdMs >= 1000 && holdMs % 1000 == 0) {
        "${holdMs / 1000}s"
    } else {
        "${holdMs}ms"
    }
}


fun getUpdateSourceLabel(context: Context, source: String): String {
    return when (source.lowercase()) {
        "github" -> context.getString(R.string.updates_source_github_label)
        "fdroid" -> context.getString(R.string.updates_source_fdroid_label)
        else -> context.getString(R.string.updates_source_installed_label)
    }
}



/**
 * Toggle card for individual decoration elements
 */
@Composable
fun DecorationToggleCard(
    title: String,
    description: String,
    icon: MaterialSymbolIcon,
    isEnabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isEnabled)
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
            else
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Icon with background
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (isEnabled)
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
                else
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.1f),
                modifier = Modifier.size(36.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.fillMaxSize()
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (isEnabled)
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Text content
            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = if (isEnabled)
                        MaterialTheme.colorScheme.onSurface
                    else
                        MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                )
            }

            // Toggle switch
            TunerAnimatedSwitch(
                checked = isEnabled,
                onCheckedChange = {
                    onToggle(it)
                }
            )
        }
    }
}



fun getFestivalDisplayName(festivalType: String): String {
    return when (festivalType) {
        "CHRISTMAS" -> "Christmas"
        "NEW_YEAR" -> "New Year"
        "NONE" -> "None"
        "CUSTOM" -> "Custom"
        else -> "Not selected"
    }
}
