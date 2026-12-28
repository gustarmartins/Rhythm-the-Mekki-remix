/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package chromahub.rhythm.app.shared.presentation.screens.settings

import chromahub.rhythm.app.shared.presentation.components.bottomsheets.AdaptiveSheetScrollContainer
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.RhythmAdaptiveModalSheet
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.SheetAdaptiveType
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.StandardBottomSheetHeader
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.groupedBottomSheetItemShape
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import chromahub.rhythm.app.util.SongSelectionResumePolicy
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll


import chromahub.rhythm.app.ui.LocalMiniPlayerPadding
import androidx.compose.foundation.layout.PaddingValues
import chromahub.rhythm.app.shared.presentation.components.icons.RhythmIcons
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import chromahub.rhythm.app.shared.presentation.components.icons.Icon

import android.content.Context
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import chromahub.rhythm.app.ui.utils.LazyListStateSaver
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.util.HapticUtils
import chromahub.rhythm.app.util.HapticType
import chromahub.rhythm.app.shared.presentation.components.common.CollapsibleHeaderScreen
import chromahub.rhythm.app.shared.presentation.components.common.ExpressiveButtonGroup
import chromahub.rhythm.app.shared.presentation.components.Material3SettingsGroup
import chromahub.rhythm.app.shared.presentation.components.Material3SettingsItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource

@Composable
fun QueueSettingsScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val appSettings = AppSettings.getInstance(context)
    val hapticFeedback = LocalHapticFeedback.current

    val shuffleUsesExoplayer by appSettings.shuffleUsesExoplayer.collectAsState()
    val keepShuffleOnSelection by appSettings.keepShuffleOnSelection.collectAsState()
    val shuffleModePersistence by appSettings.shuffleModePersistence.collectAsState()
    val repeatModePersistence by appSettings.repeatModePersistence.collectAsState()
    val autoAddToQueue by appSettings.autoAddToQueue.collectAsState()
    val respectAlbumOnPlay by appSettings.respectAlbumOnPlay.collectAsState()
    val clearQueueOnNewSong by appSettings.clearQueueOnNewSong.collectAsState()
    val hidePlayedQueueSongs by appSettings.hidePlayedQueueSongs.collectAsState()
    val contextQueuePreference by appSettings.contextQueuePreference.collectAsState()
    val contextQueuePrefExplicit by appSettings.contextQueuePrefExplicit.collectAsState()
    val contextQueuePersistenceRaw by appSettings.contextQueuePersistence.collectAsState()
    val continueWithLibrary by appSettings.continueWithDeviceLibrary.collectAsState()
    val onlineSuggestionsEnabled by appSettings.onlineSuggestionsEnabled.collectAsState()
    val listenBrainzUsername by appSettings.listenBrainzUsername.collectAsState()
    val deezerSuggestionsEnabled by appSettings.deezerSuggestionsEnabled.collectAsState()
    val openStatus by chromahub.rhythm.app.infrastructure.network.OpenMusicRecommendations.shared.lastStatus.collectAsState()
    var showOpenSourcesDialog by remember { mutableStateOf(false) }
    val lastFmEnabled by appSettings.lastFmRecommendationsEnabled.collectAsState()
    val lastFmKey by appSettings.lastFmApiKey.collectAsState()
    val lastFmUsername by appSettings.lastFmUsername.collectAsState()
    val lastFmStatus by chromahub.rhythm.app.infrastructure.network.LastFmRecommendations.shared.lastStatus.collectAsState()
    var showLastFmKeyDialog by remember { mutableStateOf(false) }
    val showAlreadyPlayedSongsInQueue = !hidePlayedQueueSongs
    val deezerActive = chromahub.rhythm.app.BuildConfig.ENABLE_DEEZER && deezerSuggestionsEnabled
    val openActive = onlineSuggestionsEnabled && (deezerActive || listenBrainzUsername.isNotBlank())
    val lastFmActive = lastFmEnabled && lastFmKey.isNotBlank()
    val effectiveContextQueuePreference = chromahub.rhythm.app.shared.data.model.resolveContextQueuePreference(
        storedPreference = contextQueuePreference,
        explicit = contextQueuePrefExplicit,
        lastFmActive = openActive || lastFmActive
    )
    val mixEnabled = autoAddToQueue || continueWithLibrary
    val showQueueDialog by appSettings.showQueueDialog.collectAsState()
    val listQueueActionBehavior by appSettings.listQueueActionBehavior.collectAsState()
    val queuePersistenceEnabled by appSettings.queuePersistenceEnabled.collectAsState()
    val resumeOnSelection by appSettings.resumeOnSongSelection.collectAsState()
    val pauseSeconds by appSettings.selectionPauseSeconds.collectAsState()
    val idleSeconds by appSettings.selectionIdleSeconds.collectAsState()
    var editingResumeThreshold by rememberSaveable { mutableStateOf<String?>(null) }
    fun thresholdSummary(value: Long): String = when (value) {
        -1L -> context.getString(R.string.selection_resume_never)
        0L -> context.getString(R.string.selection_resume_immediately)
        else -> context.getString(R.string.selection_resume_after_seconds, value)
    }


    var showListQueueBehaviorDialog by remember { mutableStateOf(false) }
    var showQueueDialogSettingDialog by remember { mutableStateOf(false) }
    var showContextPrefBottomSheet by remember { mutableStateOf(false) }

    CollapsibleHeaderScreen(
        title = context.getString(R.string.settings_queue_title),
        showBackButton = true,
        onBackClick = onBackClick
    ) { modifier ->
        val settingGroups = listOf(
            SettingGroup(
                title = context.getString(R.string.settings_queue_behavior),
                items = buildList {
                    add(
                        SettingItem(
                            MaterialSymbolIcon("album", filled = true),
                            context.getString(R.string.settings_respect_album_on_play),
                            context.getString(R.string.settings_respect_album_on_play_desc),
                            toggleState = respectAlbumOnPlay,
                            onToggleChange = { appSettings.setRespectAlbumOnPlay(it) }
                        )
                    )
                    add(
                        SettingItem(
                            RhythmIcons.Sort,
                            context.getString(R.string.settings_list_queue_action_dialog),
                            when (listQueueActionBehavior) {
                                "ask" -> context.getString(R.string.settings_list_queue_action_ask)
                                "play_next" -> context.getString(R.string.settings_list_queue_action_play_next)
                                "add_to_end" -> context.getString(R.string.settings_list_queue_action_add_to_end)
                                else -> context.getString(R.string.settings_list_queue_action_replace)
                            },
                            onClick = { showListQueueBehaviorDialog = true }
                        )
                    )
                    add(
                        SettingItem(
                            RhythmIcons.Play,
                            context.getString(R.string.selection_resume_title),
                            context.getString(R.string.selection_resume_desc),
                            toggleState = resumeOnSelection,
                            onToggleChange = { appSettings.setResumeOnSongSelection(it) }
                        )
                    )
                    if (resumeOnSelection) {
                        add(SettingItem(
                            MaterialSymbolIcon("timer"),
                            context.getString(R.string.selection_resume_pause_title),
                            thresholdSummary(pauseSeconds),
                            onClick = { editingResumeThreshold = "pause" }
                        ))
                        add(SettingItem(
                            MaterialSymbolIcon("history"),
                            context.getString(R.string.selection_resume_idle_title),
                            thresholdSummary(idleSeconds),
                            onClick = { editingResumeThreshold = "idle" }
                        ))
                    }
                    add(
                        SettingItem(
                            MaterialSymbolIcon("help", filled = true),
                            context.getString(R.string.settings_queue_action_dialog),
                            when {
                                clearQueueOnNewSong -> context.getString(R.string.settings_queue_action_dialog_desc_disabled)
                                showQueueDialog -> context.getString(R.string.settings_queue_action_dialog_desc_ask)
                                else -> context.getString(R.string.settings_queue_action_dialog_desc_always)
                            },
                            onClick = { showQueueDialogSettingDialog = true },
                            enabled = !clearQueueOnNewSong
                        )
                    )
                    add(
                        SettingItem(
                            RhythmIcons.Delete,
                            context.getString(R.string.settings_clear_queue_on_new_song),
                            context.getString(R.string.settings_clear_queue_on_new_song_desc),
                            toggleState = clearQueueOnNewSong,
                            onToggleChange = { appSettings.setClearQueueOnNewSong(it) }
                        )
                    )
                }
            ),
            SettingGroup(
                title = context.getString(R.string.settings_section_shuffle_repeat),
                items = listOf(
                    SettingItem(
                        RhythmIcons.Shuffle,
                        context.getString(R.string.settings_use_exoplayer_shuffle),
                        context.getString(R.string.settings_use_exoplayer_shuffle_desc),
                        toggleState = shuffleUsesExoplayer,
                        onToggleChange = { appSettings.setShuffleUsesExoplayer(it) }
                    ),
                    SettingItem(
                        MaterialSymbolIcon("shuffle_on", filled = true),
                        context.getString(R.string.settings_keep_shuffle_on_selection),
                        context.getString(R.string.settings_keep_shuffle_on_selection_desc),
                        toggleState = keepShuffleOnSelection,
                        onToggleChange = { appSettings.setKeepShuffleOnSelection(it) }
                    ),
                    SettingItem(
                        RhythmIcons.Shuffle,
                        context.getString(R.string.settings_remember_shuffle_mode),
                        context.getString(R.string.settings_remember_shuffle_mode_desc),
                        toggleState = shuffleModePersistence,
                        onToggleChange = { appSettings.setShuffleModePersistence(it) }
                    ),
                    SettingItem(
                        RhythmIcons.Repeat,
                        context.getString(R.string.settings_remember_repeat_mode),
                        context.getString(R.string.settings_remember_repeat_mode_desc),
                        toggleState = repeatModePersistence,
                        onToggleChange = { appSettings.setRepeatModePersistence(it) }
                    )
                )
            ),
            SettingGroup(
                title = context.getString(R.string.settings_queue_autofill),
                items = buildList {
                    add(
                        SettingItem(
                            RhythmIcons.AddToQueue,
                            context.getString(R.string.settings_auto_queue),
                            context.getString(R.string.settings_auto_queue_desc),
                            toggleState = autoAddToQueue,
                            onToggleChange = { appSettings.setAutoAddToQueue(it) }
                        )
                    )
                    add(SettingItem(
                        RhythmIcons.Shuffle,
                        context.getString(R.string.settings_continue_with_device_library),
                        context.getString(R.string.settings_continue_with_device_library_desc),
                        toggleState = continueWithLibrary,
                        onToggleChange = { appSettings.setContinueWithDeviceLibrary(it) }
                    ))
                    add(
                        SettingItem(
                            RhythmIcons.Tune,
                            context.getString(R.string.settings_context_queue_preference),
                            when (effectiveContextQueuePreference) {
                                "SMART" -> context.getString(R.string.settings_context_pref_smart)
                                "ARTIST_FIRST" -> context.getString(R.string.settings_context_pref_artist_first)
                                "GENRE_FIRST" -> context.getString(R.string.settings_context_pref_genre_first)
                                else -> context.getString(R.string.settings_context_pref_random)
                            },
                            onClick = { showContextPrefBottomSheet = true },
                            enabled = mixEnabled
                        )
                    )
                    add(SettingItem(
                        MaterialSymbolIcon("auto_awesome"),
                        context.getString(R.string.settings_open_recommendations),
                        buildString {
                            append(context.getString(R.string.settings_open_recommendations_desc))
                            if (openActive && !openStatus.isNullOrBlank()) {
                                append("\n")
                                append(openStatus)
                            }
                        },
                        toggleState = onlineSuggestionsEnabled,
                        onToggleChange = { enabled ->
                            appSettings.setOnlineSuggestionsEnabled(enabled)
                        }
                    ))
                    add(SettingItem(
                        MaterialSymbolIcon("hub"),
                        context.getString(R.string.settings_open_recommendations_setup),
                        when {
                            !deezerActive && listenBrainzUsername.isBlank() ->
                                context.getString(R.string.settings_open_recommendations_setup_none)
                            listenBrainzUsername.isNotBlank() && deezerActive ->
                                context.getString(R.string.settings_open_recommendations_setup_both, listenBrainzUsername)
                            listenBrainzUsername.isNotBlank() ->
                                context.getString(R.string.settings_open_recommendations_setup_lb, listenBrainzUsername)
                            else -> context.getString(R.string.settings_open_recommendations_setup_deezer)
                        },
                        onClick = { showOpenSourcesDialog = true }
                    ))
                    add(SettingItem(
                        MaterialSymbolIcon("explore"),
                        context.getString(R.string.settings_lastfm_recommendations),
                        buildString {
                            append(context.getString(R.string.settings_lastfm_recommendations_desc))
                            if (lastFmActive && !lastFmStatus.isNullOrBlank()) {
                                append("\n")
                                append(lastFmStatus)
                            }
                        },
                        toggleState = lastFmEnabled,
                        onToggleChange = { enabled ->
                            if (enabled && lastFmKey.isBlank()) showLastFmKeyDialog = true
                            else appSettings.setLastFmRecommendationsEnabled(enabled)
                        }
                    ))
                    add(SettingItem(
                        MaterialSymbolIcon("key"),
                        context.getString(R.string.settings_lastfm_api_key),
                        when {
                            lastFmKey.isBlank() -> context.getString(R.string.settings_lastfm_key_not_set)
                            lastFmEnabled && lastFmUsername.isNotBlank() -> context.getString(R.string.settings_lastfm_key_saved_active_user, lastFmUsername)
                            lastFmEnabled -> context.getString(R.string.settings_lastfm_key_saved_active)
                            else -> context.getString(R.string.settings_lastfm_key_saved_paused)
                        },
                        onClick = { showLastFmKeyDialog = true }
                    ))
                    add(
                        SettingItem(
                            RhythmIcons.Repeat,
                            context.getString(R.string.settings_context_queue_persistence),
                            context.getString(R.string.settings_context_queue_persistence_desc),
                            data = "context_queue_persistence",
                            enabled = autoAddToQueue
                        )
                    )
                }
            ),
            SettingGroup(
                title = context.getString(R.string.settings_queue_display),
                items = listOf(
                    SettingItem(
                        RhythmIcons.Queue,
                        context.getString(R.string.settings_show_played_queue_songs),
                        context.getString(R.string.settings_show_played_queue_songs_desc),
                        toggleState = showAlreadyPlayedSongsInQueue,
                        onToggleChange = { appSettings.setHidePlayedQueueSongs(!it) }
                    ),
                    SettingItem(
                        MaterialSymbolIcon("history", filled = true),
                        context.getString(R.string.settings_remember_queue),
                        context.getString(R.string.settings_remember_queue_desc),
                        toggleState = queuePersistenceEnabled,
                        onToggleChange = { appSettings.setQueuePersistenceEnabled(it) }
                    )
                )
            )
        )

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
            items(
                items = settingGroups,
                key = { "queue_${it.title}" },
                contentType = { "settingGroup" }
            ) { group ->
                Spacer(modifier = Modifier.height(24.dp))

                val materialItems = group.items.map { item ->
                    Material3SettingsItem(
                        icon = item.icon,
                        title = { Text(item.title) },
                        description = {
                            Column {
                                item.description?.let { desc -> Text(desc) }

                                if (item.data == "context_queue_persistence") {
                                    val persistenceOptions = listOf(
                                        "EPHEMERAL" to context.getString(R.string.settings_context_persistence_ephemeral),
                                        "PERSISTENT" to context.getString(R.string.settings_context_persistence_persistent)
                                    )
                                    val selectedIndex = persistenceOptions
                                        .indexOfFirst { it.first == contextQueuePersistenceRaw }
                                        .coerceAtLeast(0)

                                    Spacer(modifier = Modifier.height(10.dp))
                                    ExpressiveButtonGroup(
                                        items = persistenceOptions.map { it.second },
                                        selectedIndex = selectedIndex,
                                        onItemClick = { index ->
                                            HapticUtils.performHapticFeedback(
                                                context,
                                                hapticFeedback,
                                                HapticType.LIGHT
                                            )
                                            appSettings.setContextQueuePersistence(
                                                persistenceOptions[index].first
                                            )
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = item.enabled
                                    )
                                }
                            }
                        },
                        trailingContent = if (item.toggleState != null) {
                            {
                                TunerAnimatedSwitch(
                                    checked = item.toggleState,
                                    onCheckedChange = {
                                        item.onToggleChange?.invoke(it)
                                    }
                                )
                            }
                        } else if (item.onClick != null) {
                            {
                                Icon(
                                    imageVector = MaterialSymbolIcon("arrow_forward_ios", filled = true),
                                    contentDescription = context.getString(R.string.cd_navigate),
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            null
                        },
                        isHighlighted = item.toggleState == true,
                        enabled = item.enabled,
                        onClick = when {
                            item.onClick != null -> {
                                {
                                    HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.HEAVY)
                                    item.onClick.invoke()
                                }
                            }

                            item.toggleState != null && item.onToggleChange != null -> {
                                {
                                    HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.LIGHT)
                                    item.onToggleChange.invoke(!item.toggleState)
                                }
                            }

                            else -> null
                        }
                    )
                }

                Material3SettingsGroup(
                    title = group.title,
                    items = materialItems,
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            }

            item(key = "queue_bottom_spacer") { Spacer(modifier = Modifier.height(100.dp)) }
        }
    }

    if (showOpenSourcesDialog) {
        var editedLbUser by remember { mutableStateOf(listenBrainzUsername) }
        var editedUseDeezer by remember { mutableStateOf(deezerSuggestionsEnabled) }
        var testing by remember { mutableStateOf(false) }
        var testFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
        val scope = rememberCoroutineScope()
        AlertDialog(
            onDismissRequest = { showOpenSourcesDialog = false },
            title = { Text(stringResource(R.string.settings_open_recommendations_setup)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.settings_open_recommendations_dialog_desc))
                    OutlinedTextField(
                        value = editedLbUser,
                        onValueChange = {
                            editedLbUser = it
                            testFeedback = null
                        },
                        singleLine = true,
                        label = { Text(stringResource(R.string.settings_listenbrainz_username)) },
                        supportingText = { Text(stringResource(R.string.settings_listenbrainz_username_hint)) }
                    )
                    if (chromahub.rhythm.app.BuildConfig.ENABLE_DEEZER) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    stringResource(R.string.settings_deezer_suggestions),
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    stringResource(R.string.settings_deezer_suggestions_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TunerAnimatedSwitch(
                                checked = editedUseDeezer,
                                onCheckedChange = {
                                    editedUseDeezer = it
                                    testFeedback = null
                                }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            enabled = !testing && (editedLbUser.isNotBlank() || (chromahub.rhythm.app.BuildConfig.ENABLE_DEEZER && editedUseDeezer)),
                            onClick = {
                                testing = true
                                testFeedback = null
                                scope.launch {
                                    val result = chromahub.rhythm.app.infrastructure.network.OpenMusicRecommendations.shared
                                        .verify(editedLbUser, chromahub.rhythm.app.BuildConfig.ENABLE_DEEZER && editedUseDeezer)
                                    testing = false
                                    testFeedback = result.fold(
                                        onSuccess = { true to it },
                                        onFailure = { false to (it.message ?: "Connection failed") }
                                    )
                                }
                            }
                        ) {
                            Text(stringResource(if (testing) R.string.settings_open_testing else R.string.settings_lastfm_test_connection))
                        }
                        TextButton(onClick = {
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://listenbrainz.org/settings/music-services/details/")))
                        }) { Text(stringResource(R.string.settings_listenbrainz_import)) }
                    }
                    testFeedback?.let { (ok, message) ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val lbChanged = editedLbUser.trim().removePrefix("@")
                    appSettings.setListenBrainzUsername(lbChanged)
                    appSettings.setDeezerSuggestionsEnabled(editedUseDeezer)
                    if (!onlineSuggestionsEnabled && (lbChanged.isNotBlank() || editedUseDeezer)) {
                        appSettings.setOnlineSuggestionsEnabled(true)
                    }
                    showOpenSourcesDialog = false
                }) { Text(stringResource(R.string.ui_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showOpenSourcesDialog = false }) {
                    Text(stringResource(R.string.ui_cancel))
                }
            }
        )
    }

    if (showLastFmKeyDialog) {
        var editedKey by remember { mutableStateOf(lastFmKey) }
        var editedUsername by remember { mutableStateOf(lastFmUsername) }
        var testing by remember { mutableStateOf(false) }
        var testFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
        val scope = rememberCoroutineScope()
        AlertDialog(
            onDismissRequest = { showLastFmKeyDialog = false },
            title = { Text(stringResource(R.string.settings_lastfm_api_key)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.settings_lastfm_key_desc))
                    OutlinedTextField(
                        value = editedKey,
                        onValueChange = {
                            editedKey = it
                            testFeedback = null
                        },
                        singleLine = true,
                        label = { Text(stringResource(R.string.settings_lastfm_api_key)) },
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                    )
                    OutlinedTextField(
                        value = editedUsername,
                        onValueChange = {
                            editedUsername = it
                            testFeedback = null
                        },
                        singleLine = true,
                        label = { Text(stringResource(R.string.settings_lastfm_username)) },
                        supportingText = { Text(stringResource(R.string.settings_lastfm_username_hint)) }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            enabled = editedKey.isNotBlank() && !testing,
                            onClick = {
                                testing = true
                                testFeedback = null
                                scope.launch {
                                    val result = chromahub.rhythm.app.infrastructure.network.LastFmRecommendations.shared
                                        .verifyCredentials(editedKey, editedUsername)
                                    testing = false
                                    testFeedback = result.fold(
                                        onSuccess = { true to it },
                                        onFailure = { false to (it.message ?: "Connection failed") }
                                    )
                                }
                            }
                        ) {
                            Text(stringResource(if (testing) R.string.settings_lastfm_testing else R.string.settings_lastfm_test_connection))
                        }
                        TextButton(onClick = {
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://www.last.fm/api/account/create")))
                        }) { Text(stringResource(R.string.settings_lastfm_get_key)) }
                    }
                    testFeedback?.let { (ok, message) ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val hasKey = editedKey.trim().isNotBlank()
                    appSettings.setLastFmApiKey(editedKey)
                    appSettings.setLastFmUsername(editedUsername)
                    // Adding the first key turns suggestions on. Later edits keep the owner's switch.
                    if (!hasKey) appSettings.setLastFmRecommendationsEnabled(false)
                    else if (lastFmKey.isBlank()) appSettings.setLastFmRecommendationsEnabled(true)
                    showLastFmKeyDialog = false
                }) { Text(stringResource(R.string.ui_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showLastFmKeyDialog = false }) {
                    Text(stringResource(R.string.ui_cancel))
                }
            }
        )
    }

    editingResumeThreshold?.let { threshold ->
        SelectionResumeThresholdDialog(
            title = stringResource(if (threshold == "pause") R.string.selection_resume_pause_title else R.string.selection_resume_idle_title),
            description = stringResource(if (threshold == "pause") R.string.selection_resume_pause_desc else R.string.selection_resume_idle_desc),
            initialValue = if (threshold == "pause") pauseSeconds else idleSeconds,
            onDismiss = { editingResumeThreshold = null },
            onSave = { seconds ->
                if (threshold == "pause") appSettings.setSelectionPauseSeconds(seconds)
                else appSettings.setSelectionIdleSeconds(seconds)
                editingResumeThreshold = null
            }
        )
    }

    if (showContextPrefBottomSheet) {
        ContextQueuePreferenceBottomSheet(
            currentPreference = effectiveContextQueuePreference,
            onDismiss = { showContextPrefBottomSheet = false },
            onSelect = { pref ->
                appSettings.setContextQueuePreference(pref)
                showContextPrefBottomSheet = false
            }
        )
    }

    if (showListQueueBehaviorDialog) {
        val haptic = LocalHapticFeedback.current
        val scope = rememberCoroutineScope()
        val listQueueSheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))

        RhythmAdaptiveModalSheet(
            adaptiveType = SheetAdaptiveType.AUTO_DIALOG,
            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
            onDismissRequest = { showListQueueBehaviorDialog = false },
            sheetState = listQueueSheetState,
            dragHandle = {
                BottomSheetDefaults.DragHandle(
                    color = MaterialTheme.colorScheme.primary
                )
            },
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ) {
            StandardBottomSheetHeader(
                title = context.getString(R.string.list_queue_behavior_title),
                subtitle = context.getString(R.string.list_queue_behavior_desc),
                visible = true
            )

            val scrollState = rememberScrollState()

            AdaptiveSheetScrollContainer(
                scrollState = scrollState,
                modifier = Modifier.fillMaxWidth()
            ) { endPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(start = 24.dp, end = 24.dp + endPadding, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val options = listOf(
                        "replace" to Triple(
                            context.getString(R.string.list_queue_behavior_replace_title),
                            context.getString(R.string.list_queue_behavior_replace_desc),
                            RhythmIcons.Playlist
                        ),
                        "ask" to Triple(
                            context.getString(R.string.list_queue_behavior_ask_title),
                            context.getString(R.string.list_queue_behavior_ask_desc),
                            MaterialSymbolIcon("help", filled = true)
                        ),
                        "play_next" to Triple(
                            context.getString(R.string.list_queue_behavior_play_next_title),
                            context.getString(R.string.list_queue_behavior_play_next_desc),
                            RhythmIcons.Play
                        ),
                        "add_to_end" to Triple(
                            context.getString(R.string.list_queue_behavior_add_end_title),
                            context.getString(R.string.list_queue_behavior_add_end_desc),
                            RhythmIcons.AddToPlaylist
                        )
                    )

                    options.forEachIndexed { index, (value, option) ->
                        val isSelected = listQueueActionBehavior == value

                        Card(
                            onClick = {
                                HapticUtils.performHapticFeedback(context, haptic, HapticType.LIGHT)
                                scope.launch {
                                    appSettings.setListQueueActionBehavior(value)
                                    showListQueueBehaviorDialog = false
                                }
                            },
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected)
                                    MaterialTheme.colorScheme.primaryContainer
                                else
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                            ),
                            shape = groupedBottomSheetItemShape(index, options.size),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = option.third,
                                    contentDescription = null,
                                    tint = if (isSelected)
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    else
                                        MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(if (isSelected) 30.dp else 26.dp)
                                )

                                Spacer(modifier = Modifier.width(16.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = option.first,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isSelected)
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        else
                                            MaterialTheme.colorScheme.onSurface
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = option.second,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isSelected)
                                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                        else
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                if (isSelected) {
                                    Icon(
                                        imageVector = RhythmIcons.CheckCircle,
                                        contentDescription = context.getString(R.string.ui_selected),
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(28.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showQueueDialogSettingDialog) {
        val haptic = LocalHapticFeedback.current
        val scope = rememberCoroutineScope()
        val queueSheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))

        RhythmAdaptiveModalSheet(
            adaptiveType = SheetAdaptiveType.AUTO_DIALOG,
            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
            onDismissRequest = { showQueueDialogSettingDialog = false },
            sheetState = queueSheetState,
            dragHandle = {
                BottomSheetDefaults.DragHandle(
                    color = MaterialTheme.colorScheme.primary
                )
            },
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ) {
            StandardBottomSheetHeader(
                title = context.getString(R.string.queue_action_title),
                subtitle = context.getString(R.string.queue_action_choose),
                visible = true
            )

            val scrollState = rememberScrollState()

            AdaptiveSheetScrollContainer(
                scrollState = scrollState,
                modifier = Modifier.fillMaxWidth()
            ) { endPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(start = 24.dp, end = 24.dp + endPadding, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Card(
                        onClick = {
                            HapticUtils.performHapticFeedback(context, haptic, HapticType.LIGHT)
                            scope.launch {
                                appSettings.setShowQueueDialog(true)
                                showQueueDialogSettingDialog = false
                            }
                        },
                        colors = CardDefaults.cardColors(
                            containerColor = if (showQueueDialog)
                                MaterialTheme.colorScheme.primaryContainer
                            else
                                MaterialTheme.colorScheme.surfaceContainerHigh
                        ),
                        shape = groupedBottomSheetItemShape(0, 2),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = MaterialSymbolIcon("help", filled = true),
                                contentDescription = null,
                                tint = if (showQueueDialog)
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                else
                                    MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(if (showQueueDialog) 30.dp else 26.dp)
                            )

                            Spacer(modifier = Modifier.width(16.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = context.getString(R.string.queue_action_ask_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (showQueueDialog)
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    else
                                        MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = context.getString(R.string.queue_action_ask_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (showQueueDialog)
                                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                    else
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            if (showQueueDialog) {
                                Icon(
                                    imageVector = RhythmIcons.CheckCircle,
                                    contentDescription = stringResource(R.string.streaming_selected),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }
                    }

                    Card(
                        onClick = {
                            HapticUtils.performHapticFeedback(context, haptic, HapticType.LIGHT)
                            scope.launch {
                                appSettings.setShowQueueDialog(false)
                                showQueueDialogSettingDialog = false
                            }
                        },
                        colors = CardDefaults.cardColors(
                            containerColor = if (!showQueueDialog)
                                MaterialTheme.colorScheme.primaryContainer
                            else
                                MaterialTheme.colorScheme.surfaceContainerHigh
                        ),
                        shape = groupedBottomSheetItemShape(1, 2),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = RhythmIcons.Play,
                                contentDescription = null,
                                tint = if (!showQueueDialog)
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                else
                                    MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(if (!showQueueDialog) 30.dp else 26.dp)
                            )

                            Spacer(modifier = Modifier.width(16.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = context.getString(R.string.queue_action_always_add_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (!showQueueDialog)
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    else
                                        MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = context.getString(R.string.queue_action_always_add_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (!showQueueDialog)
                                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                    else
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            if (!showQueueDialog) {
                                Icon(
                                    imageVector = RhythmIcons.CheckCircle,
                                    contentDescription = stringResource(R.string.streaming_selected),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun SelectionResumeThresholdDialog(
    title: String,
    description: String,
    initialValue: Long,
    onDismiss: () -> Unit,
    onSave: (Long) -> Unit
) {
    var enabled by rememberSaveable { mutableStateOf(initialValue >= 0) }
    var seconds by rememberSaveable { mutableStateOf(initialValue.coerceAtLeast(0).toString()) }
    val value = seconds.toLongOrNull()
    val valid = value != null && value in 0..SongSelectionResumePolicy.MAX_SECONDS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(description)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enabled, onCheckedChange = { enabled = it })
                    Text(stringResource(R.string.selection_resume_threshold_enabled))
                }
                OutlinedTextField(
                    value = seconds,
                    onValueChange = { seconds = it },
                    label = { Text(stringResource(R.string.selection_resume_seconds)) },
                    supportingText = { Text(stringResource(R.string.selection_resume_seconds_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    enabled = enabled,
                    isError = enabled && !valid
                )
            }
        },
        confirmButton = {
            TextButton(enabled = !enabled || valid, onClick = { onSave(if (enabled) value!! else -1L) }) {
                Text(stringResource(R.string.ui_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_cancel)) } }
    )
}
