/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service

import android.app.SearchManager
import android.provider.MediaStore
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.features.streaming.di.StreamingMusicModule
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentFilter
import android.content.BroadcastReceiver
import android.os.PowerManager
import chromahub.rhythm.app.features.musicassistant.MusicAssistantPlayer
import android.content.Context
import android.widget.Toast
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.audiofx.AudioEffect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.common.Player
import androidx.media3.common.ForwardingPlayer
import chromahub.rhythm.app.shared.data.model.TransitionSettings
import chromahub.rhythm.app.shared.data.model.TransitionMode
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import chromahub.rhythm.app.activities.isVoiceCommandTask
import chromahub.rhythm.app.activities.MainActivity
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.BluetoothLyricsTextMode
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.infrastructure.service.player.RhythmPlayerEngine
import chromahub.rhythm.app.infrastructure.service.player.TransitionController
import chromahub.rhythm.app.infrastructure.service.player.replaygain.ReplayGainCache
import chromahub.rhythm.app.infrastructure.service.player.MissingLocalMediaClassifier
import chromahub.rhythm.app.infrastructure.service.util.RhythmBitmapLoader
import chromahub.rhythm.app.infrastructure.widget.WidgetUpdater
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import chromahub.rhythm.app.util.DeviceResumePolicy
import chromahub.rhythm.app.util.restorePlaybackOccurrences
import com.google.common.util.concurrent.SettableFuture
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes as ExoAudioAttributes
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import chromahub.rhythm.app.util.BluetoothMetadataRateLimiter
import chromahub.rhythm.app.util.BluetoothLyricsAutoPlan
import chromahub.rhythm.app.util.BluetoothLyricsFormatter
import chromahub.rhythm.app.util.BluetoothLyricsProfile
import chromahub.rhythm.app.util.BluetoothLyricsWordTiming
import chromahub.rhythm.app.util.shouldUseForwardingBluetoothMetadata
import chromahub.rhythm.app.util.GsonUtils
import chromahub.rhythm.app.util.LyricsRomanizationPolicy
import chromahub.rhythm.app.util.LyricsTranslationPolicy
import chromahub.rhythm.app.util.ServiceStartPolicy
import chromahub.rhythm.app.util.ForegroundPromotionState
import chromahub.rhythm.app.util.hasUsableTimedRomanization
import chromahub.rhythm.app.util.hasUsableTimedTranslation
import chromahub.rhythm.app.shared.data.model.Playlist
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.shared.presentation.screens.settings.rhythmGuardFormatDurationFromMinutes
import chromahub.rhythm.app.activities.RhythmGuardTimeoutActivity
import androidx.core.net.toUri

@OptIn(UnstableApi::class)
class MediaPlaybackService : MediaLibraryService(), Player.Listener {
    private var mediaSession: MediaLibrarySession? = null
    private lateinit var player: Player
    private var musicAssistantPlayer: MusicAssistantPlayer? = null
    private lateinit var customCommands: List<CommandButton>

    private var controller: MediaController? = null
    private val foregroundPromotion = ForegroundPromotionState()
    
    // Service-scoped coroutine scope for background operations
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    
    // Track current custom layout state to avoid unnecessary updates
    private var lastShuffleState: Boolean? = null
    private var lastRepeatMode: Int? = null
    private var lastFavoriteState: Boolean? = null
    private var lastWidgetSnapshotKey: String? = null
    private var lastHandledPlayerTransitionMediaId: String? = null
    private var lastHandledPlayerEntryToken: String? = null
    private var lastHandledControllerTransitionMediaId: String? = null
    private var lastHandledControllerEntryToken: String? = null
    
    // Debounce custom layout updates to prevent flickering
    private var updateLayoutJob: Job? = null
    
    // Rhythm player engine (dual-player crossfade) and transition controller
    private lateinit var rhythmPlayerEngine: RhythmPlayerEngine
    private lateinit var transitionController: TransitionController
    
    // Sleep Timer functionality
    private var sleepTimerJob: Job? = null
    private var sleepTimerDurationMs: Long = 0L
    private var sleepTimerStartTime: Long = 0L
    private var fadeOutEnabled: Boolean = true
    private var pauseOnlyEnabled: Boolean = false
    private var lastVolumeExtendTimeMs: Long = 0L
    private var pausedByZeroVolume: Boolean = false
    
    // Audio effects (for equalizer integration)
    private var equalizer: android.media.audiofx.Equalizer? = null
    
    // Rhythm audio processors (replaced Android BassBoost and Spatializer for better quality)
    private var rhythmBassBoostProcessor: chromahub.rhythm.app.infrastructure.audio.RhythmBassBoostProcessor? = null
    private var rhythmSpatializationProcessor: chromahub.rhythm.app.infrastructure.audio.RhythmSpatializationProcessor? = null
    private var rhythmMonoAudioProcessor: chromahub.rhythm.app.infrastructure.audio.RhythmMonoAudioProcessor? = null
    
    private var virtualizerStrength: Short = 0 // Store strength for virtualizer
    private var isInitializingAudioEffects: Boolean = false // Prevent concurrent initialization
    private var audioEffectsInitialized: Boolean = false // Track if effects have been successfully initialized
    private var isBassBoostAvailable: Boolean = true // Rhythm bass boost is always available
    private val audioEffectsInitMutex = Mutex()
    private var audioEffectsInitJob: Job? = null
    private var equalizerVolumeTransitionJob: Job? = null
    private var equalizerVolumeRestoreTarget: Float? = null

    // Only the current transition may restore player.volume.
    private var equalizerVolumeTransitionGeneration = 0L
    @Volatile
    private var pendingAudioEffectsSessionId: Int = 0
    @Volatile
    private var currentAudioEffectsSessionId: Int = 0
    private var externalAudioEffectSessionId: Int = 0
    @Volatile
    private var pendingEqualizerLevels: FloatArray? = null
    
    // Player listener reference for proper cleanup
    private var playerListener: Player.Listener? = null
    
    // BroadcastReceiver to listen for favorite changes from ViewModel
    private val favoriteChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "chromahub.rhythm.app.action.FAVORITE_CHANGED" -> {
                    Log.d(TAG, "Received favorite change notification from ViewModel")
                    // Update notification custom layout
                    scheduleCustomLayoutUpdate(250) // Longer delay for external changes
                    // Also update widget
                    updateWidgetFromMediaItem(player.currentMediaItem)
                }
            }
        }
    }

    private var wasPlayingBeforeTimeout = false

    private val volumeChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "android.media.VOLUME_CHANGED_ACTION") {
                val streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                if (streamType == AudioManager.STREAM_MUSIC) {
                    checkAndClampVolumeForRhythmGuard()
                    checkAndPauseOnZeroSystemVolume()
                    extendSleepTimer()
                }
            }
        }
    }

    private var btInfo: chromahub.rhythm.app.util.BtCodecInfo? = null
    private var btProxy: chromahub.rhythm.app.util.BtCodecInfo.Companion.Proxy? = null
    private var audioOutputDeviceCallback: android.media.AudioDeviceCallback? = null
    private var rootDiagnosticsJob: Job? = null
    private var lastRootDiagnosticsAtMs: Long = 0L
    private val rootDiagnosticsCooldownMs: Long = 1_500L

    var currentLyricTexts: List<String> = emptyList()
    var currentLyricTranslations: List<String> = emptyList()
    var currentLyricRomanizations: List<String> = emptyList()
    var currentLyricTimestamps: LongArray = longArrayOf()
    var currentPlainLyricsLines: List<String> = emptyList()
    private var currentSyncedLyricsRaw: String? = null
    private var currentWordByWordLyrics: String? = null
    var currentLyricIndex: Int = -1
    @Volatile private var currentLyricsSongId: String? = null
    private var currentLyricsSource: String? = null
    @Volatile private var isApplyingOwnedMetadataReplacement = false

    private fun getProcessedLyricTexts(): List<String> {
        val showTranslation = appSettings.showLyricsTranslation.value
        val showRomanization = appSettings.showLyricsRomanization.value
        
        return currentLyricTexts.mapIndexed { index, text ->
            val translation = currentLyricTranslations.getOrNull(index)
            val romanization = currentLyricRomanizations.getOrNull(index)
            
            val displayTranslation = chromahub.rhythm.app.util.LyricsTranslationPolicy
                .selectLine(text, translation)

            buildString {
                append(text)
                if (showTranslation && displayTranslation != null) {
                    append("\n")
                    append(displayTranslation)
                }
                if (showRomanization && !romanization.isNullOrBlank()) {
                    append("\n")
                    append(romanization)
                }
            }
        }
    }

    private fun clearLyricsState() {
        currentLyricTexts = emptyList()
        currentLyricTranslations = emptyList()
        currentLyricRomanizations = emptyList()
        currentLyricTimestamps = longArrayOf()
        currentPlainLyricsLines = emptyList()
        currentSyncedLyricsRaw = null
        currentWordByWordLyrics = null
        clearAutoLyricPlan()
        currentLyricIndex = -1
        currentLyricsSongId = null
        currentLyricsSource = null
        serviceBtCanonicalSong = null
        serviceLyricsLoadedSongId = null
        serviceRomanizationLoadedSongId = null
        serviceRomanizationAttemptCount = 0
        serviceRomanizationNextRetryAtMs = 0L
        serviceTranslationLoadedSongId = null
        serviceTranslationAttemptCount = 0
        serviceTranslationNextRetryAtMs = 0L
        serviceLyricsLoadJob?.cancel()
        chromahub.rhythm.app.infrastructure.widget.glance.GlanceWidgetUpdater.updateLyrics(this, emptyList(), -1)
    }

    private fun resetLyricsForTrackTransition() {
        clearLyricsState()
        if (::player.isInitialized) {
            (player as? RhythmForwardingPlayer)?.clearLyricMetadata()
        }
        lastServiceBtLyricLine = null
        lastServiceBtLyricSongId = null
        lastServiceBtAppliedSongId = null
        bluetoothMetadataRateLimiter.reset()
    }

    private fun snapAndCancelCrossfade() {
        if (::rhythmPlayerEngine.isInitialized && rhythmPlayerEngine.isTransitionRunning()) {
            rhythmPlayerEngine.snapCompleteTransition()
        }
        if (::transitionController.isInitialized) {
            transitionController.cancelPendingTransition()
        }
    }

    /** Restores canonical title/artist/album so BT lyric text never leaks into archived or preloaded queue items. */
    private fun canonicalizeMediaItem(item: MediaItem): MediaItem {
        val extras = item.mediaMetadata.extras
        val canonicalSong = serviceBtCanonicalSong?.takeIf { it.id == item.mediaId }
        val canonicalTitle = extras?.getString(METADATA_EXTRA_ORIGINAL_TITLE)?.takeIf { it.isNotBlank() }
            ?: canonicalSong?.title?.takeIf { it.isNotBlank() }
        val canonicalArtist = extras?.getString(METADATA_EXTRA_ORIGINAL_ARTIST)?.takeIf { it.isNotBlank() }
            ?: canonicalSong?.artist?.takeIf { it.isNotBlank() }
        val canonicalAlbum = extras?.getString(METADATA_EXTRA_ORIGINAL_ALBUM)?.takeIf { it.isNotBlank() }
            ?: canonicalSong?.album?.takeIf { it.isNotBlank() }
        if (canonicalTitle == null && canonicalArtist == null && canonicalAlbum == null) return item
        val currentMd = item.mediaMetadata
        if ((canonicalTitle == null || currentMd.title?.toString() == canonicalTitle) &&
            (canonicalArtist == null || currentMd.artist?.toString() == canonicalArtist) &&
            (canonicalAlbum == null || currentMd.albumTitle?.toString() == canonicalAlbum)
        ) {
            return item
        }
        val builder = currentMd.buildUpon()
        if (canonicalTitle != null) builder.setTitle(canonicalTitle)
        if (canonicalArtist != null) builder.setArtist(canonicalArtist)
        if (canonicalAlbum != null) builder.setAlbumTitle(canonicalAlbum)
        return item.buildUpon().setMediaMetadata(builder.build()).build()
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED" &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ) {
                val codecStatus = intent.getParcelableExtra(
                    "android.bluetooth.extra.CODEC_STATUS",
                    android.bluetooth.BluetoothCodecStatus::class.java
                )
                val deviceName = resolveActiveBtDeviceName()
                val newBtInfo = chromahub.rhythm.app.util.BtCodecInfo.fromCodecStatus(codecStatus, deviceName)
                if (newBtInfo != null && newBtInfo != btInfo) {
                    btInfo = newBtInfo
                    chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateBtCodec(newBtInfo)
                    Log.d(TAG, "New Bluetooth codec config: $btInfo")
                    if (newBtInfo.codec != null && appSettings.codecMonitoringEnabled.value && appSettings.showCodecNotifications.value) {
                        showCodecNotification(newBtInfo)
                    }
                }
                refreshAudioOutputDiagnostics()
            } else if (action == "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED" ||
                action == "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED" ||
                action == "android.bluetooth.action.LE_AUDIO_ACTIVE_DEVICE_CHANGED"
            ) {
                btProxy?.refresh()
                refreshAudioOutputDiagnostics()
            }
        }
    }

    private fun resolveActiveBtDeviceName(): String? = try {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        chromahub.rhythm.app.util.AudioCapabilitiesMonitor.activeBluetoothOutputDevice(am, this)?.name
    } catch (_: Throwable) {
        null
    }

    private fun refreshAudioOutputDiagnostics(forceRoot: Boolean = false) {
        try {
            val preferUsb = ::appSettings.isInitialized && appSettings.audioRoutingMode.value == "app"
            val route = chromahub.rhythm.app.infrastructure.audio.AudioOutputDiagnosticsCollector
                .readRouteSnapshot(this, preferUsb)
            chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateRoute(route)

            if (route.isBluetoothA2dp) {
                btProxy?.refresh()
            } else {
                btInfo = null
                chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateBtCodec(null)
            }

            val currentTrack = chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.snapshot.value.track
            val (supported, directMode, probedFormat) =
                chromahub.rhythm.app.infrastructure.audio.AudioOutputDiagnosticsCollector.probeOffloadSupport(
                    context = this,
                    formatMime = currentTrack.formatMime,
                    sampleRateHz = currentTrack.sampleRateHz,
                    channelCount = currentTrack.channelCount
                )
            chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.update { snapshot ->
                snapshot.copy(
                    offload = snapshot.offload.copy(
                        routeSupportsOffload = supported,
                        directPlaybackMode = directMode,
                        probedFormatLabel = probedFormat
                    )
                )
            }

            val systemEffects = chromahub.rhythm.app.infrastructure.audio.AudioOutputDiagnosticsCollector
                .querySystemEffectLabels()
            val installedDspApps = chromahub.rhythm.app.infrastructure.audio.AudioOutputDiagnosticsCollector
                .findInstalledDspApps(this)
            chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateDsp { dsp ->
                dsp.copy(
                    platformEqualizerAttached = equalizer != null,
                    externalEffectSessionSent = externalAudioEffectSessionId,
                    systemEffectDescriptors = systemEffects,
                    installedDspApps = installedDspApps
                )
            }

            refreshRootAudioDiagnostics(force = forceRoot)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to refresh audio output diagnostics", e)
        }
    }

    private fun refreshRootAudioDiagnostics(force: Boolean = false) {
        if (!::appSettings.isInitialized || !appSettings.rootAudioEcosystemEnabled.value) {
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && (rootDiagnosticsJob?.isActive == true ||
                (lastRootDiagnosticsAtMs > 0L && now - lastRootDiagnosticsAtMs < rootDiagnosticsCooldownMs))
        ) {
            return
        }
        if (force) {
            rootDiagnosticsJob?.cancel()
        }
        lastRootDiagnosticsAtMs = now
        val route = chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.snapshot.value.route
        val btName = resolveActiveBtDeviceName()
        rootDiagnosticsJob = serviceScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                chromahub.rhythm.app.infrastructure.audio.RootAudioDiagnostics.collect(route, btName)
            }
            if (!appSettings.rootAudioEcosystemEnabled.value) {
                chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateRootStatus(
                    chromahub.rhythm.app.infrastructure.audio.RootAudioSnapshot()
                )
                return@launch
            }
            chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateRootStatus(result)
        }
    }

    private fun showCodecNotification(info: chromahub.rhythm.app.util.BtCodecInfo) {
        val codecName = info.codec ?: "Unknown"
        val sampleRate = info.sampleRateHz?.let { "$it Hz" } ?: "Unknown Rate"
        val bits = info.bitsPerSample?.let { "$it bits" } ?: ""
        val quality = info.quality?.let { " ($it)" } ?: ""
        val message = "Bluetooth Codec: $codecName, $sampleRate, $bits$quality"
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    /**
     * When "Pause on Zero Volume" is enabled and system-volume mode is active,
     * pause playback as soon as the system music stream reaches 0.
     * Also broadcasts ACTION_ZERO_VOLUME_PAUSE so the UI can show the dialog
     * regardless of whether MaterialPlayerScreen is currently in composition.
     */
    private fun checkAndPauseOnZeroSystemVolume() {
        try {
            if (!::appSettings.isInitialized) return
            if (!appSettings.useSystemVolume.value) return
            if (!appSettings.stopPlaybackOnZeroVolume.value) return

            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

            // Auto-resume when system volume rises above 0 after a zero-volume pause
            if (current > 0 && pausedByZeroVolume && !player.isPlaying) {
                Log.d(TAG, "System volume rose above 0 — resuming from zero-volume pause")
                pausedByZeroVolume = false
                player.play()
                val broadcastIntent = Intent(ACTION_ZERO_VOLUME_RESUME).apply {
                    `package` = packageName
                }
                sendBroadcast(broadcastIntent)
                return
            }

            if (current == 0 && player.isPlaying) {
                Log.d(TAG, "System volume hit 0 while playing — pausing (pause-on-zero active)")
                pausedByZeroVolume = true
                player.pause()
                val broadcastIntent = Intent(ACTION_ZERO_VOLUME_PAUSE).apply {
                    `package` = packageName
                }
                sendBroadcast(broadcastIntent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in checkAndPauseOnZeroSystemVolume", e)
        }
    }

    private fun checkAndClampVolumeForRhythmGuard() {
        try {
            if (!::appSettings.isInitialized) return
            val mode = appSettings.rhythmGuardMode.value
            if (mode == AppSettings.RHYTHM_GUARD_MODE_AUTO) {
                val age = appSettings.rhythmGuardAge.value
                val policy = appSettings.getRhythmGuardPolicy(age)
                val activeThreshold = policy.maxVolumeThreshold
                
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                val isSpeaker = isSpeakerOutputActive(audioManager)
                val applyVolumeLimitOnSpeaker = appSettings.rhythmGuardApplyVolumeLimitOnSpeaker.value
                val shouldApply = applyVolumeLimitOnSpeaker || !isSpeaker
                
                if (shouldApply) {
                    val currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val currentVolumeFraction = if (maxVolume > 0) currentVolume.toFloat() / maxVolume.toFloat() else 0f
                    
                    val volumeOvershoot = currentVolumeFraction - activeThreshold
                    if (volumeOvershoot > 0.01f) {
                        val targetVolume = Math.round(activeThreshold * maxVolume).coerceIn(0, maxVolume)
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
                        Log.d(TAG, "Rhythm Guard Auto: clamped system volume from $currentVolumeFraction to $activeThreshold")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error clamping volume in background", e)
        }
    }

    private fun isSpeakerOutputActive(audioManager: AudioManager): Boolean {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } &&
                !devices.any {
                    (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                     it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                     it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                     it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                     it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                     it.type == AudioDeviceInfo.TYPE_USB_HEADSET) &&
                    it.isSink
                }
    }

    private fun showRhythmGuardAlertNotification(title: String, text: String, riskLevel: String) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureRhythmGuardNotificationChannels(notificationManager)

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_player", true)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            8101,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val priority = when (riskLevel) {
            "SEVERE", "HIGH" -> NotificationCompat.PRIORITY_HIGH
            "MODERATE" -> NotificationCompat.PRIORITY_DEFAULT
            else -> NotificationCompat.PRIORITY_LOW
        }

        val notification = NotificationCompat.Builder(this, "rhythm_guard_alerts")
            .setSmallIcon(chromahub.rhythm.app.R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(priority)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()

        notificationManager.notify(1301, notification)
    }

    private fun showRhythmGuardTimerNotification(title: String, text: String, remainingSeconds: Long, totalSeconds: Long) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureRhythmGuardNotificationChannels(notificationManager)

        val safeTotal = totalSeconds.coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val safeRemaining = remainingSeconds.coerceIn(0L, safeTotal.toLong()).toInt()
        val completed = (safeTotal - safeRemaining).coerceIn(0, safeTotal)

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_player", true)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            8102,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, "rhythm_guard_timers")
            .setSmallIcon(chromahub.rhythm.app.R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "$text\n${getString(chromahub.rhythm.app.R.string.settings_rhythm_guard_notification_tap_open)}"
                )
            )
            .setProgress(safeTotal, completed, false)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .build()

        notificationManager.notify(1302, notification)
    }

    private fun ensureRhythmGuardNotificationChannels(notificationManager: NotificationManager) {

        val alertChannel = NotificationChannel(
            "rhythm_guard_alerts",
            getString(chromahub.rhythm.app.R.string.service_rhythm_guard_alerts),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(chromahub.rhythm.app.R.string.service_rhythm_guard_alerts_desc)
            enableVibration(true)
        }

        val timerChannel = NotificationChannel(
            "rhythm_guard_timers",
            getString(chromahub.rhythm.app.R.string.service_rhythm_guard_timers),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(chromahub.rhythm.app.R.string.service_rhythm_guard_timers_desc)
            enableVibration(false)
            setShowBadge(false)
        }

        notificationManager.createNotificationChannel(alertChannel)
        notificationManager.createNotificationChannel(timerChannel)
    }

    private fun cancelRhythmGuardTimerNotification() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(1302)
    }

    private fun cancelRhythmGuardAlertNotification() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(1301)
    }


    private val repeatCommand: CommandButton
        get() = when (val mode = controller?.repeatMode ?: Player.REPEAT_MODE_OFF) {
            Player.REPEAT_MODE_OFF -> customCommands[2]
            Player.REPEAT_MODE_ALL -> customCommands[3]
            Player.REPEAT_MODE_ONE -> customCommands[4]
            else -> customCommands[2] // Fallback to REPEAT_MODE_OFF command
        }

    private val shuffleCommand: CommandButton
        get() = if (controller?.shuffleModeEnabled == true) {
            customCommands[1]
        } else {
            customCommands[0]
        }

    private fun getCurrentFavoriteCommand(): CommandButton {
        return if (isCurrentSongFavorite()) {
            customCommands[6] // Remove from favorites (filled heart)
        } else {
            customCommands[5] // Add to favorites (heart outline)
        }
    }

    // Track external files that have been played
    private val externalUriCache = ConcurrentHashMap<String, MediaItem>()

    // Settings manager
    private lateinit var appSettings: AppSettings
    
    // Status broadcaster for Tasker, KWGT, and other automation apps
    private lateinit var statusBroadcaster: chromahub.rhythm.app.utils.StatusBroadcaster
    
    // SharedPreferences keys
    companion object {
        var instanceForWidgetAndLyricsOnly: MediaPlaybackService? = null
        private const val TAG = "MediaPlaybackService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "RhythmMediaPlayback"
        private const val SLEEP_TIMER_NOTIFICATION_ID = 1002
        private const val SLEEP_TIMER_CHANNEL_ID = "RhythmSleepTimer"
        private const val EQ_TOGGLE_DUCK_FACTOR = 0.12f
        private const val EQ_TOGGLE_SETTLE_DELAY_MS = 45L
        private const val EQ_TOGGLE_RAMP_STEPS = 6
        private const val EQ_TOGGLE_RAMP_STEP_DELAY_MS = 22L
        private const val LIBRARY_RADIO_BATCH_SIZE = 20
        private const val LIBRARY_RANDOM_BATCH_SIZE = 50

        private const val PREF_NAME = "rhythm_preferences"
        private const val PREF_GAPLESS_PLAYBACK = "gapless_playback"
        private const val PREF_CROSSFADE = "crossfade"
        private const val PREF_CROSSFADE_DURATION = "crossfade_duration"
        private const val PREF_AUDIO_NORMALIZATION = "audio_normalization"
        private const val PREF_REPLAY_GAIN = "replay_gain"
        
        // Intent action for updating settings
        const val ACTION_UPDATE_SETTINGS = "chromahub.rhythm.app.action.UPDATE_SETTINGS"
        
        // Intent action for playing external files
        const val ACTION_PLAY_EXTERNAL_FILE = "chromahub.rhythm.app.action.PLAY_EXTERNAL_FILE"
        
        // Intent action for initializing the service
        const val ACTION_INIT_SERVICE = "chromahub.rhythm.app.action.INIT_SERVICE"
        
        // Intent actions for sleep timer
        const val ACTION_START_SLEEP_TIMER = "chromahub.rhythm.app.action.START_SLEEP_TIMER"
        const val ACTION_STOP_SLEEP_TIMER = "chromahub.rhythm.app.action.STOP_SLEEP_TIMER"
        const val ACTION_EXTEND_SLEEP_TIMER = "chromahub.rhythm.app.action.EXTEND_SLEEP_TIMER"
        
        // Intent actions for equalizer
        const val ACTION_SET_EQUALIZER_ENABLED = "chromahub.rhythm.app.action.SET_EQUALIZER_ENABLED"
        const val ACTION_SET_EQUALIZER_BAND = "chromahub.rhythm.app.action.SET_EQUALIZER_BAND"
        const val ACTION_SET_BASS_BOOST = "chromahub.rhythm.app.action.SET_BASS_BOOST"
        const val ACTION_SET_VIRTUALIZER = "chromahub.rhythm.app.action.SET_VIRTUALIZER"
        const val ACTION_SET_MONO_AUDIO = "chromahub.rhythm.app.action.SET_MONO_AUDIO"
        const val ACTION_APPLY_EQUALIZER_PRESET = "chromahub.rhythm.app.action.APPLY_EQUALIZER_PRESET"
        const val ACTION_GET_EQUALIZER_DIAGNOSTICS = "chromahub.rhythm.app.action.GET_EQUALIZER_DIAGNOSTICS"
        
        // Widget control actions
        const val ACTION_PLAY_PAUSE = "chromahub.rhythm.app.action.PLAY_PAUSE"
        const val ACTION_SKIP_NEXT = "chromahub.rhythm.app.action.SKIP_NEXT"
        const val ACTION_SKIP_PREVIOUS = "chromahub.rhythm.app.action.SKIP_PREVIOUS"
        const val ACTION_TOGGLE_FAVORITE = "chromahub.rhythm.app.action.TOGGLE_FAVORITE"
        const val ACTION_TOGGLE_SHUFFLE = "chromahub.rhythm.app.action.TOGGLE_SHUFFLE"
        const val ACTION_TOGGLE_REPEAT = "chromahub.rhythm.app.action.TOGGLE_REPEAT"
        
        // Broadcast actions for status updates
        const val BROADCAST_SLEEP_TIMER_STATUS = "chromahub.rhythm.app.broadcast.SLEEP_TIMER_STATUS"
        const val EXTRA_TIMER_ACTIVE = "timer_active"
        const val EXTRA_REMAINING_TIME = "remaining_time"
        const val EXTRA_TOTAL_TIME = "total_time"

        // Broadcast actions for shuffle updates
        const val ACTION_SHUFFLE_STATE_CHANGED = "chromahub.rhythm.app.action.SHUFFLE_STATE_CHANGED"
        const val EXTRA_SHUFFLE_ENABLED = "shuffle_enabled"
        
        // Audio session ID
        const val ACTION_GET_AUDIO_SESSION_ID = "chromahub.rhythm.app.action.GET_AUDIO_SESSION_ID"
        const val BROADCAST_AUDIO_SESSION_ID = "chromahub.rhythm.app.broadcast.AUDIO_SESSION_ID"
        const val EXTRA_AUDIO_SESSION_ID = "audio_session_id"
        
        // Mute/Unmute actions (Media3 1.9.0 feature)
        const val ACTION_MUTE = "chromahub.rhythm.app.action.MUTE"
        const val ACTION_UNMUTE = "chromahub.rhythm.app.action.UNMUTE"
        const val ACTION_TOGGLE_MUTE = "chromahub.rhythm.app.action.TOGGLE_MUTE"

        const val SESSION_COMMAND_BT_VIRTUAL_SKIP_NEXT =
            "chromahub.rhythm.app.command.BT_VIRTUAL_SKIP_NEXT"
        const val SESSION_COMMAND_BT_VIRTUAL_SKIP_PREVIOUS =
            "chromahub.rhythm.app.command.BT_VIRTUAL_SKIP_PREVIOUS"

        // Zero-volume pause/resume broadcasts — sent by service, received by UI to show/dismiss dialog
        const val ACTION_ZERO_VOLUME_PAUSE = "chromahub.rhythm.app.action.ZERO_VOLUME_PAUSE"
        const val ACTION_ZERO_VOLUME_RESUME = "chromahub.rhythm.app.action.ZERO_VOLUME_RESUME"

        // Playback custom commands
        const val REPEAT_MODE_ALL = "repeat_all"
        const val REPEAT_MODE_ONE = "repeat_one"
        const val REPEAT_MODE_OFF = "repeat_off"
        const val SHUFFLE_MODE_ON = "shuffle_on"
        const val SHUFFLE_MODE_OFF = "shuffle_off"
        const val FAVORITE_ON = "favorite_on"
        const val FAVORITE_OFF = "favorite_off"

        private const val METADATA_EXTRA_ORIGINAL_TITLE = "chromahub.rhythm.app.extra.original_title"
        private const val METADATA_EXTRA_ORIGINAL_ARTIST = "chromahub.rhythm.app.extra.original_artist"
        private const val METADATA_EXTRA_ORIGINAL_ALBUM = "chromahub.rhythm.app.extra.original_album"
    }

    override fun onCreate() {
        super.onCreate()
        instanceForWidgetAndLyricsOnly = this
        Log.d(TAG, "Service created")

        setMediaNotificationProvider(
            object : androidx.media3.session.DefaultMediaNotificationProvider(this) {
                override fun getNotificationContentTitle(metadata: MediaMetadata): CharSequence? =
                    resolveNotificationContentText(
                        metadata = metadata,
                        hideLyrics = shouldSuppressPhoneNotificationLyrics(),
                        originalTitleKey = METADATA_EXTRA_ORIGINAL_TITLE,
                        originalArtistKey = METADATA_EXTRA_ORIGINAL_ARTIST,
                    ).first

                override fun getNotificationContentText(metadata: MediaMetadata): CharSequence? =
                    resolveNotificationContentText(
                        metadata = metadata,
                        hideLyrics = shouldSuppressPhoneNotificationLyrics(),
                        originalTitleKey = METADATA_EXTRA_ORIGINAL_TITLE,
                        originalArtistKey = METADATA_EXTRA_ORIGINAL_ARTIST,
                    ).second
            }.apply {
                setSmallIcon(chromahub.rhythm.app.R.drawable.ic_notification)
            }
        )

        // Create notification channel first (required for Android 8.0+)
        createNotificationChannel()

        // Initialize settings manager (fast operation)
        appSettings = AppSettings.getInstance(applicationContext)
        
        // Initialize Rhythm audio processors early (before player creation)
        try {
            rhythmBassBoostProcessor = chromahub.rhythm.app.infrastructure.audio.RhythmBassBoostProcessor().apply {
                setEnabled(appSettings.bassBoostEnabled.value)
                setStrength(appSettings.bassBoostStrength.value.toShort())
            }
            rhythmSpatializationProcessor = chromahub.rhythm.app.infrastructure.audio.RhythmSpatializationProcessor().apply {
                setEnabled(appSettings.virtualizerEnabled.value)
                setStrength(appSettings.virtualizerStrength.value.toShort())
            }
            rhythmMonoAudioProcessor = chromahub.rhythm.app.infrastructure.audio.RhythmMonoAudioProcessor().apply {
                setEnabled(appSettings.monoAudioEnabled.value)
            }
            isBassBoostAvailable = true
            appSettings.setBassBoostAvailable(true)
            Log.d(TAG, "Rhythm audio processors initialized early with saved settings (mono=${appSettings.monoAudioEnabled.value}, bass=${appSettings.bassBoostEnabled.value}, spatial=${appSettings.virtualizerEnabled.value})")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize Rhythm processors", e)
            rhythmBassBoostProcessor = null
            rhythmSpatializationProcessor = null
            rhythmMonoAudioProcessor = null
            isBassBoostAvailable = false
            appSettings.setBassBoostAvailable(false)
        }
        
        // Initialize status broadcaster for Tasker/KWGT
        statusBroadcaster = chromahub.rhythm.app.utils.StatusBroadcaster(applicationContext)

        // Register BroadcastReceiver for favorite changes
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            favoriteChangeReceiver,
            IntentFilter("chromahub.rhythm.app.action.FAVORITE_CHANGED"),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val volumeFilter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            volumeChangeReceiver,
            volumeFilter,
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED
        )

        try {
            val btFilter = IntentFilter().apply {
                addAction("android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED")
                addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED")
                addAction("android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED")
                addAction("android.bluetooth.action.LE_AUDIO_ACTIVE_DEVICE_CHANGED")
            }
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                btReceiver,
                btFilter,
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )

            btProxy = chromahub.rhythm.app.util.BtCodecInfo.getCodec(this) { info ->
                if (info != null) {
                    btInfo = info
                    chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateBtCodec(info)
                    Log.d(TAG, "Bluetooth codec config: $btInfo")
                }
            }
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val deviceCallback = object : android.media.AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out android.media.AudioDeviceInfo>?) {
                    refreshAudioOutputDiagnostics()
                }
                override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>?) {
                    refreshAudioOutputDiagnostics()
                }
            }
            am?.registerAudioDeviceCallback(deviceCallback, android.os.Handler(android.os.Looper.getMainLooper()))
            audioOutputDeviceCallback = deviceCallback
            chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.setRefreshHandler {
                refreshAudioOutputDiagnostics(forceRoot = true)
            }
            serviceScope.launch {
                appSettings.rootAudioEcosystemEnabled.collect { enabled ->
                    if (enabled) {
                        refreshRootAudioDiagnostics(force = true)
                    } else {
                        rootDiagnosticsJob?.cancel()
                        rootDiagnosticsJob = null
                        chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateRootStatus(
                            chromahub.rhythm.app.infrastructure.audio.RootAudioSnapshot()
                        )
                    }
                }
            }
            refreshAudioOutputDiagnostics()
        } catch (e: Exception) {
            Log.e(TAG, "Error setting up Bluetooth codec monitoring", e)
        }

        try {
            // Initialize core components on main thread (required for media service)
            initializePlayer()
            createCustomCommands()

            // Create the media session (required synchronously)
            mediaSession = createMediaSession()
            observeDeviceResume()
            observeMediaLyricsPower()

            // Initialize controller asynchronously to avoid blocking
            createController()

            // Rhythm Guard background check loop (every 10 seconds)
            serviceScope.launch {
                val statsRepository = PlaybackStatsRepository.getInstance(applicationContext)
                while (isActive) {
                    try {
                        // Checkpoint actual listening for process-death recovery. Writes are
                        // throttled; a pause always persists its exact timestamp immediately.
                        if (player.isPlaying) appSettings.recordSelectionPlaybackActivity(true)
                        val mode = appSettings.rhythmGuardMode.value
                        if (mode != AppSettings.RHYTHM_GUARD_MODE_OFF) {
                            val now = System.currentTimeMillis()
                            val timeoutUntil = appSettings.rhythmGuardTimeoutUntilMs.value
                            val cooldownUntil = appSettings.rhythmGuardTimeoutCooldownUntilMs.value
                            if (timeoutUntil > 0L && now >= timeoutUntil && cooldownUntil <= 0L) {
                                val cooldownMinutes = appSettings.rhythmGuardPostTimeoutCooldownMinutes.value.coerceIn(1, 60)
                                val cooldownUntilMs = now + cooldownMinutes.toLong() * 60_000L
                                
                                val dbDurationMs = runCatching { statsRepository.todayDurationMs() }.getOrDefault(0L)
                                val currentPositionMs = player.currentPosition
                                val totalMs = dbDurationMs + currentPositionMs
                                val currentMinutes = (totalMs / 60000L).toInt().coerceAtLeast(0)
                                
                                appSettings.setRhythmGuardTimeoutCooldownWithLimit(cooldownUntilMs, currentMinutes + 15)
                                appSettings.clearRhythmGuardListeningTimeout()
                                cancelRhythmGuardTimerNotification()
                                if (wasPlayingBeforeTimeout) {
                                    wasPlayingBeforeTimeout = false
                                    withContext(Dispatchers.Main) {
                                        player.play()
                                    }
                                }
                            } else if (now < timeoutUntil) {
                                // Timeout is active, ensure playback is paused
                                if (player.isPlaying) {
                                    wasPlayingBeforeTimeout = true
                                    withContext(Dispatchers.Main) {
                                        player.pause()
                                    }
                                }
                            } else if (now < cooldownUntil) {
                                // Cooldown is active, do not trigger a new timeout
                            } else {
                                if (cooldownUntil > 0L) {
                                    appSettings.clearRhythmGuardTimeoutCooldown()
                                }
                                if (player.isPlaying) {
                                    // Check active daily exposure limit
                                    val age = appSettings.rhythmGuardAge.value
                                    val policy = appSettings.getRhythmGuardPolicy(age)
                                    val alertThresholdMinutes = appSettings.rhythmGuardAlertThresholdMinutes.value
                                    val effectiveLimitMinutes = if (mode == AppSettings.RHYTHM_GUARD_MODE_AUTO) {
                                        policy.recommendedDailyMinutes
                                    } else if (alertThresholdMinutes > 0) {
                                        alertThresholdMinutes
                                    } else {
                                        policy.recommendedDailyMinutes
                                    }

                                    val dbDurationMs = runCatching { statsRepository.todayDurationMs() }.getOrDefault(0L)
                                    val currentPositionMs = player.currentPosition
                                    val totalMs = dbDurationMs + currentPositionMs
                                    val currentMinutes = (totalMs / 60000L).toInt().coerceAtLeast(0)

                                    // If listening minutes are below the daily limit (e.g., new day), reset the next allowed limit
                                    if (currentMinutes <= effectiveLimitMinutes) {
                                        if (appSettings.rhythmGuardNextAllowedLimitMinutes.value != 0) {
                                            appSettings.setRhythmGuardNextAllowedLimitMinutes(0)
                                        }
                                    }

                                    val nextAllowedLimit = appSettings.rhythmGuardNextAllowedLimitMinutes.value
                                    val activeLimit = if (nextAllowedLimit > effectiveLimitMinutes) {
                                        nextAllowedLimit
                                    } else {
                                        effectiveLimitMinutes
                                    }

                                    if (currentMinutes > activeLimit) {
                                        val breakResumeMinutes = appSettings.rhythmGuardBreakResumeMinutes.value.coerceIn(1, 180)
                                        val newTimeoutUntilMs = now + breakResumeMinutes * 60_000L
                                        val formattedToday = rhythmGuardFormatDurationFromMinutes(currentMinutes)
                                        val formattedLimit = rhythmGuardFormatDurationFromMinutes(effectiveLimitMinutes)
                                        val timeoutReason = getString(
                                            chromahub.rhythm.app.R.string.settings_rhythm_guard_timeout_reason_auto,
                                            formattedToday,
                                            formattedLimit
                                        )

                                        appSettings.setRhythmGuardListeningTimeout(
                                            untilEpochMs = newTimeoutUntilMs,
                                            reason = timeoutReason,
                                            startedAtEpochMs = now
                                        )

                                        if (appSettings.rhythmGuardAlertNotificationsEnabled.value) {
                                            showRhythmGuardAlertNotification(
                                                title = getString(chromahub.rhythm.app.R.string.settings_rhythm_guard_notification_alert_title),
                                                text = timeoutReason,
                                                riskLevel = "HIGH"
                                            )
                                        }

                                        if (appSettings.rhythmGuardTimerNotificationsEnabled.value) {
                                            showRhythmGuardTimerNotification(
                                                title = getString(chromahub.rhythm.app.R.string.settings_rhythm_guard_notification_timer_active_title),
                                                text = getString(
                                                    chromahub.rhythm.app.R.string.settings_rhythm_guard_notification_timer_active_text,
                                                    rhythmGuardFormatDurationFromMinutes(breakResumeMinutes)
                                                ),
                                                remainingSeconds = breakResumeMinutes.toLong() * 60L,
                                                totalSeconds = breakResumeMinutes.toLong() * 60L
                                            )
                                        }

                                        withContext(Dispatchers.Main) {
                                            val wasPlaying = player.isPlaying
                                            if (wasPlaying) {
                                                wasPlayingBeforeTimeout = true
                                                player.pause()
                                            }
                                            try {
                                                RhythmGuardTimeoutActivity.start(
                                                    context = applicationContext,
                                                    reason = timeoutReason,
                                                    timeoutUntilMs = newTimeoutUntilMs,
                                                    timeoutStartedAtMs = now
                                                )
                                            } catch (e: Exception) {
                                                Log.w(TAG, "Failed to start RhythmGuardTimeoutActivity from background", e)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in Rhythm Guard background loop", e)
                    }
                    delay(10000L)
                }
            }

            updateForegroundNotification(
                getString(chromahub.rhythm.app.R.string.service_rhythm_music),
                getString(chromahub.rhythm.app.R.string.service_ready)
            )

            Log.d(TAG, "Service initialized successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing service", e)
            updateForegroundNotification(
                getString(chromahub.rhythm.app.R.string.service_rhythm_music),
                getString(chromahub.rhythm.app.R.string.service_init_failed)
            )
        }
    }
    
    private fun createNotificationChannel() {
val channel = NotificationChannel(
                CHANNEL_ID,
                getString(chromahub.rhythm.app.R.string.media3_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
).apply {
                description = getString(chromahub.rhythm.app.R.string.media3_notification_channel_description)
                setShowBadge(false)
}

val sleepTimerChannel = NotificationChannel(
                SLEEP_TIMER_CHANNEL_ID,
                getString(chromahub.rhythm.app.R.string.notification_sleep_timer_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
).apply {
                description = getString(chromahub.rhythm.app.R.string.notification_sleep_timer_channel_desc)
                setShowBadge(false)
                enableVibration(false)
}
            
val notificationManager = getSystemService(NotificationManager::class.java)
notificationManager.createNotificationChannel(channel)
notificationManager.createNotificationChannel(sleepTimerChannel)
    }
    
    private fun startForegroundWithNotification(title: String = "Rhythm Music", content: String = "Rhythm is starting."): Boolean {
        notificationLyricGate.invalidatePostedNotification()
        val attempt = foregroundPromotion.beginAttempt()
        val notificationBuilder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(chromahub.rhythm.app.R.drawable.ic_notification)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        val notification = notificationBuilder.build()

        // CRITICAL: startForeground() MUST be called within 5 seconds when service is
        // started via startForegroundService(), or Android will ANR the app.
        // Even if an exception occurs, we must attempt the call.
        var foregroundStartSucceeded = false
        
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                super.startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                super.startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStartSucceeded = true
            foregroundPromotion.completeAttempt(attempt, succeeded = true)
            Log.d(TAG, "Started foreground service: $title - $content")
        } catch (e: Exception) {
            foregroundPromotion.completeAttempt(attempt, succeeded = false)
            Log.e(TAG, "startForeground() failed with exception: ${e.javaClass.simpleName}: ${e.message}", e)
            
            // Check if this is a background restriction issue
            val isForegroundRestricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e.javaClass.name.contains("ForegroundServiceStartNotAllowedException")
            
            if (isForegroundRestricted) {
                Log.w(TAG, "Foreground service start blocked by system (background restriction). Service will run with standard notification.")
                // In this case, we can't satisfy the startForegroundService() contract,
                // but we'll continue anyway and show a regular notification.
                // This is not ideal but better than crashing.
            } else {
                // For other exceptions, log them but try to continue
                Log.w(TAG, "Unexpected exception during startForeground(), will attempt notification fallback.", e)
            }
            
            // Attempt to show notification as fallback (will not satisfy startForegroundService contract)
            try {
                val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val reopen = PendingIntent.getActivity(this, 0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                notificationManager.notify(NOTIFICATION_ID, notificationBuilder
                    .setContentText(getString(chromahub.rhythm.app.R.string.service_init_failed))
                    .setContentIntent(reopen).build())
                Log.w(TAG, "Posted notification as fallback. Service may experience issues on some Android versions.")
            } catch (notifyError: Exception) {
                Log.e(TAG, "Failed to post fallback notification", notifyError)
            }
        }
        
        if (!foregroundStartSucceeded) {
            Log.w(TAG, "WARNING: startForeground() was not successfully called. This service may be terminated if it stays in background.")
        }
        return foregroundStartSucceeded
    }

    private fun updateForegroundNotification(title: String, content: String) {
        notificationLyricGate.invalidatePostedNotification()
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(chromahub.rhythm.app.R.drawable.ic_notification)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        notificationManager.notify(NOTIFICATION_ID, notification)
        Log.d(TAG, "Updated foreground notification: $title - $content")
    }
    
    private fun initializePlayer() {
        // Initialize RhythmPlayerEngine for crossfade support
        val audioRoutingMode = appSettings.audioRoutingMode.value
        Log.d(TAG, "Initializing player (routing: $audioRoutingMode)")
        rhythmPlayerEngine = RhythmPlayerEngine(
            this, 
            bassBoostProcessor = rhythmBassBoostProcessor,
            spatializationProcessor = rhythmSpatializationProcessor,
            monoProcessor = rhythmMonoAudioProcessor
        )
        rhythmPlayerEngine.initialize()
        applyUsbExclusiveRoutingPreference()
        
        // The master player is exposed to MediaSession and used everywhere
        player = wrapPlayer(rhythmPlayerEngine.masterPlayer)
        
        // Restore saved shuffle and repeat states on startup
        if (appSettings.shuffleModePersistence.value) {
            val savedShuffle = appSettings.savedShuffleState.value
            val useExoPlayerShuffle = appSettings.shuffleUsesExoplayer.value
            player.shuffleModeEnabled = savedShuffle
            Log.d(TAG, "Restored player shuffle mode: ${player.shuffleModeEnabled} (useExoPlayerShuffle=$useExoPlayerShuffle)")
        }
        if (appSettings.repeatModePersistence.value) {
            player.repeatMode = appSettings.savedRepeatMode.value
            Log.d(TAG, "Restored player repeat mode: ${player.repeatMode}")
        }
        
        // Register player swap listener for crossfade transitions
        rhythmPlayerEngine.addPlayerSwapListener { newPlayer ->
            if (musicAssistantPlayer != null) return@addPlayerSwapListener
            Log.d(TAG, "Player swapped during crossfade transition")
            val oldPlayer = player
            val wrappedNewPlayer = wrapPlayer(newPlayer)
            player = wrappedNewPlayer
            val incomingItem = newPlayer.currentMediaItem
            val incomingMediaId = incomingItem?.mediaId
            val incomingToken = incomingItem?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
            if (incomingMediaId != lastHandledPlayerTransitionMediaId) {
                resetLyricsForTrackTransition()
            } else {
                bluetoothMetadataRateLimiter.reset()
            }
            lastHandledPlayerTransitionMediaId = incomingMediaId
            lastHandledPlayerEntryToken = incomingToken
            // The incoming player selected its occurrence before this listener was
            // attached. Consume that request here; Previous must not reserve it again.
            consumePlayNextThrough(incomingItem)
            if (appSettings.useDefaultPlaybackSpeed.value) {
                appSettings.setPlaybackSpeed(appSettings.defaultPlaybackSpeed.value)
                rhythmPlayerEngine.applyPlaybackRate(appSettings.playbackRate.value)
            }
            
            // Move the service-level player listener to the new player
            playerListener?.let { listener ->
                oldPlayer.removeListener(listener)
                wrappedNewPlayer.addListener(listener)
            }
            
            // Update the MediaSession to use the new player
            mediaSession?.player = wrappedNewPlayer
            if (appSettings.queuePersistenceEnabled.value &&
                wrappedNewPlayer.currentMediaItemIndex != androidx.media3.common.C.INDEX_UNSET
            ) {
                persistServiceQueue()
                appSettings.setSavedPlaybackPosition(0L)
            }
            publishCanonicalSessionIdentity(incomingItem?.let(::convertMediaItemToSong))
            if (appSettings.broadcastStatusEnabled.value && incomingItem != null) {
                try {
                    convertMediaItemToSong(incomingItem)?.let { song ->
                        statusBroadcaster.broadcastNowPlaying(
                            song,
                            wrappedNewPlayer.isPlaying,
                            wrappedNewPlayer.currentPosition,
                            wrappedNewPlayer.mediaItemCount,
                            wrappedNewPlayer.currentMediaItemIndex,
                            bluetoothLyricsMode = appSettings.bluetoothLyricsEnabled.value
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error broadcasting status after crossfade swap", e)
                }
            }
            reconcileMediaDisplayLyricsLoop()
            maybeContinueWithDeviceLibrary()
            
            // Force custom layout update for the new player
            scheduleCustomLayoutUpdate(50)
            
            // Update widget with current song info
            updateWidgetFromMediaItem(incomingItem)
            
            // Reinitialize audio effects with new session ID if session changed
            val newSessionId = (newPlayer as? ExoPlayer)?.audioSessionId ?: 0
            if (newSessionId != 0 && (!audioEffectsInitialized || currentAudioEffectsSessionId != newSessionId)) {
                initializeAudioEffects()
            }
        }
            
        // Add listener to initialize audio effects when session ID is ready and handle errors
        // Store reference for proper cleanup in onDestroy
        playerListener = object : Player.Listener {
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                scheduleCollapseForBtLyrics()
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (!isMutatingBtVirtualQueue && !restoringSavedQueue && musicAssistantPlayer == null &&
                    events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) {
                    val snapshot = playbackQueueSnapshot()
                    val tokens = snapshot.items.map { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty() }
                    val remaining = remainingPlayNext(tokens, snapshot.currentIndex, pendingPlayNextTokens)
                    pendingPlayNextTokens.clear()
                    pendingPlayNextTokens.addAll(remaining)
                    persistServiceQueue()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                // Collapsed legacy queues need service-owned advancement.
                if (playbackState == Player.STATE_ENDED) {
                    handleBtVirtualPlaybackEnded()
                    maybeContinueWithDeviceLibrary()
                }
                if (playbackState == Player.STATE_READY) maybeContinueWithDeviceLibrary()
                if (playbackState == Player.STATE_READY && getPlayerAudioSessionId() != 0) {
                    val currentSessionId = getPlayerAudioSessionId()
                    val needsInit = !audioEffectsInitialized || currentAudioEffectsSessionId != currentSessionId
                    if (needsInit) {
                        val previouslyEnabled = getEqualizerEnabledSafe()
                        Log.d(TAG, "Player ready with new session ID $currentSessionId, initializing effects (EQ was: $previouslyEnabled)")
                    initializeAudioEffects()
                    
                        // Reload effects settings and re-apply processors after audio pipeline is ready
                    serviceScope.launch {
                            delay(200)
                        Log.d(TAG, "Force-reloading audio effects settings after player ready")
                        loadSavedAudioEffects()
                        
                        delay(100)
                        Log.d(TAG, "Re-applying Rhythm processor settings for cold boot fix")
                        
                        if (!isEffectBypassActive()) {
                            if (appSettings.bassBoostEnabled.value && rhythmBassBoostProcessor != null) {
                                rhythmBassBoostProcessor?.setEnabled(true)
                                rhythmBassBoostProcessor?.setStrength(appSettings.bassBoostStrength.value.toShort())
                                Log.d(TAG, "Cold boot: Re-applied bass boost - enabled=true, strength=${appSettings.bassBoostStrength.value}")
                            }
                            
                            if (appSettings.virtualizerEnabled.value && rhythmSpatializationProcessor != null) {
                                rhythmSpatializationProcessor?.setEnabled(true)
                                rhythmSpatializationProcessor?.setStrength(appSettings.virtualizerStrength.value.toShort())
                                Log.d(TAG, "Cold boot: Re-applied spatial audio - enabled=true, strength=${appSettings.virtualizerStrength.value}")
                            }

                            if (appSettings.monoAudioEnabled.value && rhythmMonoAudioProcessor != null) {
                                rhythmMonoAudioProcessor?.setEnabled(true)
                                Log.d(TAG, "Cold boot: Re-applied mono audio - enabled=true")
                            }
                        }
                    }
                    
                        // Verify equalizer state was preserved after reinitialization
                        if (appSettings.equalizerEnabled.value) {
                            val currentlyEnabled = getEqualizerEnabledSafe()
                            if (previouslyEnabled != currentlyEnabled) {
                                Log.w(TAG, "Equalizer state changed after reinitialization! Was: $previouslyEnabled, Now: $currentlyEnabled, Expected: true")
                                setEqualizerEnabled(true)
                            }
                        }
                    }
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                appSettings.recordSelectionPlaybackIntent(playWhenReady)
                Log.i("RhythmPlayback", "playWhenReady=$playWhenReady reason=$reason state=${player.playbackState}")
                if (playWhenReady) {
                    val now = System.currentTimeMillis()
                    if (appSettings.rhythmGuardTimeoutUntilMs.value > now) {
                        Log.d(TAG, "Blocking player start due to active Rhythm Guard timeout")
                        try {
                            // Force pause to prevent playback
                            player.pause()
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to pause player while enforcing Rhythm Guard", e)
                        }
                    }
                }
            }
            
            override fun onPlayerError(error: PlaybackException) {
                handlePlaybackError(error)
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                if (isMutatingBtVirtualQueue) return
                if (btVirtualQueueActive()) {
                    // The virtual queue owns repeat state while the legacy player has one item.
                    btVirtualOriginalRepeatMode = repeatMode
                }
                if (!restoringSavedQueue && appSettings.repeatModePersistence.value) {
                    appSettings.setSavedRepeatMode(repeatMode)
                }
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                if (btVirtualQueueActive() && !isMutatingBtVirtualQueue) {
                    // Shuffle has no effect on the temporary one-item player, but its
                    // user-selected value belongs to the original playlist snapshot.
                    btVirtualOriginalShuffleMode = shuffleModeEnabled
                }
            }
            
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                appSettings.recordSelectionPlaybackActivity(isPlaying)
                if (isPlaying) recordLibraryCyclePlayback()
                reconcileMediaDisplayLyricsLoop()
                publishCanonicalSessionIdentity(player.currentMediaItem?.let(::convertMediaItemToSong))
                // Broadcast status for Tasker/KWGT/automation apps
                if (appSettings.broadcastStatusEnabled.value) {
                    statusBroadcaster.broadcastPlaystateChanged(isPlaying, player.currentPosition)
                }

                // Persist playback position when paused and queue persistence is enabled
                if (!isPlaying && appSettings.queuePersistenceEnabled.value) {
                    val currentIndex = player.currentMediaItemIndex
                    if (currentIndex != androidx.media3.common.C.INDEX_UNSET) {
                        persistServiceQueue()
                        // The service owns the complete persisted queue and occurrence index.
                        appSettings.setSavedPlaybackPosition(player.currentPosition)
                        Log.d(TAG, "Persisted queue index $currentIndex and position ${player.currentPosition} on pause")
                    }
                }
            }
            
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    bluetoothMetadataRateLimiter.reset()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val transitionMediaId = mediaItem?.mediaId
                if (isBluetoothMetadataTransition(
                        mediaItem = mediaItem,
                        reason = reason,
                        lastHandledMediaId = lastHandledPlayerTransitionMediaId,
                        lastHandledToken = lastHandledPlayerEntryToken
                    )
                ) {
                    Log.d(TAG, "Ignoring metadata-only player transition for mediaId=$transitionMediaId")
                    return
                }

                // Clear stale lyrics synchronously on the player thread before the BT lyrics
                // loop or playback start can tick with the previous song's lyric arrays.
                if (transitionMediaId != lastHandledPlayerTransitionMediaId ||
                    (currentLyricsSongId != null && currentLyricsSongId != transitionMediaId)
                ) {
                    resetLyricsForTrackTransition()
                } else {
                    bluetoothMetadataRateLimiter.reset()
                }

                if (player.isPlaying) recordLibraryCyclePlayback()

                // A controller reconnect and a metadata-only replacement are not new tracks.
                // Keep this policy in the service so background Next behaves identically.
                if (!restoringSavedQueue) consumePlayNextThrough(mediaItem)
                val entryToken = mediaItem?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
                val newOccurrence = transitionMediaId != lastHandledPlayerTransitionMediaId ||
                    entryToken != lastHandledPlayerEntryToken ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                if (mediaItem != null && newOccurrence && !restoringSavedQueue &&
                    appSettings.useDefaultPlaybackSpeed.value &&
                    musicAssistantPlayer == null) {
                    appSettings.setPlaybackSpeed(appSettings.defaultPlaybackSpeed.value)
                    rhythmPlayerEngine.applyPlaybackRate(appSettings.playbackRate.value)
                }

                if (appSettings.queuePersistenceEnabled.value) {
                    val currentIndex = player.currentMediaItemIndex
                    if (currentIndex != androidx.media3.common.C.INDEX_UNSET) {
                        persistServiceQueue()
                        // The service owns the complete persisted queue and occurrence index.
                        // Reset position to 0L only when transitioning automatically to the next track.
                        // Do NOT wipe saved position on playlist change or seek (e.g. queue restoration).
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            appSettings.setSavedPlaybackPosition(0L)
                        }
                        Log.d(TAG, "Persisted queue index $currentIndex on track transition (reason=$reason)")
                    }
                }
                
                if (transitionMediaId != null && ::rhythmPlayerEngine.isInitialized) {
                    val cachedTags = ReplayGainCache.get(transitionMediaId)
                    if (cachedTags != null) {
                        rhythmPlayerEngine.getActiveReplayGainProcessor()?.setTags(cachedTags)
                    }
                }


                
                publishCanonicalSessionIdentity(mediaItem?.let(::convertMediaItemToSong))
                // Broadcast status for Tasker/KWGT/automation apps
                if (appSettings.broadcastStatusEnabled.value && mediaItem != null) {
                    try {
                        val song = convertMediaItemToSong(mediaItem)
                        if (song != null) {
                            statusBroadcaster.broadcastNowPlaying(
                                song,
                                player.isPlaying,
                                player.currentPosition,
                                player.mediaItemCount,
                                player.currentMediaItemIndex,
                                bluetoothLyricsMode = appSettings.bluetoothLyricsEnabled.value
                            )
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error broadcasting status on track change", e)
                    }
                }
                
                // Update widget when media item changes
                serviceScope.launch {
                    updateWidgetFromMediaItem(mediaItem)
                }

                maybeContinueWithDeviceLibrary()
                lastHandledPlayerTransitionMediaId = transitionMediaId
                lastHandledPlayerEntryToken = mediaItem?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
            }
            
            // NEW in Media3 1.9.0: Monitor audio capabilities changes
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                Log.d(TAG, "Audio session ID changed: $audioSessionId")
                // Reinitialize audio effects with new session
                if (audioSessionId != 0) {
                    initializeAudioEffects()
                }
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                applyUsbExclusiveRoutingPreference()
            }
        }
        playerListener?.let { player.addListener(it) }
        appSettings.recordSelectionPlaybackIntent(player.playWhenReady)
        appSettings.recordSelectionPlaybackActivity(player.isPlaying)
        reconcileMediaDisplayLyricsLoop()
        
        // Initialize transition controller for crossfade scheduling
        transitionController = TransitionController(
            engine = rhythmPlayerEngine,
            appSettings = appSettings,
            context = this,
            isMetadataOnlyUpdate = { isApplyingOwnedMetadataReplacement },
            isCrossfadeBlocked = { isUsbDspBypassActive() },
            canonicalizeItem = ::canonicalizeMediaItem
        )
        transitionController.initialize()
        
        // Apply current settings
        applyPlayerSettings()
        
        // Try to initialize audio effects (might fail if session ID not ready)
        initializeAudioEffects()
        serviceScope.launch {
            kotlinx.coroutines.flow.combine(
                appSettings.audioRoutingMode,
                appSettings.connectedUsbAudioOutput,
                appSettings.batterySaverActive,
                appSettings.batterySaverEnableOffload
            ) { routingMode, _, _, _ -> routingMode }.collect { _ ->
                applyUsbExclusiveRoutingPreference()
                if (isEffectBypassActive()) {
                    Log.i(TAG, "Effect bypass active (usbBitPerfect=${isUsbDspBypassActive()}, liteOffload=${isLiteModeOffloadEnforced()}): disabling audio DSP effects")
                    withEqualizerSafe("effect bypass flat EQ", Unit) { eq ->
                        val numberOfBands = eq.numberOfBands.toInt()
                        for (i in 0 until numberOfBands) {
                            eq.setBandLevel(i.toShort(), 0)
                        }
                    }
                    setEqualizerEnabledSafe(false)
                    rhythmBassBoostProcessor?.setEnabled(false)
                    rhythmSpatializationProcessor?.setEnabled(false)
                    rhythmMonoAudioProcessor?.setEnabled(false)
                    if (::rhythmPlayerEngine.isInitialized) {
                        rhythmPlayerEngine.applyReplayGainSettings(false)
                        rhythmPlayerEngine.setSkipSilenceEnabled(false)
                    }
                } else {
                    Log.i(TAG, "Standard audio routing restored: re-applying user audio effects")
                    loadSavedAudioEffects()
                    if (::rhythmPlayerEngine.isInitialized) {
                        rhythmPlayerEngine.applyReplayGainSettings(appSettings.replayGain.value)
                        rhythmPlayerEngine.setSkipSilenceEnabled(appSettings.skipSilenceEnabled.value)
                    }
                }
            }
        }

        // Collect replayGain setting reactively
        serviceScope.launch {
            kotlinx.coroutines.flow.combine(
                appSettings.replayGain,
                appSettings.replayGainMode,
                appSettings.replayGainDrc,
                appSettings.replayGainPreamp,
                appSettings.replayGainPreampUntagged
            ) { enabled, _, _, _, _ ->
                enabled
            }.collect { enabled ->
                if (!isEffectBypassActive()) {
                    rhythmPlayerEngine.applyReplayGainSettings(enabled)
                }
            }
        }

        serviceScope.launch {
            appSettings.skipSilenceEnabled.collect { enabled ->
                val bypassed = isEffectBypassActive()
                if (::rhythmPlayerEngine.isInitialized) {
                    rhythmPlayerEngine.setSkipSilenceEnabled(if (bypassed) false else enabled)
                }
            }
        }

        // Collect widget lyrics settings reactively
        serviceScope.launch {
            kotlinx.coroutines.flow.combine(
                appSettings.showLyricsTranslation,
                appSettings.showLyricsRomanization
            ) { _, _ -> }.collect {
                if (currentLyricTexts.isNotEmpty()) {
                    chromahub.rhythm.app.infrastructure.widget.glance.GlanceWidgetUpdater.updateLyrics(
                        this@MediaPlaybackService,
                        getProcessedLyricTexts(),
                        currentLyricIndex
                    )
                }
            }
        }

        serviceScope.launch {
            var previousLegacyCarMode: Boolean? = null
            var previousMetadataForwarding: Boolean? = null
            kotlinx.coroutines.flow.combine(
                appSettings.bluetoothLyricsEnabled,
                appSettings.bluetoothLyricsLegacyCarModeEnabled,
                appSettings.bluetoothDisplayCompatibilityProfiles,
                appSettings.currentBluetoothDisplayDevice
            ) { bluetoothLyricsEnabled, _, _, device ->
                Triple(
                    bluetoothLyricsEnabled,
                    bluetoothLyricsEnabled && appSettings.effectiveBluetoothDisplayCompatibility(device),
                    device
                )
            }.collect { (lyricsEnabled, legacyQueueEnabled, device) ->
                val forwardingPath = useForwardingBluetoothMetadata()
                if (::player.isInitialized) {
                    if (legacyQueueEnabled) collapseQueueForBtLyrics() else restoreQueueFromBtVirtual()
                    val pathChanged = previousMetadataForwarding != null && previousMetadataForwarding != forwardingPath
                    if (!lyricsEnabled || pathChanged) {
                        val currentSong = serviceBtCanonicalSong
                            ?.takeIf { it.id == player.currentMediaItem?.mediaId }
                            ?: player.currentMediaItem?.let(::convertMediaItemToSong)
                        currentSong?.let { restoreServiceBtMetadata(it) }
                        lastServiceBtLyricLine = null
                        bluetoothMetadataRateLimiter.reset()
                    }
                    reconcileMediaDisplayLyricsLoop()
                }
                if (previousLegacyCarMode != legacyQueueEnabled || previousMetadataForwarding != forwardingPath) {
                    Log.i(
                        TAG,
                        "Bluetooth display mode updated: device=${device?.name ?: "none"}, " +
                            "lyricsEnabled=$lyricsEnabled, legacyCar=$legacyQueueEnabled, " +
                            "metadataPath=${if (forwardingPath) "forwarding" else "replace"}"
                    )
                    previousLegacyCarMode = legacyQueueEnabled
                    previousMetadataForwarding = forwardingPath
                }
                refreshNotificationControllerQueueExposure()
            }
        }

        serviceScope.launch {
            var previous = listOf(
                appSettings.lyricsFolderAccessRevision.value,
                appSettings.lyricsSourcePreference.value,
                appSettings.lyricsApiPriority.value,
                appSettings.lyricsApiFallbackRetry.value,
                appSettings.lyricsTranslationLanguage.value
            )
            kotlinx.coroutines.flow.combine(
                appSettings.lyricsFolderAccessRevision,
                appSettings.lyricsSourcePreference,
                appSettings.lyricsApiPriority,
                appSettings.lyricsApiFallbackRetry,
                appSettings.lyricsTranslationLanguage
            ) { folderRev, sourcePref, apiPriority, fallbackRetry, translationLang ->
                listOf(folderRev, sourcePref, apiPriority, fallbackRetry, translationLang)
            }.collect { current ->
                if (current == previous) return@collect
                previous = current
                val currentId = player.currentMediaItem?.mediaId
                val song = serviceBtCanonicalSong?.takeIf { it.id == currentId }
                    ?: player.currentMediaItem?.let(::convertMediaItemToSong)
                clearLyricsState()
                serviceBtCanonicalSong = song
                lastServiceBtLyricLine = null
                bluetoothMetadataRateLimiter.reset()
                song?.let { ensureServiceLyricsLoaded(it, initialDelayMs = 0L) }
            }
        }

        // Car text mode is independent from the phone lyric display.
        serviceScope.launch {
            var previous = appSettings.effectiveBluetoothLyricsProfile().textMode
            kotlinx.coroutines.flow.combine(appSettings.bluetoothLyricsTextMode,
                appSettings.bluetoothLyricsProfiles, appSettings.currentBluetoothDisplayDevice
            ) { _, _, _ -> appSettings.effectiveBluetoothLyricsProfile().textMode }.collect { mode ->
                if (mode == previous) return@collect
                previous = mode
                lastServiceBtLyricLine = null
                bluetoothMetadataRateLimiter.reset()

                val currentSongId = player.currentMediaItem?.mediaId
                val needsRomanization =
                    mode == BluetoothLyricsTextMode.ROMANIZATION &&
                        !currentLyricsHaveUsableRomanization(currentSongId)
                val needsTranslation =
                    mode == BluetoothLyricsTextMode.TRANSLATION &&
                        !currentLyricsHaveUsableTranslation(currentSongId)
                if (needsRomanization || needsTranslation) {
                    serviceLyricsLoadJob?.cancel()
                    serviceLyricsLoadJob = null
                    if (needsRomanization) {
                        serviceRomanizationLoadedSongId = null
                        serviceRomanizationAttemptCount = 0
                        serviceRomanizationNextRetryAtMs = 0L
                    }
                    if (needsTranslation) {
                        serviceTranslationLoadedSongId = null
                        serviceTranslationAttemptCount = 0
                        serviceTranslationNextRetryAtMs = 0L
                    }
                    player.currentMediaItem
                        ?.let(::convertMediaItemToSong)
                        ?.let { ensureServiceLyricsLoaded(it, initialDelayMs = 0L) }
                }
            }
        }
    }

    private inline fun <T> withEqualizerSafe(
        operation: String,
        defaultValue: T,
        block: (android.media.audiofx.Equalizer) -> T
    ): T {
        val eq = equalizer ?: return defaultValue
        return try {
            block(eq)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Skipping equalizer $operation because effect is not initialized", e)
            defaultValue
        } catch (e: Exception) {
            Log.w(TAG, "Equalizer $operation failed", e)
            defaultValue
        }
    }

    private fun getEqualizerEnabledSafe(): Boolean {
        return withEqualizerSafe("enabled state read", false) { it.enabled }
    }

    private fun setEqualizerEnabledSafe(enabled: Boolean): Boolean {
        return withEqualizerSafe("enabled state write", false) { eq ->
            eq.enabled = enabled
            eq.enabled
        }
    }

    private fun setEqualizerEnabledWithVolumeGuard(enabled: Boolean): Boolean {
        if (!::player.isInitialized || !player.isPlaying) {
            if (!enabled) {
                // When disabling: just zero bands — don't toggle hardware EQ to avoid DSP burst
                withEqualizerSafe("set flat bands on disable", Unit) { eq ->
                    val numberOfBands = eq.numberOfBands.toInt()
                    for (i in 0 until numberOfBands) {
                        eq.setBandLevel(i.toShort(), 0)
                    }
                }
                return false
            }
            return setEqualizerEnabledSafe(true)
        }

        val restoreVolume = equalizerVolumeRestoreTarget ?: player.volume
        if (restoreVolume <= 0f) {
            if (!enabled) {
                withEqualizerSafe("set flat bands on disable", Unit) { eq ->
                    val numberOfBands = eq.numberOfBands.toInt()
                    for (i in 0 until numberOfBands) {
                        eq.setBandLevel(i.toShort(), 0)
                    }
                }
                return false
            }
            return setEqualizerEnabledSafe(true)
        }

        equalizerVolumeTransitionJob?.cancel()
        equalizerVolumeRestoreTarget = restoreVolume

        // Flag internal volume adjustment so engine doesn't overwrite userVolume with ducked values
        rhythmPlayerEngine.isInternalVolumeAdjustment = true

        // 1. Duck the player volume to 0.0f to completely silence any transient audio during the hardware transition
        player.volume = 0.0f
        var actualState = enabled

        val transitionGeneration = ++equalizerVolumeTransitionGeneration
        equalizerVolumeTransitionJob = serviceScope.launch(Dispatchers.Main.immediate) {
            var rampCompleted = false
            try {
                // If disabling, set the band levels to 0 (flat) first before waiting,
                // so the DSP coefficients transition smoothly in the background.
                if (!enabled) {
                    withEqualizerSafe("set flat bands on disable", Unit) { eq ->
                        val numberOfBands = eq.numberOfBands.toInt()
                        for (i in 0 until numberOfBands) {
                            eq.setBandLevel(i.toShort(), 0)
                        }
                    }
                }

                // 2. Wait for the silent/ducked volume state to propagate and the audio track's buffer to clear
                // Use a longer delay (300ms) when disabling to ensure the audio buffer is completely drained
                val drainDelay = if (enabled) 120L else 300L
                delay(drainDelay)
                
                // 3. Safely toggle the hardware equalizer enabled state while fully silent
                // When disabling: don't toggle hardware EQ — zeroing bands avoids AudioFlinger DSP reset bursts
                if (enabled) {
                    actualState = setEqualizerEnabledSafe(true)
                } else {
                    actualState = false
                }
                
                // 4. Settle delay to allow Android AudioFlinger / hardware DSP to fully transition
                // Extend deactivation settle delay to 550ms so driver pops finish in complete silence before volume ramps up
                val settleDelay = if (enabled) 45L else 550L
                delay(settleDelay)
                
                // 5. Smoothly ramp the volume back up to the original target from 0.0f
                val startVolume = player.volume
                repeat(EQ_TOGGLE_RAMP_STEPS) { step ->
                    val fraction = (step + 1).toFloat() / EQ_TOGGLE_RAMP_STEPS.toFloat()
                    player.volume = startVolume + (restoreVolume - startVolume) * fraction
                    delay(EQ_TOGGLE_RAMP_STEP_DELAY_MS)
                }
                rampCompleted = true
            } finally {
                // Cancellation must not leave a transition-owned volume duck in place.
                if (!rampCompleted && transitionGeneration == equalizerVolumeTransitionGeneration) {
                    player.volume = restoreVolume
                }
                if (equalizerVolumeRestoreTarget == restoreVolume) {
                    equalizerVolumeRestoreTarget = null
                }
                rhythmPlayerEngine.isInternalVolumeAdjustment = false
            }
        }

        return actualState
    }
    
    private fun handlePlaybackError(error: PlaybackException) {
        if (skipMissingLocalItem(error)) return

        val message = when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ->
                "Audio codec not supported on this device"
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED ->
                "Cannot read audio file"
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
                "Audio format not supported"
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
                "Audio file not found"
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION ->
                "Permission denied to access audio file"
            else -> "Playback error: ${error.message}"
        }
        Log.e(TAG, "Playback error: $message", error)
        
        // Prevent auto skip and looping loading on corrupted songs by pausing/stopping the player
        if (appSettings.trackErrorCheckerEnabled.value) {
            try {
                player.pause()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to pause player on error", e)
            }
        }
    }

    /**
     * A local item whose file/MediaStore entry no longer exists (deleted or re-scanned
     * under a new id) can never play. Remove it from the queue and continue with the
     * next item instead of leaving the player stopped in the error state.
     *
     * @return true if the error was handled by skipping the item.
     */
    private fun skipMissingLocalItem(error: PlaybackException): Boolean {
        val currentPlayer = player
        val index = resolveErrorItemIndex(currentPlayer, error)
        if (index == C.INDEX_UNSET || index !in 0 until currentPlayer.mediaItemCount) return false

        val item = currentPlayer.getMediaItemAt(index)
        val uri = item.localConfiguration?.uri ?: return false
        if (!MissingLocalMediaClassifier.isMissingLocalItem(error.errorCode, error.cause, uri.scheme)) {
            return false
        }

        Log.w(TAG, "Skipping missing local item ${item.mediaId} ($uri) and removing it from the queue: ${error.errorCodeName}")
        return try {
            currentPlayer.removeMediaItem(index)
            if (currentPlayer.mediaItemCount > 0) {
                // Clears the error state; playWhenReady is preserved, so playback continues.
                currentPlayer.prepare()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to skip missing local item ${item.mediaId}", e)
            false
        }
    }

    /** Index of the item that caused [error]: its media period if known, else the current item. */
    private fun resolveErrorItemIndex(currentPlayer: Player, error: PlaybackException): Int {
        val periodUid = (error as? ExoPlaybackException)?.mediaPeriodId?.periodUid
        if (periodUid != null) {
            val timeline = currentPlayer.currentTimeline
            val periodIndex = timeline.getIndexOfPeriod(periodUid)
            if (periodIndex != C.INDEX_UNSET) {
                return timeline.getPeriod(periodIndex, Timeline.Period()).windowIndex
            }
        }
        return currentPlayer.currentMediaItemIndex
    }

    private fun createController() {
        // Build the controller asynchronously to avoid blocking the main thread
        val controllerFuture = MediaController.Builder(this, mediaSession!!.token)
            .buildAsync()
        
        controllerFuture.addListener({
            try {
                controller = controllerFuture.get()
                controller?.addListener(this)
                // Only set custom layout if controller is properly initialized
                controller?.let {
                    forceCustomLayoutUpdate() // Use force update for initial setup
                }
                Log.d(TAG, "MediaController initialized successfully")
            } catch (e: Exception) {
                Log.e(TAG, "Error initializing MediaController", e)
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(this))
    }

    private fun createCustomCommands() {
        customCommands = listOf(
            CommandButton.Builder(CommandButton.ICON_SHUFFLE_OFF)
                .setDisplayName("Shuffle mode")
                .setSessionCommand(
                    SessionCommand(SHUFFLE_MODE_ON, Bundle.EMPTY)
                )
                .build(),
            CommandButton.Builder(CommandButton.ICON_SHUFFLE_ON)
                .setDisplayName("Shuffle mode")
                .setSessionCommand(
                    SessionCommand(SHUFFLE_MODE_OFF, Bundle.EMPTY)
                )
                .build(),
            CommandButton.Builder(CommandButton.ICON_REPEAT_OFF)
                .setDisplayName("Repeat mode")
                .setSessionCommand(
                    SessionCommand(REPEAT_MODE_ALL, Bundle.EMPTY)
                )
                .build(),
            CommandButton.Builder(CommandButton.ICON_REPEAT_ALL)
                .setDisplayName("Repeat mode")
                .setSessionCommand(
                    SessionCommand(REPEAT_MODE_ONE, Bundle.EMPTY)
                )
                .build(),
            CommandButton.Builder(CommandButton.ICON_REPEAT_ONE)
                .setDisplayName("Repeat mode")
                .setSessionCommand(
                    SessionCommand(REPEAT_MODE_OFF, Bundle.EMPTY)
                )
                .build(),
            // Favorite commands - use custom icons via extras bundle
            createCustomIconButton(
                "Add to favorites",
                FAVORITE_ON,
                chromahub.rhythm.app.R.drawable.ic_favorite_border
            ),
            createCustomIconButton(
                "Remove from favorites",
                FAVORITE_OFF,
                chromahub.rhythm.app.R.drawable.ic_favorite_filled
            )
        )
    }

    private fun createCustomIconButton(displayName: String, commandAction: String, iconResId: Int): CommandButton {
        val extras = Bundle().apply {
            putInt("iconResId", iconResId)
        }
        return CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setDisplayName(displayName)
            .setSessionCommand(SessionCommand(commandAction, extras))
            .setExtras(extras)
            .build()
    }

    private fun createMediaSession(): MediaLibrarySession {
        // PendingIntent that launches MainActivity when user taps media controls
        val sessionIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            sessionIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val rhythmBitmapLoader = RhythmBitmapLoader(this)

        return MediaLibrarySession.Builder(
            this,
            player,
            MediaSessionCallback()
        ).setSessionActivity(pendingIntent)
            .setBitmapLoader(rhythmBitmapLoader)
            .build()
    }

    private fun playerCommandsForNotificationController(): Player.Commands {
        return MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
    }

    private fun refreshNotificationControllerQueueExposure() {
        val session = mediaSession ?: return
        val playerCommands = playerCommandsForNotificationController()
        session.connectedControllers.forEach { controller ->
            if (session.isMediaNotificationController(controller)) {
                val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                    .buildUpon()
                    .also { builder ->
                        for (commandButton in customCommands) {
                            commandButton.sessionCommand?.let { builder.add(it) }
                        }
                        builder.add(SessionCommand(PlayNextCommand.ACTION, Bundle.EMPTY))
                        builder.add(SessionCommand(PlayNextCommand.GET_QUEUE, Bundle.EMPTY))
                        builder.add(SessionCommand(PlayNextCommand.CLEAR_EXCEPT_CURRENT, Bundle.EMPTY))
                        builder.add(SessionCommand(PlayNextCommand.PERSIST_QUEUE, Bundle.EMPTY))
                        builder.add(SessionCommand(QueueEntryCommand.ACTION, Bundle.EMPTY))
                        builder.add(SessionCommand("UPDATE_ACTIVE_LYRIC", Bundle.EMPTY))
                        builder.add(SessionCommand("UPDATE_LYRICS_DATA", Bundle.EMPTY))
                        builder.add(SessionCommand(SESSION_COMMAND_BT_VIRTUAL_SKIP_NEXT, Bundle.EMPTY))
                        builder.add(SessionCommand(SESSION_COMMAND_BT_VIRTUAL_SKIP_PREVIOUS, Bundle.EMPTY))
                    }
                    .build()
                session.setAvailableCommands(controller, sessionCommands, playerCommands)
            }
        }
    }

    private fun isCurrentSongFavorite(): Boolean {
        val currentMediaItem = player.currentMediaItem
        return if (currentMediaItem != null) {
            // Get favorite songs from settings
            val favoriteSongsJson = appSettings.favoriteSongs.value
            if (favoriteSongsJson != null && favoriteSongsJson.isNotEmpty()) {
                try {
                    val type = object : TypeToken<Set<String>>() {}.type
                    val favoriteSongs: Set<String> = GsonUtils.gson.fromJson(favoriteSongsJson, type)
                    favoriteSongs.contains(currentMediaItem.mediaId)
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing favorite songs", e)
                    false
                }
            } else {
                false
            }
        } else {
            false
        }
    }
    
    private fun toggleCurrentSongFavorite() {
        val currentMediaItem = player.currentMediaItem
        val songId = currentMediaItem?.mediaId?.takeIf { it.isNotEmpty() } ?: run {
            // FALLBACK: Read song_id from widget preferences if player has no active song
            val prefs = getSharedPreferences("widget_prefs", Context.MODE_PRIVATE)
            val id = prefs.getString("song_id", null)
            if (id.isNullOrEmpty()) null else id
        }

        if (songId != null) {
            try {
                val favoriteSongsJson = appSettings.favoriteSongs.value
                val currentFavorites = if (favoriteSongsJson != null && favoriteSongsJson.isNotEmpty()) {
                    try {
                        val type = object : TypeToken<Set<String>>() {}.type
                        GsonUtils.gson.fromJson<Set<String>>(favoriteSongsJson, type).toMutableSet()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error parsing favorite songs", e)
                        mutableSetOf<String>()
                    }
                } else {
                    mutableSetOf<String>()
                }

                val isAdding = !currentFavorites.contains(songId)

                if (isAdding) {
                    currentFavorites.add(songId)
                    Log.d(TAG, "Added song to favorites via widget/notification: $songId")
                } else {
                    currentFavorites.remove(songId)
                    Log.d(TAG, "Removed song from favorites via widget/notification: $songId")
                }

                appSettings.setFavoriteSongs(GsonUtils.gson.toJson(currentFavorites))
                
                // Fetch song details from mediaItem or construct fallback Song using preferences
                val song = if (currentMediaItem != null) {
                    convertMediaItemToSong(currentMediaItem)
                } else {
                    val prefs = getSharedPreferences("widget_prefs", Context.MODE_PRIVATE)
                    Song(
                        id = songId,
                        title = prefs.getString("song_title", "Rhythm") ?: "Rhythm",
                        artist = prefs.getString("artist_name", "") ?: "",
                        album = prefs.getString("album_name", "") ?: "",
                        uri = Uri.EMPTY,
                        artworkUri = prefs.getString("artwork_uri", null)?.let { 
                            try { (it).toUri() } catch (_: Exception) { null } 
                        },
                        duration = 0L,
                        trackNumber = 0,
                        year = 0,
                        genre = "",
                        albumId = ""
                    )
                }
                updateFavoritesPlaylist(songId = songId, song = song, isAdding = isAdding)

                val notifyIntent = Intent("chromahub.rhythm.app.action.FAVORITE_CHANGED").apply {
                    setPackage(packageName)
                }
                sendBroadcast(notifyIntent)
                Log.d(TAG, "Sent FAVORITE_CHANGED broadcast to notify ViewModel")

                scheduleCustomLayoutUpdate(120)
            } catch (e: Exception) {
                Log.e(TAG, "Error toggling favorite", e)
            }
        }
    }

    private fun updateFavoritesPlaylist(songId: String, song: Song?, isAdding: Boolean) {
        try {
            val playlistsJson = appSettings.playlists.value
            if (playlistsJson.isNullOrEmpty()) return
            
            val type = object : TypeToken<List<Playlist>>() {}.type
            val playlists: MutableList<Playlist> = GsonUtils.gson.fromJson(playlistsJson, type)
            
            val favoritesPlaylist = playlists.find { it.id == "1" && it.name == "Liked" } ?: return
            val existingSongs = favoritesPlaylist.songs
            val updatedSongs = when {
                isAdding && song != null && existingSongs.none { it.id == songId } -> existingSongs + song
                isAdding -> existingSongs
                else -> existingSongs.filterNot { it.id == songId }
            }

            if (updatedSongs == existingSongs) return

            val updatedPlaylist = favoritesPlaylist.copy(
                songs = updatedSongs,
                dateModified = System.currentTimeMillis()
            )

            val updatedPlaylists = playlists.map { if (it.id == "1") updatedPlaylist else it }
            appSettings.setPlaylists(GsonUtils.gson.toJson(updatedPlaylists))
            Log.d(TAG, "Updated Liked playlist: ${if (isAdding) "added" else "removed"} song $songId")
        } catch (e: Exception) {
            Log.e(TAG, "Error updating favorites playlist", e)
        }
    }
    
    private fun updateCustomLayout() {
        try {
            // Create a new instance of the favorite command to avoid reference issues
            val currentFavoriteCommand = getCurrentFavoriteCommand()
            val currentShuffleCommand = shuffleCommand
            val currentRepeatCommand = repeatCommand
            
            notificationCustomLayoutRevision++
            mediaSession?.setCustomLayout(ImmutableList.of(currentShuffleCommand, currentRepeatCommand))
            
            // Update state tracking after successful update
            lastShuffleState = controller?.shuffleModeEnabled ?: false
            lastRepeatMode = controller?.repeatMode ?: Player.REPEAT_MODE_OFF
            lastFavoriteState = isCurrentSongFavorite()
            
            val currentMediaItem = player.currentMediaItem
            Log.d(TAG, "Updated custom layout - Song: ${currentMediaItem?.mediaMetadata?.title}, " +
                      "Favorite state: ${lastFavoriteState}, " +
                      "Shuffle: ${lastShuffleState}, " +
                      "Repeat: ${lastRepeatMode}")
        } catch (e: Exception) {
            Log.e(TAG, "Error updating custom layout", e)
        }
    }
    
    private fun updateCustomLayoutSmart() {
        // Only update if layout actually needs to change
        // This helps prevent unnecessary recreations and flickering
        mediaSession?.let { session ->
            try {
                val currentShuffleState = controller?.shuffleModeEnabled ?: false
                val currentRepeatMode = controller?.repeatMode ?: Player.REPEAT_MODE_OFF
                val currentFavoriteState = isCurrentSongFavorite()
                
                // Check if anything actually changed
                if (currentShuffleState == lastShuffleState &&
                    currentRepeatMode == lastRepeatMode &&
                    currentFavoriteState == lastFavoriteState) {
                    Log.d(TAG, "Custom layout state unchanged, skipping update")
                    return
                }
                
                // Update state tracking
                lastShuffleState = currentShuffleState
                lastRepeatMode = currentRepeatMode
                lastFavoriteState = currentFavoriteState
                
                val currentFavoriteCommand = getCurrentFavoriteCommand()
                val currentShuffleCommand = shuffleCommand
                val currentRepeatCommand = repeatCommand
                
                // Create the layout
                session.setCustomLayout(ImmutableList.of(currentShuffleCommand, currentRepeatCommand))
                
                Log.d(TAG, "Smart updated custom layout - Favorite: $currentFavoriteState, " +
                          "Shuffle: $currentShuffleState, Repeat: $currentRepeatMode")
            } catch (e: Exception) {
                Log.e(TAG, "Error in smart custom layout update", e)
            }
        }
    }
    
    private fun scheduleCustomLayoutUpdate(delayMs: Long = 150) {
        // Cancel any pending update
        updateLayoutJob?.cancel()
        
        // Schedule a new update with debouncing
        updateLayoutJob = serviceScope.launch {
            kotlinx.coroutines.delay(delayMs)
            updateCustomLayoutSmart()
        }
    }
    
    private fun forceCustomLayoutUpdate() {
        // Force an immediate update without debouncing (for initial setup)
        serviceScope.launch {
            updateCustomLayout()
        }
    }

    /**
     * Requests Android 14+ preferred mixer attributes for USB output when app routing is selected.
     * This is the platform-side requirement for exclusive/bit-perfect mixer behavior when available.
     */
    private fun isUsbDspBypassActive(): Boolean =
        appSettings.audioRoutingMode.value == "app" && appSettings.connectedUsbAudioOutput.value

    private fun isLiteModeOffloadEnforced(): Boolean =
        appSettings.batterySaverActive.value && appSettings.batterySaverEnableOffload.value

    private fun isEffectBypassActive(): Boolean =
        isUsbDspBypassActive() || isLiteModeOffloadEnforced()

    private fun applyUsbExclusiveRoutingPreference() {
        if (!::rhythmPlayerEngine.isInitialized) {
            return
        }
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usbOutput = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }

        if (appSettings.audioRoutingMode.value != "app") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val mediaAttributes = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                clearUsbPreferredMixerAttributes(audioManager, mediaAttributes)
            }
            if (::rhythmPlayerEngine.isInitialized) {
                rhythmPlayerEngine.setPreferredAudioDevice(null)
            }
            return
        }

        if (usbOutput == null) {
            Log.i(TAG, "App routing enabled but no USB output device is connected")
            if (::rhythmPlayerEngine.isInitialized) {
                rhythmPlayerEngine.setPreferredAudioDevice(null)
            }
            return
        }

        rhythmPlayerEngine.setPreferredAudioDevice(usbOutput)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return
        }

        val mediaAttributes = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        try {
            val supportedMixerAttributes = audioManager.getSupportedMixerAttributes(usbOutput)
            val bitPerfectMixers = supportedMixerAttributes.filter {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
            }

            if (bitPerfectMixers.isEmpty()) {
                Log.w(TAG, "USB device does not expose a bit-perfect mixer profile")
                return
            }

            val currentFormat = (rhythmPlayerEngine.masterPlayer as? ExoPlayer)?.audioFormat
            val bitPerfectMixer = if (currentFormat != null && currentFormat.sampleRate > 0) {
                bitPerfectMixers.firstOrNull { mixer ->
                    mixer.format.sampleRate == currentFormat.sampleRate &&
                        (currentFormat.channelCount <= 2 || mixer.format.channelCount == currentFormat.channelCount)
                } ?: bitPerfectMixers.firstOrNull()
            } else {
                bitPerfectMixers.firstOrNull()
            }

            if (bitPerfectMixer != null) {
                audioManager.setPreferredMixerAttributes(mediaAttributes, usbOutput, bitPerfectMixer)
                Log.i(TAG, "Requested bit-perfect USB mixer attributes for app routing mode: ${bitPerfectMixer.format}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to request USB preferred mixer attributes", e)
        }
    }

    private fun clearUsbPreferredMixerAttributes(
        audioManager: AudioManager,
        mediaAttributes: android.media.AudioAttributes
    ) {
        if (::rhythmPlayerEngine.isInitialized) {
            rhythmPlayerEngine.setPreferredAudioDevice(null)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return
        }

        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter {
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            .forEach { device ->
                try {
                    audioManager.clearPreferredMixerAttributes(mediaAttributes, device)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clear preferred mixer attributes for USB device", e)
                }
            }
    }
    
    private fun applyPlayerSettings() {
        if (!::rhythmPlayerEngine.isInitialized || !::player.isInitialized) {
            return
        }
        applyUsbExclusiveRoutingPreference()
        val bypassEffects = isEffectBypassActive()
        player.apply {
            // Audio normalization - NOT IMPLEMENTED
            // if (appSettings.audioNormalization.value) {
            //     volume = 1.0f
            // }
        }

        // Apply Replay Gain settings
        rhythmPlayerEngine.applyReplayGainSettings(if (bypassEffects) false else appSettings.replayGain.value)

        // Apply skip silence setting
        rhythmPlayerEngine.setSkipSilenceEnabled(if (bypassEffects) false else appSettings.skipSilenceEnabled.value)

        // Crossfade is now managed by TransitionController + RhythmPlayerEngine
        // Settings are read reactively from AppSettings by the controller

        Log.d(TAG, "Applied player settings: " +
                "Gapless=${appSettings.gaplessPlayback.value}, " +
                "SkipSilence=${appSettings.skipSilenceEnabled.value}, " +
                "Crossfade=${appSettings.crossfade.value} (${appSettings.crossfadeDuration.value}s)")
                // Normalization and ReplayGain removed as not implemented
    }
    
    // Crossfade is now handled by RhythmPlayerEngine + TransitionController
    // See: infrastructure/service/player/RhythmPlayerEngine.kt
    // See: infrastructure/service/player/TransitionController.kt

    // Skip debounce state for widget actions
    private var lastServiceSkipTime = 0L
    private val SERVICE_SKIP_DEBOUNCE_MS = 400L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "Service started with command: ${intent?.action}")

        // App commands may arrive through startForegroundService() and must be
        // promoted immediately. Media3's internal metadata wakeups have a null
        // action and already own their foreground notification lifecycle; doing
        // another placeholder promotion there creates a notification/FGS loop.
        if (ServiceStartPolicy.requiresManualForegroundPromotion(intent?.action)) {
            startForegroundWithNotification(
                getString(chromahub.rhythm.app.R.string.service_rhythm_music),
                getString(chromahub.rhythm.app.R.string.service_starting)
            )
        }
        
        when (intent?.action) {
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> {
                mediaSession?.let { session ->
                    android.media.session.MediaController(this, session.platformToken).transportControls
                        .playFromSearch(intent.getStringExtra(SearchManager.QUERY).orEmpty(), intent.extras)
                }
            }
            ACTION_UPDATE_SETTINGS -> {
                Log.d(TAG, "Updating service settings")
                applyPlayerSettings()
            }
            ACTION_PLAY_EXTERNAL_FILE -> {
                intent.data?.let { uri ->
                    playExternalFile(uri)
                }
            }
            ACTION_INIT_SERVICE -> {
                Log.d(TAG, "Service initialization requested")
                // Load and apply settings when service starts
                applyPlayerSettings()
            }
            ACTION_START_SLEEP_TIMER -> {
                val durationMs = intent.getLongExtra("duration", 0L)
                val fadeOut = intent.getBooleanExtra("fadeOut", true)
                val pauseOnly = intent.getBooleanExtra("pauseOnly", false)
                if (durationMs > 0) {
                    startSleepTimer(durationMs, fadeOut, pauseOnly)
                }
            }
            ACTION_STOP_SLEEP_TIMER -> {
                stopSleepTimer()
            }
            ACTION_EXTEND_SLEEP_TIMER -> {
                extendSleepTimer()
            }
            ACTION_SET_EQUALIZER_ENABLED -> {
                val enabled = intent.getBooleanExtra("enabled", false)
                Log.d(TAG, "Received intent to set equalizer enabled: $enabled")
                setEqualizerEnabled(enabled)
                
                // Broadcast current state back for UI verification
                val actualState = getEqualizerEnabledSafe()
                if (actualState != enabled) {
                    if (enabled) {
                        Log.w(TAG, "Equalizer state verification failed. Requested: $enabled, Actual: $actualState")
                    } else {
                        Log.d(TAG, "Equalizer hardware kept enabled (software off) to avoid DSP burst")
                    }
                }
            }
            ACTION_SET_EQUALIZER_BAND -> {
                val band = intent.getShortExtra("band", 0)
                val level = intent.getShortExtra("level", 0)
                setEqualizerBandLevel(band, level)
            }
            ACTION_SET_BASS_BOOST -> {
                val enabled = intent.getBooleanExtra("enabled", false)
                val strength = intent.getShortExtra("strength", 0)
                Log.d(TAG, "Received intent to set bass boost - enabled: $enabled, strength: $strength")
                
                if (rhythmBassBoostProcessor == null) {
                    Log.d(TAG, "Rhythm bass boost processor is null, attempting initialization")
                    initializeRhythmProcessors()
                }
                
                setBassBoostEnabled(enabled)
                if (enabled && strength > 0) {
                    setBassBoostStrength(strength)
                }
            }
            ACTION_SET_VIRTUALIZER -> {
                val enabled = intent.getBooleanExtra("enabled", false)
                val strength = intent.getShortExtra("strength", 0)
                Log.d(TAG, "Received intent to set virtualizer - enabled: $enabled, strength: $strength")
                
                if (rhythmSpatializationProcessor == null) {
                    Log.d(TAG, "Rhythm spatialization processor is null, attempting initialization")
                    initializeRhythmProcessors()
                }
                
                setVirtualizerEnabled(enabled)
                if (enabled && strength > 0) {
                    setVirtualizerStrength(strength)
                }
            }
            ACTION_SET_MONO_AUDIO -> {
                val enabled = intent.getBooleanExtra("enabled", false)
                Log.d(TAG, "Received intent to set mono audio - enabled: $enabled")
                
                if (rhythmMonoAudioProcessor == null) {
                    Log.d(TAG, "Rhythm mono audio processor is null, attempting initialization")
                    initializeRhythmProcessors()
                }
                
                setMonoAudioEnabled(enabled)
            }
            ACTION_APPLY_EQUALIZER_PRESET -> {
                val preset = intent.getStringExtra("preset") ?: ""
                val levels = intent.getFloatArrayExtra("levels")
                if (levels != null) {
                    applyEqualizerPreset(levels)
                    Log.d(TAG, "Applied equalizer preset intent: $preset with ${levels.size} bands")
                }
            }
            ACTION_GET_EQUALIZER_DIAGNOSTICS -> {
                val diagnostics = getEqualizerDiagnostics()
                Log.i(TAG, diagnostics)
            }
            ACTION_PLAY_PAUSE -> {
                Log.d(TAG, "Widget play/pause action")
                if (player.isPlaying) {
                    player.pause()
                } else {
                    player.play()
                }
                // Update widget immediately after action
                updateWidgetFromMediaItem(player.currentMediaItem)
            }
            ACTION_SKIP_NEXT -> {
                Log.d(TAG, "Widget skip next action")
                val currentTime = System.currentTimeMillis()
                if (currentTime - lastServiceSkipTime >= SERVICE_SKIP_DEBOUNCE_MS) {
                    lastServiceSkipTime = currentTime
                    player.seekToNext()
                    // Update widget immediately after action
                    serviceScope.launch {
                        kotlinx.coroutines.delay(100) // Small delay for track change
                        updateWidgetFromMediaItem(player.currentMediaItem)
                    }
                }
            }
            ACTION_SKIP_PREVIOUS -> {
                Log.d(TAG, "Widget skip previous action")
                val currentTime = System.currentTimeMillis()
                if (currentTime - lastServiceSkipTime >= SERVICE_SKIP_DEBOUNCE_MS) {
                    lastServiceSkipTime = currentTime
                    player.seekToPrevious()
                    // Update widget immediately after action
                    serviceScope.launch {
                        kotlinx.coroutines.delay(100) // Small delay for track change
                        updateWidgetFromMediaItem(player.currentMediaItem)
                    }
                }
            }
            ACTION_TOGGLE_FAVORITE -> {
                Log.d(TAG, "Widget toggle favorite action")
                toggleCurrentSongFavorite()
                val currentMediaItem = player.currentMediaItem
                if (currentMediaItem != null) {
                    updateWidgetFromMediaItem(currentMediaItem)
                } else {
                    // Update only the favorite state in the widget without clearing it!
                    val prefs = getSharedPreferences("widget_prefs", Context.MODE_PRIVATE)
                    val songId = prefs.getString("song_id", null)
                    if (songId != null && songId.isNotEmpty()) {
                        val favoriteSongsJson = appSettings.favoriteSongs.value
                        val currentFavorites = if (favoriteSongsJson != null && favoriteSongsJson.isNotEmpty()) {
                            try {
                                val type = object : TypeToken<Set<String>>() {}.type
                                GsonUtils.gson.fromJson<Set<String>>(favoriteSongsJson, type)
                            } catch (e: Exception) {
                                emptySet()
                            }
                        } else {
                            emptySet()
                        }
                        val isFavorite = currentFavorites.contains(songId)
                        
                        val song = Song(
                            id = songId,
                            title = prefs.getString("song_title", "Rhythm") ?: "Rhythm",
                            artist = prefs.getString("artist_name", "") ?: "",
                            album = prefs.getString("album_name", "") ?: "",
                            uri = Uri.EMPTY,
                            artworkUri = prefs.getString("artwork_uri", null)?.let { 
                                try { (it).toUri() } catch (_: Exception) { null }
                            },
                            duration = 0L,
                            trackNumber = 0,
                            year = 0,
                            genre = "",
                            albumId = ""
                        )
                        val isPlaying = prefs.getBoolean("is_playing", false)
                        val hasPrevious = prefs.getBoolean("has_previous", false)
                        val hasNext = prefs.getBoolean("has_next", false)
                        val isShuffleEnabled = prefs.getBoolean("is_shuffle", false)
                        val repeatMode = prefs.getInt("repeat_mode", 0)
                        
                        WidgetUpdater.updateWidget(this, song, isPlaying, hasPrevious, hasNext, isFavorite, isShuffleEnabled, repeatMode)
                    }
                }
            }
            ACTION_TOGGLE_SHUFFLE -> {
                Log.d(TAG, "Widget toggle shuffle action")
                if (::player.isInitialized) {
                    player.shuffleModeEnabled = !player.shuffleModeEnabled
                    updateWidgetFromMediaItem(player.currentMediaItem)
                }
            }
            ACTION_TOGGLE_REPEAT -> {
                Log.d(TAG, "Widget toggle repeat action")
                if (::player.isInitialized) {
                    val nextRepeatMode = when (player.repeatMode) {
                        Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                        Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                        Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_OFF
                        else -> Player.REPEAT_MODE_OFF
                    }
                    player.repeatMode = nextRepeatMode
                    if (appSettings.repeatModePersistence.value) {
                        appSettings.setSavedRepeatMode(nextRepeatMode)
                    }
                    updateWidgetFromMediaItem(player.currentMediaItem)
                }
            }
            ACTION_MUTE -> {
                Log.d(TAG, "Mute action")
                mutePlayer()
            }
            ACTION_UNMUTE -> {
                Log.d(TAG, "Unmute action")
                unmutePlayer()
            }
            ACTION_TOGGLE_MUTE -> {
                Log.d(TAG, "Toggle mute action")
                toggleMute()
            }
        }
        
        val startResult = super.onStartCommand(intent, flags, startId)
        // The command already attempted immediate Android foreground admission.
        // Media3 owns retention, including BUFFERING, suppressed playback and its
        // paused-session timeout. isPlaying=false is not permission to demote it.
        // Explicit commands can change no Player event (for example Favorite), so
        // reconcile once; null-action lyric/metadata wakeups remain Media3-owned.
        if (ServiceStartPolicy.requiresManualForegroundPromotion(intent?.action)) {
            triggerNotificationUpdate()
        }

        return startResult
    }
    
    private var libraryContinuationJob: kotlinx.coroutines.Job? = null
    private var libraryContinuationActive = false
    private var queueClearedByUser = false
    private var restoringSavedQueue = false
    private var queueSnapshotRevision = 0L
    private var queueSnapshotSignature: List<String> = emptyList()
    private data class PlaybackQueueSnapshot(val items: List<MediaItem>, val currentIndex: Int, val revision: Long)

    private fun tokenizedQueueItem(item: MediaItem, usedTokens: MutableSet<String>? = null): MediaItem {
        val existing = item.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
        if (!existing.isNullOrBlank() && (usedTokens == null || usedTokens.add(existing))) return item
        val freshToken = java.util.UUID.randomUUID().toString()
        usedTokens?.add(freshToken)
        val extras = Bundle(item.mediaMetadata.extras ?: Bundle.EMPTY).apply {
            putString(PlayNextCommand.ENTRY_TOKEN, freshToken)
        }
        return item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
    }

    private fun currentQueueTokenSet(): MutableSet<String> {
        val set = HashSet<String>()
        val virtual = btVirtualOriginalQueue
        if (virtual != null) {
            virtual.forEach { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN)?.takeIf(String::isNotBlank)?.let(set::add) }
        } else if (::player.isInitialized) {
            for (i in 0 until player.mediaItemCount) {
                player.getMediaItemAt(i).mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN)?.takeIf(String::isNotBlank)?.let(set::add)
            }
        }
        return set
    }

    private fun playbackQueueSnapshot(): PlaybackQueueSnapshot {
        val original = btVirtualOriginalQueue
        val items: List<MediaItem>
        val current: Int
        if (original != null) {
            items = btVirtualHistory.map { it.mediaItem } +
                listOfNotNull(original.getOrNull(btVirtualCurrentOriginalIndex)) +
                btVirtualUpcoming.map { it.mediaItem }
            current = btVirtualHistory.size.coerceAtMost(items.lastIndex)
        } else {
            val order = mutableListOf<Int>()
            val visited = hashSetOf<Int>()
            val timeline = player.currentTimeline
            var index = timeline.getFirstWindowIndex(player.shuffleModeEnabled)
            while (index != C.INDEX_UNSET && visited.add(index)) {
                order.add(index)
                index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
            }
            items = order.map { player.getMediaItemAt(it) }
            current = order.indexOf(player.currentMediaItemIndex)
        }
        val signature = items.map { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN) ?: it.mediaId } + current.toString()
        if (signature != queueSnapshotSignature) {
            queueSnapshotSignature = signature
            queueSnapshotRevision++
        }
        return PlaybackQueueSnapshot(items, current, queueSnapshotRevision)
    }

    private fun editQueueEntry(token: String, operation: String, target: String?): Bundle {
        snapAndCancelCrossfade()
        val snapshot = playbackQueueSnapshot()
        val tokens = snapshot.items.map { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty() }
        val plan = planQueueEntryEdit(tokens, snapshot.currentIndex, pendingPlayNextTokens, token, operation, target)
        val byToken = tokens.zip(snapshot.items).toMap()
        pendingPlayNextTokens.clear()
        pendingPlayNextTokens.addAll(plan.pending)
        if (btVirtualOriginalQueue != null) {
            // Rebase the virtual indices in traversal order. No player rebuild for an edit.
            val edited = plan.order.map { byToken.getValue(it) }
            val changedCurrent = tokens.getOrNull(snapshot.currentIndex) != plan.order[plan.currentIndex]
            isMutatingBtVirtualQueue = true
            try {
                btVirtualOriginalQueue = edited
                btVirtualCurrentOriginalIndex = plan.currentIndex
                btVirtualHistory.clear()
                btVirtualHistory.addAll(edited.take(plan.currentIndex).mapIndexed { i, item -> BtVirtualQueueItem(item, i) })
                btVirtualUpcoming.clear()
                btVirtualUpcoming.addAll(edited.drop(plan.currentIndex + 1).mapIndexed { i, item ->
                    BtVirtualQueueItem(item, i + plan.currentIndex + 1)
                })
                if (operation == QueueEntryCommand.PLAY) {
                    if (changedCurrent) {
                        lastBtVirtualQueueMoveMs = 0L
                        player.setMediaItem(withVirtualQueuePosition(edited[plan.currentIndex], plan.currentIndex))
                    }
                    player.prepare()
                    player.play()
                }
            } finally { isMutatingBtVirtualQueue = false }
            publishVirtualQueueState()
        } else {
            val physical = MutableList(player.mediaItemCount) {
                player.getMediaItemAt(it).mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty()
            }
            if (operation == QueueEntryCommand.PLAY) {
                val index = physical.indexOf(token)
                require(index >= 0)
                if (index != player.currentMediaItemIndex) player.seekToDefaultPosition(index)
                player.prepare()
                player.play()
            } else {
                isMutatingBtVirtualQueue = true
                try {
                    if (operation == QueueEntryCommand.REMOVE) {
                        val index = physical.indexOf(token)
                        require(index >= 0)
                        player.removeMediaItem(index)
                        physical.removeAt(index)
                    }
                    if (player.shuffleModeEnabled && appSettings.shuffleUsesExoplayer.value) {
                        val positions = physical.withIndex().associate { it.value to it.index }
                        (rhythmPlayerEngine.masterPlayer as ExoPlayer).setShuffleOrder(
                            chromahub.rhythm.app.infrastructure.service.player.RhythmShuffleOrder(
                                plan.order.map { positions.getValue(it) }.toIntArray()))
                    } else {
                        if (operation == QueueEntryCommand.NEXT || operation == QueueEntryCommand.MOVE) {
                            val from = physical.indexOf(token)
                            val to = plan.order.indexOf(token)
                            if (from != to) {
                                player.moveMediaItem(from, to)
                                physical.add(to, physical.removeAt(from))
                            }
                        }
                        plan.order.forEachIndexed { destination, entry ->
                            if (physical[destination] != entry) {
                                val from = physical.indexOf(entry)
                                player.moveMediaItem(from, destination)
                                physical.add(destination, physical.removeAt(from))
                            }
                        }
                        if (player.shuffleModeEnabled) {
                            (rhythmPlayerEngine.masterPlayer as ExoPlayer).setShuffleOrder(
                                chromahub.rhythm.app.infrastructure.service.player.RhythmShuffleOrder(
                                    IntArray(physical.size) { it }
                                )
                            )
                        }
                    }
                } finally { isMutatingBtVirtualQueue = false }
            }
        }
        persistServiceQueue()
        return Bundle.EMPTY
    }

    private fun persistServiceQueue() {
        // The MA server persists its own queue and occurrences. Never restore these into ExoPlayer.
        if (musicAssistantPlayer != null) return
        if (!::player.isInitialized || !appSettings.queuePersistenceEnabled.value ||
            isMutatingBtVirtualQueue || restoringSavedQueue) return
        // Match the UI's persisted format: played + current + upcoming, not physical
        // playlist indexes. Native shuffle and the legacy one-item view both reorder it.
        val snapshot = playbackQueueSnapshot()
        val items = snapshot.items
        val index = snapshot.currentIndex
        if (items.isEmpty() || index !in items.indices) return
        val rawTokens = items.map { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty() }
        val rawPending = remainingPlayNext(rawTokens, index, pendingPlayNextTokens)
        val pendingSet = rawPending.toHashSet()
        val discardContextTail = appSettings.contextQueuePersistence.value == "EPHEMERAL"
        val keptIndices = if (discardContextTail) {
            items.indices.filter { i ->
                val isUpcomingAutoContext =
                    i > index &&
                        items[i].mediaMetadata.extras?.getBoolean(PlayNextCommand.CONTEXT_AUTO_ADDED) == true &&
                        rawTokens[i] !in pendingSet
                !isUpcomingAutoContext
            }
        } else {
            items.indices.toList()
        }
        val persistedItems = keptIndices.map { items[it] }
        val persistedTokens = keptIndices.map { rawTokens[it] }
        val persistedIndex = keptIndices.indexOf(index).coerceAtLeast(0)
        val persistedPending = remainingPlayNext(persistedTokens, persistedIndex, rawPending)
        val present = persistedTokens.toSet()
        val effectiveShuffle = if (btVirtualOriginalQueue != null) btVirtualOriginalShuffleMode else player.shuffleModeEnabled
        appSettings.savePlaybackQueue(
            SavedPlaybackQueue(
                persistedItems.map { it.mediaId },
                persistedTokens,
                persistedPending,
                originalQueueTokens.filter { it in present },
                effectiveShuffle
            ),
            persistedIndex,
            player.currentPosition
        )
    }

    private fun publishVirtualQueueState() {
        if (btVirtualOriginalQueue == null || player.mediaItemCount != 1) return
        player.currentMediaItem?.let { item ->
            (player as? RhythmForwardingPlayer)?.replaceLyricMetadata(0,
                withVirtualQueuePosition(item, btVirtualHistory.size))
        }
        notifyBtVirtualCommands()
        persistServiceQueue()
    }

    private fun recordLibraryCyclePlayback() {
        if (musicAssistantPlayer != null || restoringSavedQueue) return
        val item = player.currentMediaItem ?: return
        if (item.localConfiguration?.uri?.scheme in listOf("content", "file")) {
            appSettings.recordLibrarySongPlayed(item.mediaId)
        }
    }

    private suspend fun playableDeviceLibrary() = withContext(Dispatchers.IO) {
        val scope = chromahub.rhythm.app.core.domain.scan.MediaScanScope(
            appSettings.mediaScanMode.value.name, appSettings.allowedFormats.value,
            appSettings.minimumDuration.value, appSettings.whitelistedFolders.value.toSet(),
            appSettings.whitelistedSongs.value.toSet(), appSettings.blacklistedFolders.value.toSet(),
            appSettings.blacklistedSongs.value.toSet(), android.os.Environment.getExternalStorageDirectory().absolutePath)
        RhythmDatabase.getInstance(applicationContext)
            .songDao().getAllSongs().filter { row ->
                scope.includes(row.id, row.path, row.duration) &&
                    (row.path == null || java.io.File(row.path).isFile) &&
                    android.net.Uri.parse(row.uri).scheme in listOf("content", "file")
            }
    }

    private fun maybeContinueWithDeviceLibrary() {
        if (musicAssistantPlayer != null) return
        if (!::player.isInitialized || queueClearedByUser || !appSettings.continueWithDeviceLibrary.value ||
            libraryContinuationJob?.isActive == true || isMutatingBtVirtualQueue) return
        val currentItem = player.currentMediaItem ?: return
        val virtual = btVirtualOriginalQueue != null
        val effectiveRepeat = if (virtual) btVirtualOriginalRepeatMode else player.repeatMode
        if (effectiveRepeat != Player.REPEAT_MODE_OFF) return
        if (if (virtual) btVirtualUpcoming.isNotEmpty() else player.hasNextMediaItem()) return
        if (player.playbackState == Player.STATE_IDLE && !player.playWhenReady) return
        val currentToken = currentItem.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
        libraryContinuationJob = serviceScope.launch {
            try {
                val rows = playableDeviceLibrary()
                val mixMode = appSettings.effectiveContextQueuePreference
                val useOpen = appSettings.isOpenRecommendationsActive && mixMode != "RANDOM"
                val useLastFm = appSettings.isLastFmActive && mixMode != "RANDOM"
                val splitEnabled = appSettings.artistSeparatorEnabled.value
                val splitDelimiters = appSettings.artistSeparatorDelimiters.value
                val canonicalRow = rows.firstOrNull { it.id == currentItem.mediaId }
                val canonicalSong = serviceBtCanonicalSong?.takeIf { it.id == currentItem.mediaId }
                // Display metadata may contain Bluetooth lyrics; prefer canonical DB/song metadata.
                val seedArtistRaw = canonicalRow?.artist
                    ?: canonicalSong?.artist
                    ?: currentItem.mediaMetadata.artist?.toString().orEmpty()
                val seedTitleRaw = canonicalRow?.title
                    ?: canonicalSong?.title
                    ?: currentItem.mediaMetadata.title?.toString().orEmpty()
                val seedGenreRaw = canonicalRow?.genre ?: canonicalSong?.genre
                val seedArtistsSplit = chromahub.rhythm.app.util.ArtistSeparator.splitArtistNames(
                    artistName = seedArtistRaw,
                    delimiters = splitDelimiters,
                    enabled = splitEnabled
                ).ifEmpty { listOf(seedArtistRaw).filter { it.isNotBlank() } }
                val seedArtistKeys = seedArtistsSplit
                    .map { chromahub.rhythm.app.infrastructure.network.recommendationArtistKey(it) }
                    .filterNot { it in chromahub.rhythm.app.infrastructure.network.UNKNOWN_RECOMMENDATION_ARTISTS }
                    .toSet()
                val seedGenreKeys = chromahub.rhythm.app.util.GenreUtils.splitGenres(seedGenreRaw)
                    .map { chromahub.rhythm.app.infrastructure.network.recommendationGenreMatchKey(it) }
                    .filter { it.isNotEmpty() }
                    .toSet()

                val openSignals = if (useOpen) {
                    chromahub.rhythm.app.infrastructure.network.OpenMusicRecommendations.shared.recommendationSignals(
                        artist = seedArtistRaw,
                        title = seedTitleRaw,
                        artistNames = seedArtistsSplit,
                        listenBrainzUsername = appSettings.listenBrainzUsername.value,
                        useDeezer = appSettings.isDeezerRecommendationsActive,
                        mode = mixMode
                    )
                } else null
                val lastFmSignals = if (useLastFm) {
                    chromahub.rhythm.app.infrastructure.network.LastFmRecommendations.shared.recommendationSignals(
                        key = appSettings.lastFmApiKey.value,
                        artist = seedArtistRaw,
                        title = seedTitleRaw,
                        artistNames = seedArtistsSplit,
                        username = appSettings.lastFmUsername.value,
                        mode = mixMode
                    )
                } else null
                val signals = chromahub.rhythm.app.infrastructure.network.mergeRecommendationSignals(
                    openSignals, lastFmSignals
                ).takeUnless { it.isEmpty }

                val radioMode = mixMode != "RANDOM"
                // Scoring the whole library is heavy; the main thread also times the lyrics.
                val (scored, artistKeysById) = withContext(Dispatchers.Default) {
                    val songMetas = if (radioMode) rows.map { row ->
                        val artistNames = chromahub.rhythm.app.util.ArtistSeparator.splitArtistNames(
                            artistName = row.artist,
                            delimiters = splitDelimiters,
                            enabled = splitEnabled
                        ).ifEmpty { listOf(row.artist).filter { it.isNotBlank() } }
                        val artistKeys = artistNames
                            .map { chromahub.rhythm.app.infrastructure.network.recommendationArtistKey(it) }
                            .filter { it.isNotEmpty() }
                            .toSet()
                        val primaryKey = artistKeys.firstOrNull().orEmpty()
                        val genreKeys = chromahub.rhythm.app.util.GenreUtils.splitGenres(row.genre)
                            .map { chromahub.rhythm.app.infrastructure.network.recommendationGenreMatchKey(it) }
                            .filter { it.isNotEmpty() }
                            .toSet()
                        LibrarySongMeta(
                            id = row.id,
                            primaryArtistKey = primaryKey,
                            artistKeys = artistKeys,
                            titleKey = chromahub.rhythm.app.infrastructure.network.recommendationTrackKey(row.title),
                            genreKeys = genreKeys
                        )
                    } else emptyList()
                    val scores = if (radioMode) {
                        scoreLibraryCandidates(
                            candidates = songMetas,
                            seedArtistKeys = seedArtistKeys,
                            seedGenreKeys = seedGenreKeys,
                            mode = mixMode,
                            signals = signals
                        )
                    } else LibraryCandidateScores(emptyMap(), emptySet())
                    val keysById = if (radioMode) {
                        songMetas.associate { it.id to it.primaryArtistKey }
                    } else emptyMap()
                    scores to keysById
                }
                if (musicAssistantPlayer != null || !appSettings.continueWithDeviceLibrary.value || queueClearedByUser || isMutatingBtVirtualQueue || player.currentMediaItem
                        ?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN) != currentToken) return@launch
                val currentRepeat = if (btVirtualOriginalQueue != null) btVirtualOriginalRepeatMode else player.repeatMode
                if (currentRepeat != Player.REPEAT_MODE_OFF) return@launch
                // A manual request may have arrived during the database/network read. Let it
                // play first, then retry at its tail, using the current service-owned queue.
                if (if (btVirtualOriginalQueue != null) btVirtualUpcoming.isNotEmpty() else player.hasNextMediaItem()) return@launch
                val snapshot = playbackQueueSnapshot()
                val libraryIds = rows.map { it.id }.toSet()
                val played = appSettings.libraryCyclePlayedIds.value.intersect(libraryIds)
                val plan = planLibraryContinuation(
                    libraryIds = rows.map { it.id },
                    queuedIds = snapshot.items.drop(snapshot.currentIndex.coerceAtLeast(0)).map { it.mediaId },
                    currentId = player.currentMediaItem?.mediaId,
                    playedIds = played,
                    allowNewCycle = true,
                    scores = scored.scores,
                    artistKeysById = artistKeysById,
                    bridgeIds = scored.bridgeIds,
                    mixStyle = if (radioMode) LibraryMixStyle.RADIO else LibraryMixStyle.BALANCED_EXPLORE
                )
                // Append rolling radio batches so the mix evolves as you listen instead of locking in
                // the entire library from one seed track or bloating queue persistence.
                val batchLimit = if (radioMode) LIBRARY_RADIO_BATCH_SIZE else LIBRARY_RANDOM_BATCH_SIZE
                val selectedIds = plan.songIds.take(batchLimit)
                if (selectedIds.isEmpty()) return@launch
                val rowsById = rows.associateBy { it.id }
                val additions = selectedIds.mapNotNull { id -> rowsById[id]?.let { row ->
                    val mime = when (row.path?.substringAfterLast('.')?.lowercase()) {
                        "opus", "opa", "ogg", "oga" -> "audio/ogg"
                        "mka", "mkv" -> "audio/x-matroska"
                        "flac" -> "audio/flac"
                        "mp3" -> "audio/mpeg"
                        "m4a", "m4b", "mp4" -> "audio/mp4"
                        else -> null
                    }
                    tokenizedQueueItem(MediaItem.Builder().setMediaId(id).setUri(row.uri).setMimeType(mime)
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(row.title).setArtist(row.artist)
                            .setAlbumTitle(row.album).setDurationMs(row.duration)
                            .setExtras(Bundle().apply { putBoolean("library_continuation", true) })
                            .setArtworkUri(row.artworkUri?.let(android.net.Uri::parse)?.takeIf { uri ->
                                uri.scheme != "file" || uri.path?.let { java.io.File(it).isFile } == true
                            } ?: chromahub.rhythm.app.infrastructure.provider.RhythmAlbumArtProvider.buildSongUri(
                                row.id, row.path, row.albumId, appSettings.isLosslessArtworkActive.value))
                            .build()).build())
                } }
                if (additions.isEmpty()) return@launch
                // Commit cycle progress only when usable additions exist. Queue restores,
                // paused selections and merely offered tracks do not count as listening.
                val nextPlayed = if (plan.startsNewCycle)
                    setOfNotNull(player.currentMediaItem?.mediaId).intersect(libraryIds) else played
                val resumeAtEnd = player.playbackState == Player.STATE_ENDED && player.playWhenReady
                snapAndCancelCrossfade()
                if (btVirtualOriginalQueue != null) {
                    if (plan.startsNewCycle && btVirtualHistory.size > 50) {
                        val compact = btVirtualHistory.takeLast(50).map { it.mediaItem } +
                            listOfNotNull(btVirtualOriginalQueue?.getOrNull(btVirtualCurrentOriginalIndex)) +
                            btVirtualUpcoming.map { it.mediaItem }
                        btVirtualOriginalQueue = compact
                        btVirtualCurrentOriginalIndex = 50
                        btVirtualHistory.clear()
                        btVirtualHistory.addAll(compact.take(50).mapIndexed { i, item -> BtVirtualQueueItem(item, i) })
                        btVirtualUpcoming.clear()
                        btVirtualUpcoming.addAll(compact.drop(51).mapIndexed { i, item -> BtVirtualQueueItem(item, i + 51) })
                    }
                    val existing = btVirtualOriginalQueue.orEmpty()
                    btVirtualOriginalQueue = existing + additions
                    btVirtualUpcoming.addAll(additions.mapIndexed { i, item -> BtVirtualQueueItem(item, existing.size + i) })
                    appSettings.setLibraryCyclePlayedIds(nextPlayed)
                    publishVirtualQueueState()
                    if (resumeAtEnd) btVirtualAdvance(bypassDebounce = true)
                } else {
                    val alreadyMutating = isMutatingBtVirtualQueue
                    isMutatingBtVirtualQueue = true
                    try {
                        if (plan.startsNewCycle) {
                            val snapshot = playbackQueueSnapshot()
                            val removableTokens = snapshot.items.take((snapshot.currentIndex - 50).coerceAtLeast(0))
                                .mapNotNull { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN) }.toSet()
                            val removable = (0 until player.mediaItemCount).filter { i ->
                                player.getMediaItemAt(i).mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN) in removableTokens
                            }
                            val ranges = mutableListOf<IntRange>()
                            for (i in removable) {
                                val last = ranges.lastOrNull()
                                if (last != null && i == last.last + 1) ranges[ranges.lastIndex] = last.first..i
                                else ranges.add(i..i)
                            }
                            for (range in ranges.asReversed()) player.removeMediaItems(range.first, range.last + 1)
                        }
                        val oldOrder = mutableListOf<Int>()
                        val timeline = player.currentTimeline
                        var index = timeline.getFirstWindowIndex(player.shuffleModeEnabled)
                        val visited = hashSetOf<Int>()
                        while (index != C.INDEX_UNSET && visited.add(index)) {
                            oldOrder.add(index)
                            index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
                        }
                        val insertion = player.mediaItemCount
                        player.addMediaItems(additions)
                        if (player.shuffleModeEnabled) {
                            (rhythmPlayerEngine.masterPlayer as? ExoPlayer)?.setShuffleOrder(
                                chromahub.rhythm.app.infrastructure.service.player.RhythmShuffleOrder(
                                    (oldOrder + (insertion until insertion + additions.size)).toIntArray()))
                        }
                        appSettings.setLibraryCyclePlayedIds(nextPlayed)
                        if (resumeAtEnd) {
                            player.seekToNextMediaItem()
                            player.prepare()
                        }
                    } finally { isMutatingBtVirtualQueue = alreadyMutating }
                    persistServiceQueue()
                }
                libraryContinuationActive = true
                Log.i(
                    TAG,
                    "Library continuation appended ${additions.size} tracks (mode=$mixMode, open=$useOpen, deezer=${appSettings.isDeezerRecommendationsActive}, lastFm=$useLastFm, matched=${scored.scores.size}, bridges=${scored.bridgeIds.size}, newCycle=${plan.startsNewCycle})"
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (e: Exception) { Log.e(TAG, "Unable to continue from device library; preserving queue", e) }
        }
    }

    private val pendingPlayNextTokens = mutableListOf<String>()
    private val originalQueueTokens = mutableListOf<String>()

    private fun consumePlayNextThrough(item: MediaItem?) {
        val consumed = pendingPlayNextTokens.indexOf(item?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN))
        if (consumed >= 0) pendingPlayNextTokens.subList(0, consumed + 1).clear()
    }

    /** All controller, notification and app shuffle changes operate on the real queue. */
    private fun setQueueShuffle(
        enabled: Boolean,
        force: Boolean = false,
        freshSelection: Boolean = false,
        preservePending: Boolean = false
    ) {
        val raw = rhythmPlayerEngine.masterPlayer as ExoPlayer
        val wasEnabled = if (btVirtualOriginalQueue != null) btVirtualOriginalShuffleMode else raw.shuffleModeEnabled
        if (!force && wasEnabled == enabled) return
        // A preloaded crossfade must not later restore an obsolete queue snapshot.
        snapAndCancelCrossfade()
        val snapshot = playbackQueueSnapshot()
        if (snapshot.currentIndex !in snapshot.items.indices) {
            raw.shuffleModeEnabled = enabled
            return
        }
        val tokens = snapshot.items.map { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty() }
        if ((!wasEnabled && !freshSelection) || originalQueueTokens.isEmpty()) {
            originalQueueTokens.clear()
            originalQueueTokens.addAll(tokens)
        }
        val plan = planQueueShuffle(
            tokens, snapshot.currentIndex, pendingPlayNextTokens,
            originalQueueTokens, enabled, freshSelection = freshSelection,
            preservePending = preservePending
        )
        val byToken = tokens.zip(snapshot.items).toMap()
        val ordered = plan.order.map(byToken::getValue)
        val current = plan.order.indexOf(tokens[snapshot.currentIndex])
        val alreadyMutating = isMutatingBtVirtualQueue
        isMutatingBtVirtualQueue = true
        try {
            if (btVirtualOriginalQueue != null) {
                btVirtualOriginalQueue = ordered
                btVirtualCurrentOriginalIndex = current
                btVirtualHistory.clear()
                btVirtualHistory.addAll(ordered.take(current).mapIndexed { i, item -> BtVirtualQueueItem(item, i) })
                btVirtualUpcoming.clear()
                btVirtualUpcoming.addAll(ordered.drop(current + 1).mapIndexed { i, item -> BtVirtualQueueItem(item, i + current + 1) })
                btVirtualOriginalShuffleMode = enabled
                raw.shuffleModeEnabled = enabled
            } else {
                chromahub.rhythm.app.infrastructure.service.player.applyQueueShuffleOrder(
                    raw, plan.order, enabled, appSettings.shuffleUsesExoplayer.value
                ) { raw.setShuffleOrder(chromahub.rhythm.app.infrastructure.service.player.RhythmShuffleOrder(it)) }
            }
            pendingPlayNextTokens.clear()
            pendingPlayNextTokens.addAll(plan.pending)
        } finally { isMutatingBtVirtualQueue = alreadyMutating }
        if (appSettings.shuffleModePersistence.value) appSettings.setSavedShuffleState(enabled)
        publishVirtualQueueState()
        persistServiceQueue()
        notifyBtVirtualCommands()
    }

    private fun enqueuePlayNext(items: List<MediaItem>, listPlayback: Boolean): Bundle {
        require(items.isNotEmpty())
        snapAndCancelCrossfade()
        val virtual = btVirtualOriginalQueue
        val original = virtual ?: List(player.mediaItemCount) { player.getMediaItemAt(it) }
        val current = if (virtual != null) btVirtualCurrentOriginalIndex else player.currentMediaItemIndex
        val currentIndex = current.takeIf { it in original.indices } ?: -1
        val order = if (virtual != null) {
            btVirtualHistory.map { it.originalIndex } +
                (if (currentIndex >= 0) listOf(currentIndex) else emptyList()) +
                btVirtualUpcoming.map { it.originalIndex }
        } else {
            val timeline = player.currentTimeline
            val result = mutableListOf<Int>()
            val visited = hashSetOf<Int>()
            var cursor = timeline.getFirstWindowIndex(player.shuffleModeEnabled)
            while (cursor != C.INDEX_UNSET && visited.add(cursor)) {
                result.add(cursor)
                cursor = timeline.getNextWindowIndex(cursor, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
            }
            result
        }
        val plan = planPlayNextInsertion(
            original.map { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN) },
            currentIndex, order, pendingPlayNextTokens, items.size, listPlayback
        )
        val usedTokens = currentQueueTokenSet()
        val additions = items.map { item ->
            var token: String
            do {
                val base = java.util.UUID.randomUUID().toString()
                token = if (listPlayback) LIST_PLAYBACK_TOKEN_PREFIX + base else base
            } while (!usedTokens.add(token))
            val extras = Bundle(item.mediaMetadata.extras ?: Bundle.EMPTY).apply {
                putString(PlayNextCommand.ENTRY_TOKEN, token)
                remove(PlayNextCommand.CONTEXT_AUTO_ADDED)
            }
            item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
        }
        val alreadyMutating = isMutatingBtVirtualQueue
        isMutatingBtVirtualQueue = true
        try {
            if (virtual != null) {
                val edited = original.toMutableList().apply { addAll(plan.insertionIndex, additions) }
                btVirtualOriginalQueue = edited
                fun remap(index: Int) = if (index >= plan.insertionIndex) index + additions.size else index
                btVirtualCurrentOriginalIndex = if (currentIndex >= 0) remap(currentIndex) else 0
                btVirtualHistory.clear()
                btVirtualHistory.addAll(plan.playbackOrder.take(plan.displayCurrentIndex.coerceAtLeast(0)).map { BtVirtualQueueItem(edited[it], it) })
                btVirtualUpcoming.clear()
                btVirtualUpcoming.addAll(plan.playbackOrder.drop(plan.displayCurrentIndex + 1).map { BtVirtualQueueItem(edited[it], it) })
            } else {
                player.addMediaItems(plan.insertionIndex, additions)
                if (player.shuffleModeEnabled && appSettings.shuffleUsesExoplayer.value) {
                    (rhythmPlayerEngine.masterPlayer as? ExoPlayer)?.setShuffleOrder(
                        chromahub.rhythm.app.infrastructure.service.player.RhythmShuffleOrder(plan.playbackOrder.toIntArray())
                    )
                } else {
                    val expectedTokens = plan.playbackOrder.map { idx ->
                        player.getMediaItemAt(idx).mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty()
                    }
                    val physical = MutableList(player.mediaItemCount) { i ->
                        player.getMediaItemAt(i).mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty()
                    }
                    if (physical != expectedTokens) {
                        expectedTokens.forEachIndexed { destination, entry ->
                            if (physical[destination] != entry) {
                                val from = physical.indexOf(entry)
                                if (from >= 0) {
                                    player.moveMediaItem(from, destination)
                                    physical.add(destination, physical.removeAt(from))
                                }
                            }
                        }
                    }
                    if (player.shuffleModeEnabled) {
                        (rhythmPlayerEngine.masterPlayer as? ExoPlayer)?.setShuffleOrder(
                            chromahub.rhythm.app.infrastructure.service.player.RhythmShuffleOrder(
                                IntArray(player.mediaItemCount) { it }
                            )
                        )
                    }
                }
            }
            pendingPlayNextTokens.clear()
            pendingPlayNextTokens.addAll(plan.remainingPending)
            if (!listPlayback) {
                pendingPlayNextTokens.addAll(additions.mapNotNull { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN) })
            }
        } finally {
            isMutatingBtVirtualQueue = alreadyMutating
        }
        if (virtual != null) {
            publishVirtualQueueState()
        }
        // Adding to a paused/active queue does not resume it or seek away from its current song.
        if (currentIndex == -1 || player.playbackState == Player.STATE_ENDED) {
            if (virtual != null) {
                btVirtualAdvance(bypassDebounce = true)
            } else {
                val firstAddedToken = additions.firstOrNull()?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
                val targetIndex = (0 until player.mediaItemCount).firstOrNull { i ->
                    player.getMediaItemAt(i).mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN) == firstAddedToken
                } ?: plan.insertionIndex.coerceIn(0, (player.mediaItemCount - 1).coerceAtLeast(0))
                player.seekToDefaultPosition(targetIndex)
                player.prepare()
            }
            player.play()
        } else if (player.playbackState == Player.STATE_IDLE) {
            // A restored/stopped queue can already have a current occurrence. Preparing
            // it is safe; seeking to the request and resuming would discard paused intent.
            player.prepare()
        }
        persistServiceQueue()
        return Bundle().apply {
            putBoolean(PlayNextCommand.VIRTUAL_QUEUE, virtual != null)
            putInt(PlayNextCommand.INSERTION_INDEX, plan.displayInsertionIndex)
            putInt(PlayNextCommand.CURRENT_INDEX, plan.displayCurrentIndex.coerceAtLeast(0))
        }
    }

    /** Append user-queued songs to the end of the real queue without disrupting Legacy Car Mode or active playback. */
    private fun enqueueAddToEnd(items: List<MediaItem>): Bundle {
        require(items.isNotEmpty())
        snapAndCancelCrossfade()
        val usedTokens = currentQueueTokenSet()
        val additions = items.map { item ->
            val cleanExtras = Bundle(item.mediaMetadata.extras ?: Bundle.EMPTY).apply {
                remove(PlayNextCommand.CONTEXT_AUTO_ADDED)
            }
            tokenizedQueueItem(
                item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(cleanExtras).build()).build(),
                usedTokens
            )
        }
        val virtual = btVirtualOriginalQueue
        val wasEmpty = if (virtual != null) virtual.isEmpty() else player.mediaItemCount == 0
        val wasEnded = player.playbackState == Player.STATE_ENDED
        val wasIdleAndEmpty = wasEmpty && player.playbackState == Player.STATE_IDLE
        val alreadyMutating = isMutatingBtVirtualQueue
        val insertionDisplayIndex: Int
        val currentDisplayIndex: Int
        isMutatingBtVirtualQueue = true
        try {
            if (virtual != null) {
                insertionDisplayIndex = btVirtualHistory.size + (if (btVirtualCurrentOriginalIndex in virtual.indices) 1 else 0) + btVirtualUpcoming.size
                currentDisplayIndex = btVirtualHistory.size
                val baseSize = virtual.size
                btVirtualOriginalQueue = virtual + additions
                btVirtualUpcoming.addAll(additions.mapIndexed { i, item -> BtVirtualQueueItem(item, baseSize + i) })
            } else {
                val oldOrder = mutableListOf<Int>()
                val timeline = player.currentTimeline
                var cursor = timeline.getFirstWindowIndex(player.shuffleModeEnabled)
                val visited = hashSetOf<Int>()
                while (cursor != C.INDEX_UNSET && visited.add(cursor)) {
                    oldOrder.add(cursor)
                    cursor = timeline.getNextWindowIndex(cursor, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
                }
                insertionDisplayIndex = oldOrder.size
                currentDisplayIndex = oldOrder.indexOf(player.currentMediaItemIndex).coerceAtLeast(0)
                val insertion = player.mediaItemCount
                (player as? RhythmForwardingPlayer)?.addMediaItemsRaw(additions) ?: player.addMediaItems(additions)
                if (player.shuffleModeEnabled) {
                    val newOrder = if (appSettings.shuffleUsesExoplayer.value) {
                        (oldOrder + (insertion until insertion + additions.size)).toIntArray()
                    } else {
                        IntArray(player.mediaItemCount) { it }
                    }
                    (rhythmPlayerEngine.masterPlayer as? ExoPlayer)?.setShuffleOrder(
                        chromahub.rhythm.app.infrastructure.service.player.RhythmShuffleOrder(newOrder)
                    )
                }
            }
            originalQueueTokens.addAll(additions.mapNotNull { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN) })
        } finally {
            isMutatingBtVirtualQueue = alreadyMutating
        }
        if (virtual != null) {
            publishVirtualQueueState()
        }
        if (wasEmpty || wasEnded) {
            if (virtual != null) {
                btVirtualAdvance(bypassDebounce = true)
            } else if (wasEnded && !wasEmpty) {
                player.seekToNextMediaItem()
                player.prepare()
            } else {
                player.seekToDefaultPosition(0)
                player.prepare()
            }
            if (wasIdleAndEmpty || wasEnded) player.play()
        } else if (player.playbackState == Player.STATE_IDLE) {
            player.prepare()
        }
        persistServiceQueue()
        return Bundle().apply {
            putBoolean(PlayNextCommand.VIRTUAL_QUEUE, virtual != null)
            putInt(PlayNextCommand.INSERTION_INDEX, insertionDisplayIndex)
            putInt(PlayNextCommand.CURRENT_INDEX, currentDisplayIndex)
        }
    }

    /** Clear the service-owned queue in one command, without rebuilding its AVRCP view. */
    private fun clearQueueExceptCurrent() {
        val keep = player.currentMediaItem?.let(::canonicalizeMediaItem) ?: return
        snapAndCancelCrossfade()
        queueClearedByUser = true
        libraryContinuationJob?.cancel()
        libraryContinuationActive = false
        pendingPlayNextTokens.clear()
        originalQueueTokens.clear()
        isMutatingBtVirtualQueue = true
        try {
            if (btVirtualOriginalQueue != null) {
                btVirtualOriginalQueue = listOf(keep)
                btVirtualCurrentOriginalIndex = 0
                btVirtualHistory.clear()
                btVirtualUpcoming.clear()
                lastBtVirtualQueueMoveMs = 0L
            }
            for (range in chromahub.rhythm.app.util.clearQueueRemovalRanges(
                    player.mediaItemCount, player.currentMediaItemIndex)) {
                player.removeMediaItems(range.first, range.last + 1)
            }
        } finally { isMutatingBtVirtualQueue = false }
        publishVirtualQueueState()
        persistServiceQueue()
        notifyBtVirtualCommands()
        Log.i("RhythmPlayback", "Queue cleared; current occurrence, position and play state retained")
    }

    private var transportGeneration = 0L

    private fun observeDeviceResume() {
        val routes = appSettings.currentExternalAudioRoute
        val policy = DeviceResumePolicy(routes.value)
        serviceScope.launch {
            routes.collectLatest { route ->
                if (!policy.routeChanged(route)) return@collectLatest
                val generation = transportGeneration
                Log.i("RhythmPlayback", "Selected external output changed; autoResume=${appSettings.resumeOnDeviceReconnect.value}")
                if (!appSettings.resumeOnDeviceReconnect.value) return@collectLatest
                delay(750) // Let the audio route and any car transport command settle first.
                val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (route != routes.value || generation != transportGeneration ||
                    !appSettings.resumeOnDeviceReconnect.value || player.playWhenReady ||
                    appSettings.rhythmGuardTimeoutUntilMs.value > System.currentTimeMillis() ||
                    audio.mode != AudioManager.MODE_NORMAL || audio.isMusicActive ||
                    (appSettings.stopPlaybackOnZeroVolume.value && appSettings.useSystemVolume.value &&
                        audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0)) {
                    Log.i("RhythmPlayback", "Device resume skipped: playback, command, route or playback guard changed")
                    return@collectLatest
                }
                if (player.mediaItemCount == 0) {
                    val saved = try { savedPlaybackForResumption() } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("RhythmPlayback", "Saved queue unavailable for device resume", e)
                        null
                    } ?: return@collectLatest
                    if (route != routes.value || generation != transportGeneration ||
                        !appSettings.resumeOnDeviceReconnect.value || player.mediaItemCount != 0 ||
                        appSettings.rhythmGuardTimeoutUntilMs.value > System.currentTimeMillis() ||
                        audio.mode != AudioManager.MODE_NORMAL || audio.isMusicActive ||
                        (appSettings.stopPlaybackOnZeroVolume.value && appSettings.useSystemVolume.value &&
                            audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0)) return@collectLatest
                    player.shuffleModeEnabled = appSettings.shuffleModePersistence.value && appSettings.savedShuffleState.value
                    player.repeatMode = if (appSettings.repeatModePersistence.value) {
                        when (appSettings.savedRepeatMode.value) {
                            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ONE
                            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ALL
                            else -> Player.REPEAT_MODE_OFF
                        }
                    } else {
                        Player.REPEAT_MODE_OFF
                    }
                    player.setMediaItems(saved.mediaItems, saved.startIndex, saved.startPositionMs)
                }
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
                Log.i("RhythmPlayback", "Device resume: play requested")
                player.play()
            }
        }
    }

    private suspend fun savedPlaybackForResumption(): MediaSession.MediaItemsWithStartPosition? {
        if (!appSettings.queuePersistenceEnabled.value) return null
        val ids = appSettings.savedQueue.value.toList()
        val index = appSettings.savedQueueIndex.value
        val position = appSettings.savedPlaybackPosition.value
        if (ids.isEmpty() || index !in ids.indices) return null
        val songs = withContext(Dispatchers.IO) { serviceMusicRepository.getSongsByIds(ids) }
        val restored = restorePlaybackOccurrences(ids, index, position, songs.associateBy { it.id }) ?: return null
        val items = restored.items.map { it.toSessionItem() }
        return MediaSession.MediaItemsWithStartPosition(
            restoredQueueItems(items, appSettings.savedPlaybackQueueFor(ids), appSettings.shuffleModePersistence.value),
            restored.index, restored.positionMs)
    }

    private fun Song.toSessionItem(): MediaItem = MediaItem.Builder().setMediaId(id).setUri(uri)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(artist)
            .setAlbumTitle(album).setArtworkUri(artworkUri).setDurationMs(duration)
            .setIsPlayable(true).setIsBrowsable(false).build()).build()

    // Media3 follows a successful play/prepare-from-search with a playlist setter.
    // For an empty search on a live queue only its subsequent prepare/play should run.
    // Object identity keeps this in-process marker distinct from any controller-supplied item.
    private val keepVoiceQueue = MediaItem.Builder().build()

    private suspend fun searchVoiceCatalog(search: VoiceSearch): List<MediaItem> = withContext(Dispatchers.IO) {
        val songs = if (appSettings.appMode.value == "STREAMING") {
            search.streamingMatches(StreamingMusicModule.provideStreamingMusicRepository(applicationContext),
                appSettings.offlineMode.value)
        } else {
            val rows = playableDeviceLibrary()
            search.localMatches(rows) { name ->
                val dao = RhythmDatabase.getInstance(applicationContext).playlistDao()
                val match = dao.getAllPlaylists().voiceMatch(name) { it.name }
                if (match == null) emptyList() else {
                    val byId = rows.associateBy { it.id }
                    dao.getSongIdsForPlaylist(match.id).mapNotNull(byId::get)
                }
            }.map { it.toSong() }
        }
        songs.map { it.toSessionItem() }
    }

    private fun applySavedPlaybackModes() {
        player.shuffleModeEnabled = appSettings.shuffleModePersistence.value && appSettings.savedShuffleState.value
        player.repeatMode = if (appSettings.repeatModePersistence.value) {
            when (appSettings.savedRepeatMode.value) {
                Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ONE
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ALL
                else -> Player.REPEAT_MODE_OFF
            }
        } else {
            Player.REPEAT_MODE_OFF
        }
    }

    private fun promoteBeforePlayback() {
        if (!foregroundPromotion.shouldAttemptBeforePlayback(
                playWhenReady = player.playWhenReady,
                mediaItemCount = player.mediaItemCount,
                blockedByListeningLimit = appSettings.rhythmGuardTimeoutUntilMs.value > System.currentTimeMillis()
            )) return
        // The engine owns audio focus and requests it synchronously on playWhenReady.
        // Android 15+ requires a foreground service before that request when the UI is hidden.
        // Do this only for playback starts, never for Media3's lyric/notification wakeups.
        val item = player.currentMediaItem
        val canonical = serviceBtCanonicalSong?.takeIf { it.id == item?.mediaId }
        startForegroundWithNotification(
            canonical?.title ?: item?.mediaMetadata?.title?.toString()
                ?: getString(chromahub.rhythm.app.R.string.service_rhythm_music),
            canonical?.artist ?: item?.mediaMetadata?.artist?.toString().orEmpty())
    }

    /** Switch only for an explicit queue replacement; never send MA sentinel URIs to ExoPlayer. */
    private fun switchMusicSource(items: List<MediaItem>): Boolean {
        if (items.isEmpty()) return false
        val native = items.any(MusicAssistantPlayer::isMusicAssistant)
        require(!native || items.all(MusicAssistantPlayer::isMusicAssistant)) { "Mixed local/server queues are not supported" }
        if (native == (musicAssistantPlayer != null) && musicAssistantPlayer?.isReleased != true) return false
        libraryContinuationJob?.cancel()
        btCollapseJob?.cancel()
        if (::transitionController.isInitialized) transitionController.cancelPendingTransition()
        restoreQueueFromBtVirtual()
        val old = player
        old.pause()
        playerListener?.let(old::removeListener)
        updateExternalAudioEffectSession(0)
        if (native) {
            rhythmPlayerEngine.masterPlayer.stop()
            musicAssistantPlayer = MusicAssistantPlayer(this,
                foreground = { startForegroundWithNotification(getString(chromahub.rhythm.app.R.string.service_rhythm_music), "Music Assistant") },
                audioSession = { id, opened ->
                    if (opened) {
                        updateExternalAudioEffectSession(id)
                        serviceScope.launch { initializeAudioEffects() }
                    } else {
                        // The sink waits for teardown before releasing AudioTrack.
                        kotlinx.coroutines.runBlocking {
                            audioEffectsInitMutex.withLock {
                                if (currentAudioEffectsSessionId == id) {
                                    equalizer?.release(); equalizer = null
                                    currentAudioEffectsSessionId = 0; audioEffectsInitialized = false
                                }
                                if (externalAudioEffectSessionId == id) updateExternalAudioEffectSession(0)
                            }
                        }
                    }
                })
        } else {
            musicAssistantPlayer?.release()
            musicAssistantPlayer = null
        }
        player = wrapPlayer(musicAssistantPlayer ?: rhythmPlayerEngine.masterPlayer)
        playerListener?.let(player::addListener)
        appSettings.recordSelectionPlaybackIntent(player.playWhenReady)
        appSettings.recordSelectionPlaybackActivity(player.isPlaying)
        mediaSession?.player = player
        notificationLyricGate.invalidatePostedNotification()
        reconcileMediaDisplayLyricsLoop()
        pendingPlayNextTokens.clear()
        return true
    }

    private fun wrapPlayer(rawPlayer: Player): Player = RhythmForwardingPlayer(rawPlayer)

    private inner class RhythmForwardingPlayer(rawPlayer: Player) : ForwardingPlayer(rawPlayer) {
        private val injectionListeners = java.util.concurrent.CopyOnWriteArrayList<Player.Listener>()
        private val metadataListenerBridges = java.util.IdentityHashMap<Player.Listener, Player.Listener>()
        private var ownedMetadataReplacement: OwnedMetadataReplacement? = null
        @Volatile private var injectedTitle: CharSequence? = null
        @Volatile private var injectedArtist: CharSequence? = null
        @Volatile private var injectedAlbum: CharSequence? = null
        @Volatile private var injectedMediaId: String? = null
        @Volatile private var injectedEntryToken: String? = null

        override fun addListener(listener: Player.Listener) {
            if (metadataListenerBridges.containsKey(listener)) return
            injectionListeners.addIfAbsent(listener)
            val bridge = OwnedMetadataListener(listener, super.getCurrentTimeline(),
                { ownedMetadataReplacement }, { this })
            metadataListenerBridges[listener] = bridge
            super.addListener(bridge)
        }

        override fun removeListener(listener: Player.Listener) {
            injectionListeners.remove(listener)
            super.removeListener(metadataListenerBridges.remove(listener) ?: listener)
        }

        override fun setPlaybackParameters(playbackParameters: androidx.media3.common.PlaybackParameters) {
            if (musicAssistantPlayer != null) {
                super.setPlaybackParameters(playbackParameters)
                return
            }
            appSettings.setPlaybackRate(playbackParameters.speed, playbackParameters.pitch)
            rhythmPlayerEngine.applyPlaybackRate(appSettings.playbackRate.value)
        }

        override fun setPlaybackSpeed(speed: Float) {
            if (musicAssistantPlayer != null) {
                super.setPlaybackSpeed(speed)
                return
            }
            appSettings.setPlaybackSpeed(speed)
            rhythmPlayerEngine.applyPlaybackRate(appSettings.playbackRate.value)
        }

        override fun play() {
            transportGeneration++
            Log.i("RhythmPlayback", "PLAY from ${mediaSession?.controllerForCurrentRequest?.packageName ?: "service"}; autoResume=${appSettings.resumeOnDeviceReconnect.value}")
            promoteBeforePlayback()
            super.play()
        }

        override fun pause() {
            transportGeneration++
            Log.i("RhythmPlayback", "PAUSE from ${mediaSession?.controllerForCurrentRequest?.packageName ?: "service"}")
            super.pause()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (!isMutatingBtVirtualQueue) {
                transportGeneration++
                if (playWhenReady) promoteBeforePlayback()
            }
            super.setPlayWhenReady(playWhenReady)
        }

        override fun stop() {
            transportGeneration++
            super.stop()
        }

        override fun getMediaMetadata(): androidx.media3.common.MediaMetadata {
            val base = super.getMediaMetadata()
            val title = injectedTitle ?: return base
            val currentItem = super.getCurrentMediaItem()
            val expectedMediaId = injectedMediaId
            if (expectedMediaId != null && currentItem?.mediaId != expectedMediaId) {
                return base
            }
            val expectedToken = injectedEntryToken
            val currentToken = currentItem?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
            if (!expectedToken.isNullOrBlank() && !currentToken.isNullOrBlank() && currentToken != expectedToken) {
                return base
            }
            return base.buildUpon()
                .setTitle(title)
                .setArtist(injectedArtist ?: base.artist)
                .setAlbumTitle(injectedAlbum ?: base.albumTitle)
                .setExtras(serviceBtCanonicalSong?.takeIf { it.id == currentItem?.mediaId }
                    ?.let { buildServiceBtCanonicalMetadataExtras(it, base.extras) } ?: base.extras)
                .build()
        }

        override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
            if (musicAssistantPlayer != null || isMutatingBtVirtualQueue || restoringSavedQueue) {
                super.setShuffleModeEnabled(shuffleModeEnabled)
            } else {
                setQueueShuffle(shuffleModeEnabled)
            }
        }

        override fun getRepeatMode(): Int =
            if (btVirtualOriginalQueue != null && btVirtualQueueActive()) {
                btVirtualOriginalRepeatMode
            } else {
                super.getRepeatMode()
            }

        override fun setRepeatMode(repeatMode: Int) {
            if (btVirtualOriginalQueue == null || !btVirtualQueueActive() || isMutatingBtVirtualQueue) {
                super.setRepeatMode(repeatMode)
                return
            }

            val safeMode = when (repeatMode) {
                Player.REPEAT_MODE_OFF,
                Player.REPEAT_MODE_ONE,
                Player.REPEAT_MODE_ALL -> repeatMode

                else -> Player.REPEAT_MODE_OFF
            }
            if (btVirtualOriginalRepeatMode == safeMode) return

            btVirtualOriginalRepeatMode = safeMode
            if (appSettings.repeatModePersistence.value) {
                appSettings.setSavedRepeatMode(safeMode)
            }
            injectionListeners.forEach { it.onRepeatModeChanged(safeMode) }
            notifyBtCommandsChanged()
            Log.d(TAG, "Legacy car mode: effective repeat mode changed to $safeMode")
        }

        fun injectLyricMetadata(title: CharSequence?, artist: CharSequence?, mediaId: String? = super.getCurrentMediaItem()?.mediaId, album: CharSequence? = null) {
            injectedAlbum = album
            injectedTitle = title
            injectedArtist = artist
            injectedMediaId = mediaId
            injectedEntryToken = super.getCurrentMediaItem()?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
            val md = getMediaMetadata()
            injectionListeners.forEach { it.onMediaMetadataChanged(md) }
        }

        fun clearLyricMetadata() {
            if (injectedTitle == null && injectedArtist == null && injectedMediaId == null && injectedEntryToken == null) return
            injectedTitle = null
            injectedArtist = null
            injectedAlbum = null
            injectedMediaId = null
            injectedEntryToken = null
            val md = getMediaMetadata()
            injectionListeners.forEach { it.onMediaMetadataChanged(md) }
        }

        /**
         * Replaces metadata without treating the service-owned lyric update as an external queue
         * edit. The normal override must continue restoring the real queue for app/controller
         * edits while legacy car mode exposes its temporary single-item queue.
         */
        fun replaceLyricMetadata(index: Int, mediaItem: MediaItem) {
            val current = super.getMediaItemAt(index)
            val updated = tokenizedQueueItem(mediaItem)
            if (current == updated) return
            ownedMetadataReplacement = OwnedMetadataReplacement(index, current, updated)
            isApplyingOwnedMetadataReplacement = true
            try {
                // Keep the Android16 metadata replacement used by AVRCP. Its public
                // metadata callback still fires, but it must not republish a full
                // multi-thousand-item queue to SystemUI for each lyric line.
                super.replaceMediaItem(index, updated)
            } finally {
                isApplyingOwnedMetadataReplacement = false
                ownedMetadataReplacement = null
            }
        }

        fun addMediaItemsRaw(mediaItems: List<MediaItem>) {
            super.addMediaItems(mediaItems)
        }

        /**
         * Queue edits originate from the app's normal controller. Restore the real playlist
         * before forwarding one so adding, removing, or reordering while legacy mode is on
         * never applies to the temporary single-item AVRCP view.
         */
        private fun restoreBeforeExternalQueueMutation() {
            if (!isMutatingBtVirtualQueue && btVirtualOriginalQueue != null) {
                restoreQueueFromBtVirtual()
            }
        }

        private fun mapCollapsedIndex(index: Int): Int {
            val virtual = btVirtualOriginalQueue ?: return index
            if (isMutatingBtVirtualQueue) return index
            return if (index == 0 && btVirtualCurrentOriginalIndex in virtual.indices) {
                btVirtualCurrentOriginalIndex
            } else {
                index.coerceIn(0, (virtual.size - 1).coerceAtLeast(0))
            }
        }

        private fun capturePreservedPending(mediaItems: List<MediaItem>): List<MediaItem> {
            if (isMutatingBtVirtualQueue || musicAssistantPlayer != null) return emptyList()
            val extras = mediaItems.firstOrNull()?.mediaMetadata?.extras
            if (extras?.getBoolean(PlayNextCommand.RESTORED_TRAVERSAL) == true) return emptyList()
            if (extras?.getBoolean(PlayNextCommand.PRESERVE_PENDING) != true) return emptyList()
            if (pendingPlayNextTokens.isEmpty()) return emptyList()
            val snapshot = playbackQueueSnapshot()
            if (snapshot.items.isEmpty() || snapshot.currentIndex !in snapshot.items.indices) return emptyList()
            val tokens = snapshot.items.map { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty() }
            val remaining = remainingPlayNext(tokens, snapshot.currentIndex, pendingPlayNextTokens)
            if (remaining.isEmpty()) return emptyList()
            val byToken = tokens.zip(snapshot.items).toMap()
            return remaining.mapNotNull { byToken[it]?.let(::canonicalizeMediaItem) }
        }

        private inline fun replaceQueueWithSavedTraversal(
            mediaItems: List<MediaItem>,
            startIndex: Int = 0,
            replace: (List<MediaItem>, Int) -> Unit
        ) {
            if (!isMutatingBtVirtualQueue) transportGeneration++
            // Music Assistant owns its own occurrence IDs, ordering and shuffle command.
            if (musicAssistantPlayer != null) { replace(mediaItems, startIndex); return }
            val internalMutation = isMutatingBtVirtualQueue
            if (internalMutation) {
                val usedTokens = HashSet<String>()
                replace(mediaItems.map { tokenizedQueueItem(it, usedTokens) }, startIndex)
                return
            }
            snapAndCancelCrossfade()
            val preservedPendingItems = capturePreservedPending(mediaItems)
            restoreBeforeExternalQueueMutation()
            val extras = mediaItems.firstOrNull()?.mediaMetadata?.extras
            val restored = extras?.getBoolean(PlayNextCommand.RESTORED_TRAVERSAL) == true
            val requestedShuffle = if (extras?.containsKey(PlayNextCommand.REQUESTED_SHUFFLE) == true)
                extras.getBoolean(PlayNextCommand.REQUESTED_SHUFFLE) else shuffleModeEnabled
            val usedTokens = HashSet<String>()
            val preservedClean = preservedPendingItems.map { item ->
                val clean = Bundle(item.mediaMetadata.extras ?: Bundle.EMPTY).apply {
                    remove(PlayNextCommand.RESTORED_TRAVERSAL)
                    remove(PlayNextCommand.REQUESTED_SHUFFLE)
                    remove(PlayNextCommand.RESTORED_PENDING)
                    remove(PlayNextCommand.RESTORED_ORIGINAL)
                    remove(PlayNextCommand.PRESERVE_PENDING)
                    remove(PlayNextCommand.CONTEXT_AUTO_ADDED)
                }
                tokenizedQueueItem(item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(clean).build()).build(), usedTokens)
            }
            val baseItems = mediaItems.map { item ->
                val clean = Bundle(item.mediaMetadata.extras ?: Bundle.EMPTY).apply {
                    remove(PlayNextCommand.RESTORED_TRAVERSAL)
                    remove(PlayNextCommand.REQUESTED_SHUFFLE)
                    remove(PlayNextCommand.RESTORED_PENDING)
                    remove(PlayNextCommand.RESTORED_ORIGINAL)
                    remove(PlayNextCommand.PRESERVE_PENDING)
                }
                tokenizedQueueItem(item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(clean).build()).build(), usedTokens)
            }
            val safeStart = startIndex.coerceIn(0, (baseItems.size - 1).coerceAtLeast(0))
            val items = if (preservedClean.isNotEmpty() && baseItems.isNotEmpty()) {
                val insertAt = (safeStart + 1).coerceAtMost(baseItems.size)
                baseItems.take(insertAt) + preservedClean + baseItems.drop(insertAt)
            } else {
                baseItems
            }
            val preservedTokens = preservedClean.mapNotNull { it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN) }
            val previousRestoring = restoringSavedQueue
            val previousMutating = isMutatingBtVirtualQueue
            if (restored) restoringSavedQueue = true
            isMutatingBtVirtualQueue = true
            try {
                replace(items, safeStart)
                val tokens = items.map { it.mediaMetadata.extras!!.getString(PlayNextCommand.ENTRY_TOKEN)!! }
                originalQueueTokens.clear()
                originalQueueTokens.addAll(if (restored)
                    extras?.getStringArrayList(PlayNextCommand.RESTORED_ORIGINAL).orEmpty().ifEmpty { tokens }
                    else tokens)
                if (restored) {
                    val raw = rhythmPlayerEngine.masterPlayer as ExoPlayer
                    // Persisted traversal is already shuffled. Never shuffle it a second time.
                    raw.setShuffleOrder(chromahub.rhythm.app.infrastructure.service.player.RhythmShuffleOrder(IntArray(items.size) { it }))
                    raw.shuffleModeEnabled = requestedShuffle
                    pendingPlayNextTokens.clear()
                    pendingPlayNextTokens.addAll(remainingPlayNext(tokens, raw.currentMediaItemIndex,
                        extras?.getStringArrayList(PlayNextCommand.RESTORED_PENDING).orEmpty()))
                } else {
                    pendingPlayNextTokens.clear()
                    pendingPlayNextTokens.addAll(preservedTokens)
                    if (!requestedShuffle) {
                        (rhythmPlayerEngine.masterPlayer as ExoPlayer).shuffleModeEnabled = false
                    } else if (items.isNotEmpty()) {
                        // Starting a shuffled context has no played prefix yet: every other
                        // occurrence belongs after the explicitly selected starting song
                        // (and any preserved user-queued Play Next requests stay pinned right after it).
                        setQueueShuffle(
                            requestedShuffle,
                            force = true,
                            freshSelection = true,
                            preservePending = preservedTokens.isNotEmpty()
                        )
                    }
                }
            } finally {
                isMutatingBtVirtualQueue = previousMutating
                restoringSavedQueue = previousRestoring
            }
            persistServiceQueue()
        }

        override fun setMediaItems(mediaItems: List<MediaItem>) {
            if (!isMutatingBtVirtualQueue && switchMusicSource(mediaItems)) { player.setMediaItems(mediaItems); return }
            if (!isMutatingBtVirtualQueue) {
                libraryContinuationActive = false
                queueClearedByUser = false
                libraryContinuationJob?.cancel()
            }
            replaceQueueWithSavedTraversal(mediaItems, startIndex = 0) { items, _ -> super.setMediaItems(items) }
        }

        override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
            if (!isMutatingBtVirtualQueue && switchMusicSource(mediaItems)) { player.setMediaItems(mediaItems, resetPosition); return }
            if (!isMutatingBtVirtualQueue) {
                libraryContinuationActive = false
                queueClearedByUser = false
                libraryContinuationJob?.cancel()
            }
            replaceQueueWithSavedTraversal(mediaItems, startIndex = 0) { items, _ -> super.setMediaItems(items, resetPosition) }
        }

        override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
            if (mediaItems.singleOrNull() === keepVoiceQueue) return
            if (!isMutatingBtVirtualQueue && switchMusicSource(mediaItems)) { player.setMediaItems(mediaItems, startIndex, startPositionMs); return }
            if (!isMutatingBtVirtualQueue) {
                libraryContinuationActive = false
                queueClearedByUser = false
                libraryContinuationJob?.cancel()
            }
            replaceQueueWithSavedTraversal(mediaItems, startIndex = startIndex) { items, resolvedStart ->
                super.setMediaItems(items, resolvedStart, startPositionMs)
            }
        }

        override fun setMediaItem(mediaItem: MediaItem) {
            if (!isMutatingBtVirtualQueue && switchMusicSource(listOf(mediaItem))) { player.setMediaItem(mediaItem); return }
            if (!isMutatingBtVirtualQueue) {
                libraryContinuationActive = false
                queueClearedByUser = false
                libraryContinuationJob?.cancel()
            }
            replaceQueueWithSavedTraversal(listOf(mediaItem), startIndex = 0) { items, resolvedStart ->
                if (items.size == 1) super.setMediaItem(items.single())
                else super.setMediaItems(items, resolvedStart, 0L)
            }
        }

        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
            if (mediaItem === keepVoiceQueue) return
            if (!isMutatingBtVirtualQueue && switchMusicSource(listOf(mediaItem))) { player.setMediaItem(mediaItem, startPositionMs); return }
            if (!isMutatingBtVirtualQueue) {
                libraryContinuationActive = false
                queueClearedByUser = false
                libraryContinuationJob?.cancel()
            }
            replaceQueueWithSavedTraversal(listOf(mediaItem), startIndex = 0) { items, resolvedStart ->
                if (items.size == 1) super.setMediaItem(items.single(), startPositionMs)
                else super.setMediaItems(items, resolvedStart, startPositionMs)
            }
        }

        override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) {
            if (!isMutatingBtVirtualQueue && switchMusicSource(listOf(mediaItem))) { player.setMediaItem(mediaItem, resetPosition); return }
            if (!isMutatingBtVirtualQueue) {
                libraryContinuationActive = false
                queueClearedByUser = false
                libraryContinuationJob?.cancel()
            }
            replaceQueueWithSavedTraversal(listOf(mediaItem), startIndex = 0) { items, resolvedStart ->
                if (items.size == 1) super.setMediaItem(items.single(), resetPosition)
                else super.setMediaItems(items, resolvedStart, 0L)
            }
        }

        override fun addMediaItem(mediaItem: MediaItem) {
            if (!isMutatingBtVirtualQueue && musicAssistantPlayer == null && btVirtualOriginalQueue != null) {
                enqueueAddToEnd(listOf(mediaItem))
                return
            }
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            restoreBeforeExternalQueueMutation()
            super.addMediaItem(tokenizedQueueItem(mediaItem, currentQueueTokenSet()))
        }

        override fun addMediaItem(index: Int, mediaItem: MediaItem) {
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            val tokenized = tokenizedQueueItem(mediaItem, currentQueueTokenSet())
            if (insertIntoBtVirtualQueue(index, listOf(tokenized))) return
            val resolvedIndex = resolveLegacyQueueInsertionIndex(
                requestedIndex = index,
                legacyQueueCollapsed = !isMutatingBtVirtualQueue &&
                    btVirtualOriginalQueue != null,
                currentOriginalIndex = btVirtualCurrentOriginalIndex,
                originalQueueSize = btVirtualOriginalQueue?.size ?: 0
            )
            restoreBeforeExternalQueueMutation()
            super.addMediaItem(resolvedIndex, tokenized)
        }

        override fun addMediaItems(mediaItems: List<MediaItem>) {
            if (mediaItems.isEmpty()) return
            if (!isMutatingBtVirtualQueue && musicAssistantPlayer == null && btVirtualOriginalQueue != null) {
                enqueueAddToEnd(mediaItems)
                return
            }
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            restoreBeforeExternalQueueMutation()
            val used = currentQueueTokenSet()
            super.addMediaItems(mediaItems.map { tokenizedQueueItem(it, used) })
        }

        override fun addMediaItems(index: Int, mediaItems: List<MediaItem>) {
            if (mediaItems.isEmpty()) return
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            val used = currentQueueTokenSet()
            val tokenized = mediaItems.map { tokenizedQueueItem(it, used) }
            if (insertIntoBtVirtualQueue(index, tokenized)) return
            val resolvedIndex = resolveLegacyQueueInsertionIndex(
                requestedIndex = index,
                legacyQueueCollapsed = !isMutatingBtVirtualQueue &&
                    btVirtualOriginalQueue != null,
                currentOriginalIndex = btVirtualCurrentOriginalIndex,
                originalQueueSize = btVirtualOriginalQueue?.size ?: 0
            )
            restoreBeforeExternalQueueMutation()
            super.addMediaItems(resolvedIndex, tokenized)
        }

        override fun moveMediaItem(currentIndex: Int, newIndex: Int) {
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            val mappedCurrent = mapCollapsedIndex(currentIndex)
            val mappedNew = mapCollapsedIndex(newIndex)
            restoreBeforeExternalQueueMutation()
            super.moveMediaItem(mappedCurrent, mappedNew)
        }

        override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) {
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            val mappedFrom = mapCollapsedIndex(fromIndex)
            val mappedTo = if (!isMutatingBtVirtualQueue && btVirtualOriginalQueue != null && toIndex == fromIndex + 1) mappedFrom + 1 else mapCollapsedIndex(toIndex)
            val mappedNew = mapCollapsedIndex(newIndex)
            restoreBeforeExternalQueueMutation()
            super.moveMediaItems(mappedFrom, mappedTo, mappedNew)
        }

        override fun replaceMediaItem(index: Int, mediaItem: MediaItem) {
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            val mappedIndex = mapCollapsedIndex(index)
            restoreBeforeExternalQueueMutation()
            super.replaceMediaItem(mappedIndex, tokenizedQueueItem(mediaItem))
        }

        override fun replaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>) {
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            val mappedFrom = mapCollapsedIndex(fromIndex)
            val mappedTo = if (!isMutatingBtVirtualQueue && btVirtualOriginalQueue != null && toIndex == fromIndex + 1) mappedFrom + 1 else mapCollapsedIndex(toIndex)
            restoreBeforeExternalQueueMutation()
            val used = currentQueueTokenSet()
            super.replaceMediaItems(mappedFrom, mappedTo, mediaItems.map { tokenizedQueueItem(it, used) })
        }

        override fun removeMediaItem(index: Int) {
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            val mappedIndex = mapCollapsedIndex(index)
            restoreBeforeExternalQueueMutation()
            super.removeMediaItem(mappedIndex)
        }

        override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
            if (!isMutatingBtVirtualQueue) snapAndCancelCrossfade()
            val mappedFrom = mapCollapsedIndex(fromIndex)
            val mappedTo = if (!isMutatingBtVirtualQueue && btVirtualOriginalQueue != null && toIndex == fromIndex + 1) mappedFrom + 1 else mapCollapsedIndex(toIndex)
            restoreBeforeExternalQueueMutation()
            super.removeMediaItems(mappedFrom, mappedTo)
        }

        override fun clearMediaItems() {
            if (!isMutatingBtVirtualQueue) {
                transportGeneration++
                snapAndCancelCrossfade()
                pendingPlayNextTokens.clear()
                originalQueueTokens.clear()
                appSettings.clearSavedQueue()
                libraryContinuationActive = false
                queueClearedByUser = false
                libraryContinuationJob?.cancel()
            }
            restoreBeforeExternalQueueMutation()
            super.clearMediaItems()
        }

        override fun getAvailableCommands(): Player.Commands {
            val base = super.getAvailableCommands()
            if (!btVirtualQueueActive()) return base
            val builder = base.buildUpon()
            val canAdvance = btVirtualUpcoming.isNotEmpty() ||
                (btVirtualOriginalRepeatMode == Player.REPEAT_MODE_ALL &&
                    (btVirtualHistory.isNotEmpty() || super.getCurrentMediaItem() != null))
            val canStepBack = btVirtualHistory.isNotEmpty() ||
                (btVirtualOriginalRepeatMode == Player.REPEAT_MODE_ALL && btVirtualUpcoming.isNotEmpty())
            if (canAdvance) {
                builder.add(Player.COMMAND_SEEK_TO_NEXT)
                builder.add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            }
            if (canStepBack) {
                builder.add(Player.COMMAND_SEEK_TO_PREVIOUS)
                builder.add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            }
            return builder.build()
        }

        fun notifyBtCommandsChanged() {
            val cmds = getAvailableCommands()
            injectionListeners.forEach { it.onAvailableCommandsChanged(cmds) }
        }

        override fun seekToNext() {
            if (btVirtualQueueActive() && btVirtualAdvance()) return
            if (!skipWithCrossfade(toNext = true)) super.seekToNext()
        }

        override fun seekToNextMediaItem() {
            if (btVirtualQueueActive() && btVirtualAdvance()) return
            if (!skipWithCrossfade(toNext = true)) super.seekToNextMediaItem()
        }

        override fun seekToPrevious() {
            val hasVirtualPrev = btVirtualHistory.isNotEmpty() ||
                (btVirtualOriginalRepeatMode == Player.REPEAT_MODE_ALL && btVirtualUpcoming.isNotEmpty())
            if (btVirtualQueueActive() && hasVirtualPrev) {
                if (currentPosition > 3000L) { seekTo(0); return }
                if (btVirtualPrevious()) return
            }
            if (!skipWithCrossfade(toNext = false)) super.seekToPrevious()
        }

        override fun seekToPreviousMediaItem() {
            if (btVirtualQueueActive() && btVirtualPrevious()) return
            if (!skipWithCrossfade(toNext = false)) super.seekToPreviousMediaItem()
        }


            override fun seekToDefaultPosition(mediaItemIndex: Int) {
                if (!btVirtualQueueActive() && !isMutatingBtVirtualQueue && mediaItemIndex != currentMediaItemIndex && mediaItemIndex in 0 until mediaItemCount) {
                    if (skipWithCrossfadeToIndex(mediaItemIndex)) {
                        return
                    }
                }
                super.seekToDefaultPosition(mediaItemIndex)
            }

            override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
                if (!btVirtualQueueActive() && !isMutatingBtVirtualQueue && mediaItemIndex != currentMediaItemIndex && mediaItemIndex in 0 until mediaItemCount) {
                    if (skipWithCrossfadeToIndex(mediaItemIndex, positionMs)) {
                        return
                    }
                }
                super.seekTo(mediaItemIndex, positionMs)
            }
    }

    private var lastGlobalSkipTime = 0L
    private val GLOBAL_SKIP_DEBOUNCE_MS = 600L

    private fun skipWithCrossfadeToIndex(
        targetIndex: Int,
        positionMs: Long = C.TIME_UNSET,
        isSkipPrevious: Boolean = false
    ): Boolean {
        if (musicAssistantPlayer != null) return false
        try {
            if (!appSettings.crossfade.value || !appSettings.crossfadeOnSkip.value || isEffectBypassActive()) {
                return false
            }

            // Rate-limiting check to prevent ExoPlayer looper lockup under rapid spam clicks
            val currentTime = System.currentTimeMillis()
            if (currentTime - lastGlobalSkipTime < GLOBAL_SKIP_DEBOUNCE_MS) {
                Log.d(TAG, "Ignored rapid skipWithCrossfade to prevent lockup. Falling back to standard skip.")
                return false
            }
            lastGlobalSkipTime = currentTime

            if (rhythmPlayerEngine.isTransitionRunning()) {
                Log.d(TAG, "Transition is running during skip request. Force completing it first and falling back to standard skip.")
                rhythmPlayerEngine.snapCompleteTransition()
                if (::transitionController.isInitialized) {
                    transitionController.cancelPendingTransition()
                }
                return false
            }

            val playerToUse = rhythmPlayerEngine.masterPlayer
            if (!playerToUse.isPlaying) {
                Log.d(TAG, "Player is not playing, skipping instant without crossfade")
                return false
            }

            val currentWindowIndex = playerToUse.currentMediaItemIndex
            val timeline = playerToUse.currentTimeline

            if (timeline.isEmpty || targetIndex < 0 || targetIndex >= playerToUse.mediaItemCount || targetIndex == currentWindowIndex) {
                return false
            }

            val nextMediaItem = playerToUse.getMediaItemAt(targetIndex)
            Log.d(TAG, "Skipping with crossfade to index $targetIndex: ${nextMediaItem.mediaId}")

            // Cancel any pending transitions
            if (::transitionController.isInitialized) {
                transitionController.cancelPendingTransition()
            }

            val startPos = if (positionMs != C.TIME_UNSET && positionMs > 0L) positionMs else 0L
            val fullQueue = (0 until playerToUse.mediaItemCount).map { playerToUse.getMediaItemAt(it) }
            val shuffleIndices = if (playerToUse.shuffleModeEnabled) {
                rhythmPlayerEngine.extractShuffleIndices(playerToUse)
            } else {
                null
            }
            rhythmPlayerEngine.prepareNext(
                mediaItem = nextMediaItem,
                targetIndex = targetIndex,
                fullQueue = fullQueue,
                shuffleIndices = shuffleIndices,
                startPositionMs = startPos
            )

            val computedSkipPrevious = if (isSkipPrevious) true else targetIndex < currentWindowIndex
            val skipDuration = (appSettings.crossfadeDuration.value * 1000).toInt().coerceIn(500, 2000)
            val settings = TransitionSettings(
                mode = TransitionMode.OVERLAP,
                durationMs = skipDuration,
                curveIn = appSettings.fadeCurve.value,
                curveOut = appSettings.fadeCurve.value,
                isManualSkip = true,
                isSkipPrevious = computedSkipPrevious
            )

            if (::transitionController.isInitialized) {
                transitionController.setManualTransitioning()
            }

            rhythmPlayerEngine.performTransition(settings)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error performing skip with crossfade, falling back to standard skip", e)
            return false
        }
    }

    private fun skipWithCrossfade(toNext: Boolean): Boolean {
        if (musicAssistantPlayer != null) return false
        val playerToUse = rhythmPlayerEngine.masterPlayer
        if (!playerToUse.isPlaying) {
            return false
        }

        if (!toNext && playerToUse.currentPosition > 5000) {
            Log.d(TAG, "Previous skip past 5s, restarting track")
            return false
        }

        val repeatMode = playerToUse.repeatMode
        val currentWindowIndex = playerToUse.currentMediaItemIndex
        val timeline = playerToUse.currentTimeline
        if (timeline.isEmpty || currentWindowIndex == C.INDEX_UNSET) {
            return false
        }

        val nextIndex = if (toNext) {
            timeline.getNextWindowIndex(
                currentWindowIndex,
                repeatMode,
                playerToUse.shuffleModeEnabled
            )
        } else {
            timeline.getPreviousWindowIndex(
                currentWindowIndex,
                repeatMode,
                playerToUse.shuffleModeEnabled
            )
        }

        if (nextIndex == C.INDEX_UNSET) {
            return false
        }

        return skipWithCrossfadeToIndex(nextIndex, isSkipPrevious = !toNext)
    }

    /**
     * Play an external audio file
     */
    private fun playExternalFile(uri: Uri) {
        Log.d(TAG, "Playing external file: $uri")

        // Use service-scoped coroutine to handle operations without blocking the main thread
        serviceScope.launch {
            try {
                // Respect Rhythm Guard timeout: do not start external playback if a timeout is active
                val now = System.currentTimeMillis()
                if (appSettings.rhythmGuardTimeoutUntilMs.value > now) {
                    Log.d(TAG, "Refusing to play external file due to active Rhythm Guard timeout: $uri")
                    return@launch
                }
                // Check if we've seen this URI before (on main thread - quick cache lookup)
                val cachedItem = externalUriCache[uri.toString()]
                if (cachedItem != null) {
                    Log.d(TAG, "Using cached media item for URI: $uri")
                    
                    // Clear the player first to avoid conflicts with existing items
                    player.clearMediaItems()
                    
                    // Play the media item
                    player.setMediaItem(cachedItem)
                    player.prepare()
                    player.play()
                    
                    return@launch
                }
                
                // Add a small delay before processing to allow previous operations to complete
                delay(500)
                
                // Extract metadata from the audio file in a background thread
                val mediaItem = withContext(Dispatchers.IO) {
                    val resolvedMimeType = chromahub.rhythm.app.util.MediaUtils.getMediaMimeType(this@MediaPlaybackService, uri)
                    try {
                        val song = chromahub.rhythm.app.util.MediaUtils.extractMetadataFromUri(this@MediaPlaybackService, uri)
                        Log.d(TAG, "Extracted metadata for external file: ${song.title} by ${song.artist}")
                        
                        // Create a media item with the extracted metadata
                        MediaItem.Builder()
                            .setUri(uri)
                            .setMediaId(uri.toString())
                            .apply {
                                if (resolvedMimeType != null) {
                                    setMimeType(resolvedMimeType)
                                }
                            }
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(song.title)
                                    .setArtist(song.artist)
                                    .setAlbumTitle(song.album)
                                    .setArtworkUri(song.artworkUri)
                                    .build()
                            )
                            .build()
                            
                    } catch (e: Exception) {
                        Log.e(TAG, "Error extracting metadata from external file", e)
                        
                        // Fall back to basic playback if metadata extraction fails
                        Log.d(TAG, "Falling back to basic playback with mime type: $resolvedMimeType")
                        
                        MediaItem.Builder()
                            .setUri(uri)
                            .apply {
                                if (resolvedMimeType != null) {
                                    setMimeType(resolvedMimeType)
                                }
                            }
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(uri.lastPathSegment ?: "Unknown")
                                    .build()
                            )
                            .build()
                    }
                }
                
                // Back on main thread - set up playback
                player.clearMediaItems()
                player.setMediaItem(mediaItem)
                player.prepare()
                player.play()
                
                // Cache the media item
                externalUriCache[uri.toString()] = mediaItem
                
                // Force a recheck of playback state in case it doesn't start
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            Log.d(TAG, "Playback ready, ensuring play is called")
                            player.play()
                            player.removeListener(this)
                        }
                    }
                })
                
            } catch (e: Exception) {
                Log.e(TAG, "Error in playExternalFile coroutine", e)
            }
        }
    }

    override fun onDestroy() {
        instanceForWidgetAndLyricsOnly = null
        Log.d(TAG, "Service being destroyed")
        appSettings.recordSelectionPlaybackActivity(false)


        // Persist final playback position and index on destroy
        if (::player.isInitialized && appSettings.queuePersistenceEnabled.value) {
            val currentIndex = player.currentMediaItemIndex
            if (currentIndex != androidx.media3.common.C.INDEX_UNSET) {
                persistServiceQueue()
                        // The service owns the complete persisted queue and occurrence index.
                appSettings.setSavedPlaybackPosition(player.currentPosition)
                Log.d(TAG, "Persisted queue index $currentIndex and position ${player.currentPosition} on service destroy")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val mediaAttributes = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            clearUsbPreferredMixerAttributes(audioManager, mediaAttributes)
        }
        
        if (watchingLyricPower) {
            unregisterReceiver(lyricPowerReceiver)
            watchingLyricPower = false
        }
        // Unregister BroadcastReceiver
        try {
            unregisterReceiver(favoriteChangeReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering favorite change receiver", e)
        }
        try {
            unregisterReceiver(btReceiver)
        } catch (_: Exception) {}
        audioOutputDeviceCallback?.let { cb ->
            runCatching {
                (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.unregisterAudioDeviceCallback(cb)
            }
        }
        audioOutputDeviceCallback = null
        chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.setRefreshHandler(null)
        btProxy?.close()
        btProxy = null
        try {
            unregisterReceiver(volumeChangeReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering volume change receiver", e)
        }
        
        // Cancel all coroutines and pending jobs
        updateLayoutJob?.cancel()
        sleepTimerJob?.cancel()
        audioEffectsInitJob?.cancel()
        rootDiagnosticsJob?.cancel()
        cancelSleepTimerProgressNotification()
        serviceScope.cancel()
        
        // Remove player listener before releasing player
        if (::player.isInitialized) {
            playerListener?.let { player.removeListener(it) }
        }
        playerListener = null

        // Disconnect session-bound effects before releasing their players. Reversing this
        // order can leave an orphan AudioFlinger chain and block a later createEffect call.
        updateExternalAudioEffectSession(0)
        releaseAudioEffects()

        musicAssistantPlayer?.release()
        musicAssistantPlayer = null

        // Release crossfade engine and transition controller
        if (::transitionController.isInitialized) transitionController.release()
        if (::rhythmPlayerEngine.isInitialized) rhythmPlayerEngine.release()
        
        // Remove service as listener from controller
        controller?.removeListener(this)
        
        mediaSession?.run {
            controller?.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaSession
    
    @OptIn(UnstableApi::class)
    override fun onUpdateNotificationAsync(
        session: MediaSession,
        startInForegroundRequired: Boolean
    ): ListenableFuture<Void?> {
        val postGeneration = if (::player.isInitialized && ::appSettings.isInitialized && session == mediaSession) {
            val suppressLyricUpdates = shouldSuppressPhoneNotificationLyrics()
            val snapshot = captureNotificationSnapshot(session, startInForegroundRequired)
            notificationLyricGate.beginUpdate(
                snapshot = snapshot,
                isPlaybackOngoing = isPlaybackOngoing,
                isSessionAdded = isSessionAdded(session),
                suppressLyricUpdates = suppressLyricUpdates,
            ) ?: return Futures.immediateVoidFuture()
        } else {
            null
        }
        // Only observe Media3's real promotion completion. Ordinary notification
        // updates neither clear a failure nor supersede an in-flight admission.
        val attempt = if (startInForegroundRequired) foregroundPromotion.beginAttempt() else null
        val result = try {
            super.onUpdateNotificationAsync(session, startInForegroundRequired)
        } catch (error: Exception) {
            postGeneration?.let(notificationLyricGate::onPostFailed)
            attempt?.let { foregroundPromotion.completeAttempt(it, succeeded = false) }
            throw error
        }
        if (attempt != null || postGeneration != null) result.addListener({
            try {
                result.get() // Completion listener: never waits for outstanding work.
                attempt?.let { foregroundPromotion.completeAttempt(it, succeeded = true) }
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                postGeneration?.let(notificationLyricGate::onPostFailed)
                if (attempt != null && foregroundPromotion.completeAttempt(attempt, succeeded = false)) {
                    Log.w(TAG, "Media3 foreground promotion failed; the next explicit Play may retry", error)
                }
            }
        }, ContextCompat.getMainExecutor(this))
        return result
    }

    private fun shouldSuppressPhoneNotificationLyrics(): Boolean =
        ::appSettings.isInitialized && currentLyricsDelivery().suppressPhoneNotificationLyrics

    private fun captureNotificationSnapshot(
        session: MediaSession,
        startInForegroundRequired: Boolean,
    ): MediaNotificationSnapshot {
        val activePlayer = session.player
        val item = activePlayer.currentMediaItem
        val metadata = activePlayer.mediaMetadata
        val extras = metadata.extras
        val canonicalSong = serviceBtCanonicalSong?.takeIf { it.id == item?.mediaId }
        val lyricOwnedForItem = item != null && item.mediaId == lastServiceBtAppliedSongId
        val canonicalTitle = if (lyricOwnedForItem) {
            canonicalSong?.title ?: extras?.getString(METADATA_EXTRA_ORIGINAL_TITLE)
        } else {
            metadata.title?.toString()
        }.orEmpty()
        val canonicalArtist = if (lyricOwnedForItem) {
            canonicalSong?.artist ?: extras?.getString(METADATA_EXTRA_ORIGINAL_ARTIST)
        } else {
            metadata.artist?.toString()
        }.orEmpty()
        val canonicalAlbum = if (lyricOwnedForItem) {
            canonicalSong?.album ?: extras?.getString(METADATA_EXTRA_ORIGINAL_ALBUM)
        } else {
            metadata.albumTitle?.toString()
        }.orEmpty()
        val artworkKey = metadata.artworkUri?.toString()
            ?: metadata.artworkData?.let { "bytes:${it.size}:${it.contentHashCode()}" }
        return MediaNotificationSnapshot(
            startInForegroundRequired = startInForegroundRequired,
            hasMediaItem = item != null && !activePlayer.currentTimeline.isEmpty,
            mediaId = item?.mediaId,
            entryToken = item?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN),
            playbackState = activePlayer.playbackState,
            playWhenReady = activePlayer.playWhenReady,
            isPlaying = activePlayer.isPlaying,
            playbackSuppressionReason = activePlayer.playbackSuppressionReason,
            canPlayPause = activePlayer.isCommandAvailable(Player.COMMAND_PLAY_PAUSE),
            canSkipPrevious = activePlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS) ||
                activePlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM),
            canSkipNext = activePlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) ||
                activePlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM),
            hasPrevious = activePlayer.hasPreviousMediaItem(),
            hasNext = activePlayer.hasNextMediaItem(),
            shuffleModeEnabled = activePlayer.shuffleModeEnabled,
            repeatMode = activePlayer.repeatMode,
            customLayoutRevision = notificationCustomLayoutRevision,
            artworkKey = artworkKey,
            canonicalTitle = canonicalTitle,
            canonicalArtist = canonicalArtist,
            canonicalAlbum = canonicalAlbum,
            playbackSpeed = activePlayer.playbackParameters.speed,
        )
    }

    private inner class MediaSessionCallback : MediaLibrarySession.Callback {
        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo,
            intent: Intent): Boolean {
            val key = runCatching { androidx.core.content.IntentCompat.getParcelableExtra(
                intent, Intent.EXTRA_KEY_EVENT, android.view.KeyEvent::class.java) }.getOrNull()
            Log.i("RhythmPlayback", "Media key from ${controllerInfo.packageName}: code=${key?.keyCode} action=${key?.action} repeat=${key?.repeatCount}")
            return false // Media3 handles PLAY and PAUSE regardless of the Auto Resume preference.
        }

        override fun onPlaybackResumption(session: MediaSession, controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            if (isForPlayback) transportGeneration++
            val generation = transportGeneration
            val job = serviceScope.launch {
                try {
                    check(!isForPlayback || appSettings.rhythmGuardTimeoutUntilMs.value <= System.currentTimeMillis())
                    val mode = appSettings.appMode.value
                    val provider = appSettings.streamingService.value
                    val saved = if (mode != "STREAMING") savedPlaybackForResumption() else null
                    // Android also sends plain play() for "play music". A passive System UI
                    // resumption preview must never query a server or invent a queue.
                    val selection = saved ?: if (isForPlayback) {
                        val items = searchVoiceCatalog(VoiceSearch(VoiceFocus.ANY, ""))
                        check(items.isNotEmpty()) { "No music available to play" }
                        MediaSession.MediaItemsWithStartPosition(items, 0, 0L)
                    } else error("No saved playback to preview")
                    check(!isForPlayback || (generation == transportGeneration && player.mediaItemCount == 0 &&
                        mode == appSettings.appMode.value && provider == appSettings.streamingService.value)) {
                        "Playback changed while restoring"
                    }
                    if (isForPlayback && saved != null) applySavedPlaybackModes()
                    Log.i("RhythmPlayback", "Saved playback requested by ${controller.packageName}; play=$isForPlayback items=${selection.mediaItems.size}")
                    result.set(selection)
                } catch (e: Exception) {
                    result.setException(e)
                }
            }
            job.invokeOnCompletion { if (!result.isDone) result.cancel(false) }
            return result
        }

        @OptIn(UnstableApi::class)
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            Log.d(TAG, "onConnect: ${controller.packageName}")
            val availableCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
            if (session.isMediaNotificationController(controller) ||
                session.isAutoCompanionController(controller) ||
                session.isAutomotiveController(controller)
            ) {
                for (commandButton in customCommands) {
                    commandButton.sessionCommand?.let { availableCommands.add(it) }
                }
            }
            if (controller.packageName == packageName) {
                availableCommands.add(SessionCommand(PlayNextCommand.ACTION, Bundle.EMPTY))
                availableCommands.add(SessionCommand(PlayNextCommand.ADD_TO_END, Bundle.EMPTY))
                availableCommands.add(SessionCommand(PlayNextCommand.GET_QUEUE, Bundle.EMPTY))
                availableCommands.add(SessionCommand(QueueEntryCommand.ACTION, Bundle.EMPTY))
                availableCommands.add(SessionCommand(PlayNextCommand.CLEAR_EXCEPT_CURRENT, Bundle.EMPTY))
                availableCommands.add(SessionCommand(PlayNextCommand.PERSIST_QUEUE, Bundle.EMPTY))
            }
            availableCommands.add(SessionCommand("UPDATE_ACTIVE_LYRIC", Bundle.EMPTY))
            availableCommands.add(SessionCommand("UPDATE_LYRICS_DATA", Bundle.EMPTY))
            availableCommands.add(SessionCommand(SESSION_COMMAND_BT_VIRTUAL_SKIP_NEXT, Bundle.EMPTY))
            availableCommands.add(SessionCommand(SESSION_COMMAND_BT_VIRTUAL_SKIP_PREVIOUS, Bundle.EMPTY))
            val resultBuilder = MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(availableCommands.build())
            if (session.isMediaNotificationController(controller)) {
                resultBuilder.setAvailablePlayerCommands(playerCommandsForNotificationController())
            }
            return resultBuilder.build()
        }

        @OptIn(UnstableApi::class)
        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == PlayNextCommand.PERSIST_QUEUE) {
                if (controller.packageName != packageName || !::player.isInitialized) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                }
                persistServiceQueue()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == QueueEntryCommand.ACTION) {
                if (controller.packageName != packageName || !::player.isInitialized) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                }
                val token = args.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty()
                val requested = args.getString(QueueEntryCommand.OPERATION)
                val operation = if (requested == QueueEntryCommand.SELECT) {
                    if (appSettings.listQueueActionBehavior.value == "play_next" &&
                        player.currentMediaItem != null && player.playbackState != Player.STATE_ENDED &&
                        !appSettings.shouldResumeOnSongSelection(player.isPlaying, player.playWhenReady))
                        QueueEntryCommand.NEXT else QueueEntryCommand.PLAY
                } else requested.orEmpty()
                val target = args.getString(QueueEntryCommand.TARGET)
                musicAssistantPlayer?.let { native ->
                    val result = com.google.common.util.concurrent.SettableFuture.create<SessionResult>()
                    val edit = native.editQueueEntry(token, operation, target)
                    edit.addListener({
                        try { edit.get(); result.set(SessionResult(SessionResult.RESULT_SUCCESS)) }
                        catch (e: Exception) {
                            Log.w(TAG, "Server queue edit rejected", e)
                            result.set(SessionResult(SessionError.ERROR_INVALID_STATE))
                        }
                    }, androidx.core.content.ContextCompat.getMainExecutor(this@MediaPlaybackService))
                    return result
                }
                return try {
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, editQueueEntry(token, operation, target)))
                } catch (e: Exception) {
                    Log.w(TAG, "Queue edit rejected; refresh the queue", e)
                    Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                }
            }
            if (customCommand.customAction == PlayNextCommand.CLEAR_EXCEPT_CURRENT) {
                if (controller.packageName != packageName || !::player.isInitialized) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                }
                musicAssistantPlayer?.let { native ->
                    val result = com.google.common.util.concurrent.SettableFuture.create<SessionResult>()
                    val operation = native.keepCurrent()
                    operation.addListener({
                        try { operation.get(); result.set(SessionResult(SessionResult.RESULT_SUCCESS)) }
                        catch (_: Exception) { result.set(SessionResult(SessionError.ERROR_UNKNOWN)) }
                    }, androidx.core.content.ContextCompat.getMainExecutor(this@MediaPlaybackService))
                    return result
                }
                clearQueueExceptCurrent()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == PlayNextCommand.GET_QUEUE) {
                if (controller.packageName != packageName || !::player.isInitialized) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                }
                val snapshot = playbackQueueSnapshot()
                val offset = args.getInt(PlayNextCommand.OFFSET).coerceIn(0, snapshot.items.size)
                val limit = args.getInt(PlayNextCommand.LIMIT, 200).coerceIn(1, 200)
                val result = Bundle().apply {
                    putStringArrayList(PlayNextCommand.IDS, ArrayList(snapshot.items.drop(offset).take(limit).map { it.mediaId }))
                    putStringArrayList(QueueEntryCommand.TOKENS, ArrayList(snapshot.items.drop(offset).take(limit).map {
                        it.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN).orEmpty()
                    }))
                    putInt(PlayNextCommand.TOTAL, snapshot.items.size)
                    putInt(PlayNextCommand.CURRENT_INDEX, snapshot.currentIndex)
                    putLong(PlayNextCommand.REVISION, snapshot.revision)
                    putBoolean(PlayNextCommand.VIRTUAL_QUEUE, btVirtualOriginalQueue != null)
                    if (args.getBoolean("include_metadata")) {
                        val metadata = snapshot.items.drop(offset).take(limit.coerceAtMost(24)).map { item ->
                            val canonical = serviceBtCanonicalSong?.takeIf { it.id == item.mediaId }
                            Bundle().apply {
                                putString("id", item.mediaId)
                                putString("title", canonical?.title ?: item.mediaMetadata.title?.toString())
                                putString("artist", canonical?.artist ?: item.mediaMetadata.artist?.toString())
                                putString("album", canonical?.album ?: item.mediaMetadata.albumTitle?.toString())
                                putLong("duration", canonical?.duration ?: item.mediaMetadata.durationMs ?: 0L)
                                putString("uri", item.localConfiguration?.uri?.toString())
                                putString("artwork", canonical?.artworkUri?.toString() ?: item.mediaMetadata.artworkUri?.toString())
                            }
                        }
                        putParcelableArrayList(PlayNextCommand.ITEMS, ArrayList(metadata))
                    }
                    if (libraryContinuationActive) putString(PlayNextCommand.SOURCE, getString(chromahub.rhythm.app.R.string.queue_library_continuation))
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, result))
            }
            if (customCommand.customAction == PlayNextCommand.ADD_TO_END) {
                if (controller.packageName != packageName || !::player.isInitialized) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                }
                return try {
                    @Suppress("DEPRECATION")
                    val bundles = args.getParcelableArrayList<Bundle>(PlayNextCommand.ITEMS).orEmpty()
                    val items = bundles.map { MediaItem.fromBundle(it) }
                    if (items.isEmpty() || items.any { it.localConfiguration?.uri == null }) {
                        Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    } else if (items.any(MusicAssistantPlayer::isMusicAssistant) &&
                        (!items.all(MusicAssistantPlayer::isMusicAssistant) ||
                            (musicAssistantPlayer == null && player.mediaItemCount > 0))
                    ) {
                        Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    } else if (musicAssistantPlayer?.isReleased == false || items.all(MusicAssistantPlayer::isMusicAssistant)) {
                        if (musicAssistantPlayer == null || musicAssistantPlayer?.isReleased == true) switchMusicSource(items)
                        musicAssistantPlayer!!.addMediaItems(items)
                        Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    } else {
                        if (musicAssistantPlayer?.isReleased == true) switchMusicSource(items)
                        Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, enqueueAddToEnd(items)))
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Unable to append Add-to-Queue request", e)
                    Futures.immediateFuture(SessionResult(SessionError.ERROR_UNKNOWN))
                }
            }
            if (customCommand.customAction == PlayNextCommand.ACTION) {
                if (controller.packageName != packageName || !::player.isInitialized) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                }
                return try {
                    @Suppress("DEPRECATION")
                    val bundles = args.getParcelableArrayList<Bundle>(PlayNextCommand.ITEMS).orEmpty()
                    val items = bundles.map { MediaItem.fromBundle(it) }
                    if (items.isEmpty() || items.any { it.localConfiguration?.uri == null }) {
                        Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    } else if (items.any(MusicAssistantPlayer::isMusicAssistant) &&
                        (!items.all(MusicAssistantPlayer::isMusicAssistant) ||
                            (musicAssistantPlayer == null && player.mediaItemCount > 0))) {
                        // A failed cross-source enqueue must never replace existing playback.
                        Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    } else if (musicAssistantPlayer?.isReleased == false || items.all(MusicAssistantPlayer::isMusicAssistant)) {
                        if (musicAssistantPlayer == null || musicAssistantPlayer?.isReleased == true) switchMusicSource(items)
                        val result = com.google.common.util.concurrent.SettableFuture.create<SessionResult>()
                        val operation = musicAssistantPlayer!!.enqueueNext(items)
                        operation.addListener({
                            try { operation.get(); result.set(SessionResult(SessionResult.RESULT_SUCCESS)) }
                            catch (_: Exception) { result.set(SessionResult(SessionError.ERROR_UNKNOWN)) }
                        }, androidx.core.content.ContextCompat.getMainExecutor(this@MediaPlaybackService))
                        result
                    } else {
                        if (musicAssistantPlayer?.isReleased == true) switchMusicSource(items)
                        Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, enqueuePlayNext(items, args.getBoolean(PlayNextCommand.LIST_PLAYBACK))))
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Unable to enqueue Play Next request", e)
                    Futures.immediateFuture(SessionResult(SessionError.ERROR_UNKNOWN))
                }
            }
            val serviceController = this@MediaPlaybackService.controller
            if (serviceController == null) {
                Log.w(TAG, "Controller not ready for custom command: ${customCommand.customAction}")
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_SESSION_DISCONNECTED))
            }
            
            return Futures.immediateFuture(
                when (customCommand.customAction) {
                    "UPDATE_LYRICS_DATA" -> {
                        val commandSongId = args.getString("song_id")
                        val currentSongId = player.currentMediaItem?.mediaId
                        if (currentSongId.isNullOrBlank() || commandSongId.isNullOrBlank() || commandSongId != currentSongId) {
                            Log.d(TAG, "Ignoring stale lyrics data for mediaId=$commandSongId (current=$currentSongId)")
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }

                        // If buffered lyrics belong to a different song, purge them BEFORE applying
                        // empty-update or downgrade guards so a previous song can never block the new one.
                        if (currentLyricsSongId != currentSongId &&
                            (currentLyricTexts.isNotEmpty() || currentPlainLyricsLines.isNotEmpty())
                        ) {
                            clearLyricsState()
                        }

                        val texts = args.getStringArrayList("lyric_texts") ?: emptyList()
                        val translations = args.getStringArrayList("lyric_translations") ?: emptyList()
                        val romanizations = args.getStringArrayList("lyric_romanizations") ?: emptyList()
                        val timestamps = args.getLongArray("lyric_timestamps") ?: longArrayOf()
                        val plainLyrics = args.getString("plain_lyrics")
                        val incomingSource = args.getString("lyrics_source")
                        val plainLines = if (!plainLyrics.isNullOrBlank()) {
                            plainLyrics.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                        } else {
                            emptyList()
                        }
                        val incomingHasLyrics = texts.isNotEmpty() || plainLines.isNotEmpty()
                        val currentHasLyrics = currentLyricsSongId == currentSongId &&
                            (currentLyricTexts.isNotEmpty() || currentPlainLyricsLines.isNotEmpty())
                        if (!incomingHasLyrics) {
                            if (currentHasLyrics) {
                                Log.d(TAG, "Ignoring empty lyrics update for mediaId=$currentSongId")
                            }
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }

                        val incomingHasRomanization = LyricsRomanizationPolicy.hasUsableCoverage(
                            original = texts,
                            supplemental = romanizations
                        )
                        val incomingHasTranslation = LyricsTranslationPolicy.hasUsableCoverage(
                            original = texts,
                            supplemental = translations
                        )
                        val currentHasRomanization = currentLyricsHaveUsableRomanization(currentSongId)
                        val currentHasTranslation = currentLyricsHaveUsableTranslation(currentSongId)
                        if (
                            (appSettings.effectiveBluetoothLyricsProfile().textMode ==
                                BluetoothLyricsTextMode.ROMANIZATION &&
                                currentHasRomanization &&
                                !incomingHasRomanization) ||
                            (appSettings.effectiveBluetoothLyricsProfile().textMode ==
                                BluetoothLyricsTextMode.TRANSLATION &&
                                currentHasTranslation &&
                                !incomingHasTranslation)
                        ) {
                            Log.d(
                                TAG,
                                "Ignoring lyrics downgrade for mediaId=$currentSongId: " +
                                        "currentSource=$currentLyricsSource, incomingSource=$incomingSource"
                            )
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }

                        currentLyricTexts = texts
                        currentLyricTranslations = translations
                        currentLyricRomanizations = romanizations
                        currentLyricTimestamps = timestamps
                        currentPlainLyricsLines = plainLines
                        currentSyncedLyricsRaw = args.getString("synced_lyrics")
                        currentWordByWordLyrics = args.getString("word_by_word_lyrics")
                        currentLyricsSongId = currentSongId
                        currentLyricsSource = incomingSource

                        currentLyricIndex = -1
                        serviceLyricsLoadedSongId = currentSongId
                        if (incomingHasRomanization) {
                            serviceRomanizationLoadedSongId = currentSongId
                            serviceRomanizationAttemptCount = 0
                            serviceRomanizationNextRetryAtMs = 0L
                        }
                        if (incomingHasTranslation) {
                            serviceTranslationLoadedSongId = currentSongId
                            serviceTranslationAttemptCount = 0
                            serviceTranslationNextRetryAtMs = 0L
                        }
                        if (incomingHasRomanization || incomingHasTranslation) {
                            serviceLyricsLoadJob?.cancel()
                        }
                        Log.d(
                            TAG,
                            "Applied lyrics data for mediaId=$currentSongId: " +
                                "source=$incomingSource, " +
                                "usableRomanization=$incomingHasRomanization, " +
                                "usableTranslation=$incomingHasTranslation"
                        )
                        chromahub.rhythm.app.infrastructure.widget.glance.GlanceWidgetUpdater.updateLyrics(this@MediaPlaybackService, getProcessedLyricTexts(), -1)
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }

                    "UPDATE_ACTIVE_LYRIC" -> {
                        val commandSongId = args.getString("song_id")
                        val currentMediaItem = player.currentMediaItem
                        if (commandSongId != null && commandSongId != currentMediaItem?.mediaId) {
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                        val lyricLine = args.getString("lyric_line")
                        val lyricIndex = args.getInt("lyric_index", -1)
                        currentLyricIndex = lyricIndex
                        
                        // Update widgets
                        chromahub.rhythm.app.infrastructure.widget.glance.GlanceWidgetUpdater.updateLyrics(this@MediaPlaybackService, getProcessedLyricTexts(), lyricIndex)
                        
                        // Broadcast status for automation apps only when status broadcast is enabled
                        // and the service BT lyrics loop is not already broadcasting throttled updates.
                        if (appSettings.bluetoothLyricsEnabled.value &&
                            appSettings.broadcastStatusEnabled.value &&
                            bluetoothLyricsLoopJob?.isActive != true &&
                            currentMediaItem != null
                        ) {
                            val song = serviceBtCanonicalSong?.takeIf { it.id == currentMediaItem.mediaId }
                                ?: convertMediaItemToSong(currentMediaItem)
                            if (song != null) {
                                val bluetoothPosition = player.currentPosition +
                                    resolvedBluetoothLyricsOffsetMs()
                                val bluetoothLine = if (currentLyricsSongId == song.id && currentLyricTimestamps.isNotEmpty()) {
                                    resolveServiceBtLyricLine(
                                        songId = song.id,
                                        positionMs = bluetoothPosition,
                                        updateCurrentIndex = false
                                    )
                                } else {
                                    lyricLine
                                }
                                statusBroadcaster.broadcastNowPlaying(
                                    song = song,
                                    isPlaying = player.isPlaying,
                                    position = player.currentPosition,
                                    queueSize = player.mediaItemCount,
                                    queuePosition = player.currentMediaItemIndex,
                                    bluetoothLyricsMode = true,
                                    currentLyricLine = bluetoothLine
                                )
                            }
                        }
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }

                    SESSION_COMMAND_BT_VIRTUAL_SKIP_NEXT -> {
                        if (btVirtualAdvance()) {
                            SessionResult(SessionResult.RESULT_SUCCESS)
                        } else {
                            SessionResult(SessionError.ERROR_NOT_SUPPORTED)
                        }
                    }

                    SESSION_COMMAND_BT_VIRTUAL_SKIP_PREVIOUS -> {
                        if (btVirtualPrevious()) {
                            SessionResult(SessionResult.RESULT_SUCCESS)
                        } else {
                            SessionResult(SessionError.ERROR_NOT_SUPPORTED)
                        }
                    }

                    SHUFFLE_MODE_ON -> {
                        serviceController.shuffleModeEnabled = true
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }

                    SHUFFLE_MODE_OFF -> {
                        serviceController.shuffleModeEnabled = false
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }

                    REPEAT_MODE_OFF -> {
                        serviceController.repeatMode = Player.REPEAT_MODE_OFF
                        if (appSettings.repeatModePersistence.value) appSettings.setSavedRepeatMode(Player.REPEAT_MODE_OFF)
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }

                    REPEAT_MODE_ONE -> {
                        serviceController.repeatMode = Player.REPEAT_MODE_ONE
                        if (appSettings.repeatModePersistence.value) appSettings.setSavedRepeatMode(Player.REPEAT_MODE_ONE)
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }

                    REPEAT_MODE_ALL -> {
                        serviceController.repeatMode = Player.REPEAT_MODE_ALL
                        if (appSettings.repeatModePersistence.value) appSettings.setSavedRepeatMode(Player.REPEAT_MODE_ALL)
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }

                    FAVORITE_ON -> {
                        // Add current song to favorites
                        Log.d(TAG, "Favorite ON command received")
                        toggleCurrentSongFavorite()
                        // Immediate UI feedback for responsive feel
                        serviceScope.launch {
                            kotlinx.coroutines.delay(50) // Very short delay for immediate response
                            updateCustomLayoutSmart()
                        }
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }

                    FAVORITE_OFF -> {
                        // Remove current song from favorites  
                        Log.d(TAG, "Favorite OFF command received")
                        toggleCurrentSongFavorite()
                        // Immediate UI feedback for responsive feel
                        serviceScope.launch {
                            kotlinx.coroutines.delay(50) // Very short delay for immediate response
                            updateCustomLayoutSmart()
                        }
                        SessionResult(SessionResult.RESULT_SUCCESS)
                    }

                    else -> {
                        SessionResult(SessionError.ERROR_NOT_SUPPORTED)
                    }
                })
        }

        // NOTE: we avoid overriding onPlay directly because MediaLibrarySession callback
        // signatures vary across Media3 versions. Instead we enforce Rhythm Guard at the
        // player level via the Player.Listener implementation (see onPlayWhenReadyChanged).

        override fun onDisconnected(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ) {
            Log.d(TAG, "onDisconnected: ${controller.packageName}")
            super.onDisconnected(session, controller)
        }
        
        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>,
            startIndex: Int, startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val request = mediaItems.singleOrNull()?.requestMetadata
            val query = request?.searchQuery ?: return super.onSetMediaItems(
                mediaSession, controller, mediaItems, startIndex, startPositionMs)
            val search = VoiceSearch.from(query, request.extras)
            val generation = ++transportGeneration
            return voiceResult(mediaSession, controller) {
                val mode = appSettings.appMode.value
                val provider = appSettings.streamingService.value
                val saved = if (search.resume && player.currentMediaItem == null && mode != "STREAMING")
                    savedPlaybackForResumption() else null
                val selection = when {
                    search.resume && player.currentMediaItem != null ->
                        MediaSession.MediaItemsWithStartPosition(listOf(keepVoiceQueue), 0, 0L)
                    saved != null -> saved
                    else -> {
                        val items = searchVoiceCatalog(search).toMutableList()
                        val first = items.firstOrNull() ?: throw NoSuchElementException()
                        val metadata = first.mediaMetadata.buildUpon().setExtras(Bundle().apply {
                            putBoolean(PlayNextCommand.PRESERVE_PENDING, true)
                        }).build()
                        items[0] = first.buildUpon().setMediaMetadata(metadata).build()
                        MediaSession.MediaItemsWithStartPosition(items, 0, 0L)
                    }
                }
                if (generation != transportGeneration || mode != appSettings.appMode.value ||
                    (mode == "STREAMING" && provider != appSettings.streamingService.value))
                    throw CancellationException("Playback changed during voice search")
                if (saved != null) applySavedPlaybackModes()
                selection
            }
        }

        private fun <T> voiceResult(session: MediaSession, controller: MediaSession.ControllerInfo,
            resolve: suspend () -> T): ListenableFuture<T> {
            val result = SettableFuture.create<T>()
            val job = serviceScope.launch {
                try {
                    result.set(resolve())
                } catch (e: CancellationException) {
                    Log.d(TAG, "Voice playback request superseded or canceled")
                    result.cancel(false)
                } catch (e: Exception) {
                    Log.i(TAG, "Voice playback request failed: ${e.javaClass.simpleName}")
                    result.setException(e)
                    val code = if (e is NoSuchElementException) SessionError.ERROR_BAD_VALUE else SessionError.ERROR_UNKNOWN
                    val message = getString(if (e is NoSuchElementException) chromahub.rhythm.app.R.string.nav_no_matching_songs
                        else chromahub.rhythm.app.R.string.no_results_found)
                    session.sendError(controller, SessionError(code, message))
                }
            }
            result.addListener({ if (result.isCancelled) job.cancel() }, ContextCompat.getMainExecutor(this@MediaPlaybackService))
            job.invokeOnCompletion { if (!result.isDone) result.cancel(false) }
            return result
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>
        ): ListenableFuture<List<MediaItem>> {
            Log.d(TAG, "onAddMediaItems: ${mediaItems.size} items")
            
            fun resolveById(mediaItem: MediaItem): MediaItem {
                return if (mediaItem.mediaId.isNotEmpty()) {
                    // Check if this is an external URI that we've cached, preserving any
                    // service queue/restoration protocol extras attached by the caller.
                    val cachedItem = externalUriCache[mediaItem.mediaId]
                    val incomingExtras = mediaItem.mediaMetadata.extras
                    if (cachedItem != null && incomingExtras != null && !incomingExtras.isEmpty) {
                        val merged = Bundle(cachedItem.mediaMetadata.extras ?: Bundle.EMPTY).apply {
                            putAll(incomingExtras)
                        }
                        cachedItem.buildUpon()
                            .setMediaMetadata(cachedItem.mediaMetadata.buildUpon().setExtras(merged).build())
                            .build()
                    } else {
                        cachedItem ?: mediaItem
                    }
                } else {
                    mediaItem
                }
            }
            
            if (mediaItems.none { it.requestMetadata.searchQuery != null })
                return Futures.immediateFuture(mediaItems.map(::resolveById))
            return voiceResult(mediaSession, controller) {
                mediaItems.flatMap { item ->
                    val query = item.requestMetadata.searchQuery
                    if (query == null) listOf(resolveById(item))
                    else searchVoiceCatalog(VoiceSearch.from(query, item.requestMetadata.extras))
                        .ifEmpty { throw NoSuchElementException() }
                }
            }
        }
        
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<androidx.media3.session.LibraryResult<MediaItem>> {
            Log.d(TAG, "onGetLibraryRoot from ${browser.packageName}")
            
            // Create a root media item
            val rootItem = MediaItem.Builder()
                .setMediaId("root")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Rhythm Music Library")
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        .setIsPlayable(false)
                        .setIsBrowsable(true)
                        .build()
                )
                .build()
                
            return Futures.immediateFuture(androidx.media3.session.LibraryResult.ofItem(rootItem, params))
        }
    }

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        super.onShuffleModeEnabledChanged(shuffleModeEnabled)
        Log.d(TAG, "Shuffle mode changed to: $shuffleModeEnabled")

        // Broadcast explicit shuffle state updates so UI can reconcile queue order immediately.
        val intent = Intent(ACTION_SHUFFLE_STATE_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_SHUFFLE_ENABLED, shuffleModeEnabled)
        }
        sendBroadcast(intent)

        // Use debounced update to prevent rapid UI changes
        scheduleCustomLayoutUpdate(100)
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        super<Player.Listener>.onRepeatModeChanged(repeatMode)
        Log.d(TAG, "Repeat mode changed to: $repeatMode")
        // Use debounced update to prevent rapid UI changes
        scheduleCustomLayoutUpdate(100)
    }
    
    // Mute state tracking
    private var volumeBeforeMute: Float = 1.0f
    private var isMuted: Boolean = false
    
    /**
     * Mute the player while preserving the volume level
     * Manual implementation since mute()/unmute() require newer Media3 version
     */
    private fun mutePlayer() {
        if (!isMuted) {
            volumeBeforeMute = player.volume
            player.volume = 0f
            isMuted = true
            Log.d(TAG, "Player muted (volume $volumeBeforeMute preserved)")
        }
    }
    
    /**
     * Unmute the player and restore the previous volume
     */
    private fun unmutePlayer() {
        if (isMuted) {
            player.volume = volumeBeforeMute
            isMuted = false
            Log.d(TAG, "Player unmuted (volume $volumeBeforeMute restored)")
        }
    }
    
    /**
     * Toggle mute state
     */
    private fun toggleMute() {
        if (isMuted) {
            unmutePlayer()
        } else {
            mutePlayer()
        }
    }

    // AVRCP legacy workaround state. The compatibility view may expose one item to a
    // problematic car, but the user's actual playlist must survive intact underneath it.
    private data class BtVirtualQueueItem(val mediaItem: MediaItem, val originalIndex: Int)
    private val btVirtualUpcoming = java.util.concurrent.CopyOnWriteArrayList<BtVirtualQueueItem>()
    private val btVirtualHistory = java.util.concurrent.CopyOnWriteArrayList<BtVirtualQueueItem>()
    private var btVirtualOriginalQueue: List<MediaItem>? = null
    private var btVirtualOriginalRepeatMode = Player.REPEAT_MODE_OFF
    private var btVirtualOriginalShuffleMode = false
    private var btVirtualCurrentOriginalIndex = androidx.media3.common.C.INDEX_UNSET
    private var lastBtVirtualQueueMoveMs = 0L
    private val BT_VIRTUAL_QUEUE_MOVE_DEBOUNCE_MS = 400L
    private val AUTO_LYRIC_GUARD_MS = 250L
    private val AUTO_LYRIC_RETRY_MS = 60L
    private val AUTO_LYRIC_MIN_DELAY_MS = 20L
    private val AUTO_LYRIC_MAX_DELAY_MS = 350L
    @Volatile private var isMutatingBtVirtualQueue = false
    private var btCollapseJob: kotlinx.coroutines.Job? = null

    private fun btVirtualQueueActive(): Boolean =
        ::appSettings.isInitialized &&
            appSettings.bluetoothLyricsEnabled.value &&
            appSettings.effectiveBluetoothDisplayCompatibility(appSettings.currentBluetoothDisplayDevice.value)

    private fun notifyBtVirtualCommands() {
        (player as? RhythmForwardingPlayer)?.notifyBtCommandsChanged()
    }

    private fun insertIntoBtVirtualQueue(index: Int, mediaItems: List<MediaItem>): Boolean {
        if (index != 1 || !btVirtualQueueActive() || isMutatingBtVirtualQueue) return false
        val original = btVirtualOriginalQueue ?: return false
        // Play Next comes from index 0 of the compatibility view. Restoring the real
        // playlist here both reshuffles it and invalidates later controller indexes.
        // Edit the preserved queue instead; the playing item and position stay intact.
        val edited = insertLegacyPlayNext(
            original, btVirtualCurrentOriginalIndex,
            btVirtualHistory.map { it.originalIndex },
            btVirtualUpcoming.map { it.originalIndex }, mediaItems
        )
        btVirtualOriginalQueue = edited.items
        btVirtualHistory.clear()
        btVirtualHistory.addAll(edited.history.map { BtVirtualQueueItem(edited.items[it], it) })
        btVirtualUpcoming.clear()
        btVirtualUpcoming.addAll(edited.upcoming.map { BtVirtualQueueItem(edited.items[it], it) })
        notifyBtVirtualCommands()
        Log.d(TAG, "Legacy car mode: inserted ${mediaItems.size} Play Next items; ${btVirtualUpcoming.size} upcoming")
        return true
    }

    private fun scheduleCollapseForBtLyrics() {
        if (!btVirtualQueueActive()) return
        btCollapseJob?.cancel()
        btCollapseJob = serviceScope.launch {
            kotlinx.coroutines.delay(450)
            collapseQueueForBtLyrics()
        }
    }

    private fun collapseQueueForBtLyrics() {
        // Queue collapse must never rewrite a shared server queue.
        if (musicAssistantPlayer != null) return
        if (!::player.isInitialized || !btVirtualQueueActive() || isMutatingBtVirtualQueue) return
        val count = player.mediaItemCount
        val idx = player.currentMediaItemIndex
        if (count <= 1 || idx == androidx.media3.common.C.INDEX_UNSET) return
        isMutatingBtVirtualQueue = true
        try {
            btVirtualOriginalQueue = List(count) { canonicalizeMediaItem(player.getMediaItemAt(it)) }
            btVirtualOriginalRepeatMode = player.repeatMode
            btVirtualOriginalShuffleMode = player.shuffleModeEnabled
            btVirtualCurrentOriginalIndex = idx
            lastBtVirtualQueueMoveMs = 0L

            val timeline = player.currentTimeline
            fun collectNavigationOrder(next: Boolean): List<BtVirtualQueueItem> {
                val result = mutableListOf<BtVirtualQueueItem>()
                val visited = mutableSetOf(idx)
                var cursor = idx
                while (true) {
                    val adjacent = if (next) {
                        timeline.getNextWindowIndex(cursor, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
                    } else {
                        timeline.getPreviousWindowIndex(cursor, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
                    }
                    if (adjacent == androidx.media3.common.C.INDEX_UNSET || !visited.add(adjacent)) break
                    result += BtVirtualQueueItem(canonicalizeMediaItem(player.getMediaItemAt(adjacent)), adjacent)
                    cursor = adjacent
                }
                return result
            }

            btVirtualHistory.clear()
            btVirtualHistory.addAll(collectNavigationOrder(next = false).asReversed())
            btVirtualUpcoming.clear()
            btVirtualUpcoming.addAll(collectNavigationOrder(next = true))

            if (idx + 1 < count) player.removeMediaItems(idx + 1, count)
            if (idx > 0) player.removeMediaItems(0, idx)
            player.currentMediaItem?.let { currentItem ->
                player.replaceMediaItem(0, withVirtualQueuePosition(currentItem, btVirtualHistory.size))
            }
            // A one-item player must not repeat by itself; the service emulates the
            // saved repeat mode below and restores it verbatim when legacy mode ends.
            player.repeatMode = Player.REPEAT_MODE_OFF
            Log.d(TAG, "Legacy car mode: exposed one item, preserving $count-item queue; ${btVirtualUpcoming.size} upcoming / ${btVirtualHistory.size} history")
        } catch (e: Exception) {
            Log.w(TAG, "Legacy car mode collapse failed", e)
        } finally {
            isMutatingBtVirtualQueue = false
        }
        notifyBtVirtualCommands()
    }

    private fun withVirtualQueuePosition(item: MediaItem, position: Int): MediaItem {
        val extras = Bundle(item.mediaMetadata.extras ?: Bundle.EMPTY).apply {
            putInt(PlayNextCommand.CURRENT_INDEX, position)
        }
        return item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
    }

    private fun btVirtualAdvance(bypassDebounce: Boolean = false): Boolean {
        if (!::player.isInitialized || !btVirtualQueueActive()) return false
        val now = SystemClock.elapsedRealtime()
        if (!bypassDebounce && now - lastBtVirtualQueueMoveMs < BT_VIRTUAL_QUEUE_MOVE_DEBOUNCE_MS) {
            Log.d(TAG, "Legacy car mode: ignored duplicate next command")
            return true
        }
        if (btVirtualUpcoming.isEmpty() && btVirtualOriginalRepeatMode == Player.REPEAT_MODE_ALL) {
            if (btVirtualHistory.isEmpty()) {
                val current = player.currentMediaItem ?: return false
                lastBtVirtualQueueMoveMs = now
                isMutatingBtVirtualQueue = true
                try {
                    val playWhenReady = player.playWhenReady
                    player.seekTo(0)
                    player.prepare()
                    player.playWhenReady = playWhenReady
                    Log.d(TAG, "Legacy car mode: repeated single-item queue under REPEAT_MODE_ALL (${current.mediaId})")
                } finally {
                    isMutatingBtVirtualQueue = false
                }
                return true
            }
            btVirtualUpcoming.addAll(btVirtualHistory)
            btVirtualHistory.clear()
        }
        if (btVirtualUpcoming.isEmpty()) return false
        lastBtVirtualQueueMoveMs = now
        val next = btVirtualUpcoming.removeAt(0)
        player.currentMediaItem?.let {
            btVirtualHistory.add(BtVirtualQueueItem(canonicalizeMediaItem(it), btVirtualCurrentOriginalIndex))
        }
        isMutatingBtVirtualQueue = true
        try {
            val playWhenReady = player.playWhenReady
            player.setMediaItem(withVirtualQueuePosition(canonicalizeMediaItem(next.mediaItem), btVirtualHistory.size))
            btVirtualCurrentOriginalIndex = next.originalIndex
            player.repeatMode = Player.REPEAT_MODE_OFF
            player.prepare()
            player.playWhenReady = playWhenReady
            Log.d(TAG, "Legacy car mode: advanced virtual queue, ${btVirtualUpcoming.size} remaining")
        } finally {
            isMutatingBtVirtualQueue = false
        }
        publishVirtualQueueState()
        maybeContinueWithDeviceLibrary()
        return true
    }

    private fun handleBtVirtualPlaybackEnded() {
        if (!btVirtualQueueActive()) return
        if (!player.playWhenReady) return
        if (btVirtualOriginalRepeatMode == Player.REPEAT_MODE_ONE) {
            isMutatingBtVirtualQueue = true
            try {
                player.seekTo(0)
                player.playWhenReady = true
            } finally {
                isMutatingBtVirtualQueue = false
            }
            return
        }
        btVirtualAdvance(bypassDebounce = true)
    }

    private fun btVirtualPrevious(): Boolean {
        if (!::player.isInitialized || !btVirtualQueueActive()) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastBtVirtualQueueMoveMs < BT_VIRTUAL_QUEUE_MOVE_DEBOUNCE_MS) {
            Log.d(TAG, "Legacy car mode: ignored duplicate previous command")
            return true
        }
        val current = player.currentMediaItem?.let { BtVirtualQueueItem(canonicalizeMediaItem(it), btVirtualCurrentOriginalIndex) }
            ?: return false
        val plan = planLegacyPrevious(btVirtualHistory.toList(), current, btVirtualUpcoming.toList(),
            btVirtualOriginalRepeatMode == Player.REPEAT_MODE_ALL) ?: return false
        lastBtVirtualQueueMoveMs = now
        val prev = plan.current
        btVirtualHistory.clear()
        btVirtualHistory.addAll(plan.history)
        btVirtualUpcoming.clear()
        btVirtualUpcoming.addAll(plan.upcoming)
        isMutatingBtVirtualQueue = true
        try {
            val playWhenReady = player.playWhenReady
            player.setMediaItem(withVirtualQueuePosition(canonicalizeMediaItem(prev.mediaItem), btVirtualHistory.size))
            btVirtualCurrentOriginalIndex = prev.originalIndex
            player.repeatMode = Player.REPEAT_MODE_OFF
            player.prepare()
            player.playWhenReady = playWhenReady
            Log.d(TAG, "Legacy car mode: stepped back virtual queue, ${btVirtualHistory.size} history left")
        } finally {
            isMutatingBtVirtualQueue = false
        }
        publishVirtualQueueState()
        maybeContinueWithDeviceLibrary()
        return true
    }

    private fun restoreQueueFromBtVirtual() {
        if (!::player.isInitialized) return
        val originalQueue = btVirtualOriginalQueue ?: return
        isMutatingBtVirtualQueue = true
        try {
            val pos = player.currentPosition
            val savedPlayWhenReady = player.playWhenReady
            val order = btVirtualHistory.map { it.originalIndex } +
                listOf(btVirtualCurrentOriginalIndex) + btVirtualUpcoming.map { it.originalIndex }
            val originalCurrentIndex = btVirtualCurrentOriginalIndex
            btVirtualHistory.clear()
            btVirtualUpcoming.clear()
            btVirtualOriginalQueue = null
            btVirtualCurrentOriginalIndex = androidx.media3.common.C.INDEX_UNSET
            lastBtVirtualQueueMoveMs = 0L
            if (originalQueue.isNotEmpty()) {
                val currentIdx = originalCurrentIndex
                    .takeIf { it != androidx.media3.common.C.INDEX_UNSET }
                    ?.coerceIn(0, originalQueue.lastIndex)
                    ?: 0
                player.setMediaItems(originalQueue, currentIdx, pos)
                player.shuffleModeEnabled = btVirtualOriginalShuffleMode
                if (btVirtualOriginalShuffleMode && order.sorted() == originalQueue.indices.toList()) {
                    (rhythmPlayerEngine.masterPlayer as? ExoPlayer)?.setShuffleOrder(
                        chromahub.rhythm.app.infrastructure.service.player.RhythmShuffleOrder(order.toIntArray()))
                }
                player.repeatMode = btVirtualOriginalRepeatMode
                player.prepare()
                player.playWhenReady = savedPlayWhenReady
            }
            Log.d(TAG, "Legacy car mode: restored original ${originalQueue.size}-item queue on mode off")
        } catch (e: Exception) {
            Log.w(TAG, "Legacy car mode restore failed", e)
        } finally {
            isMutatingBtVirtualQueue = false
        }
        notifyBtVirtualCommands()
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        super.onMediaItemTransition(mediaItem, reason)
        val transitionMediaId = mediaItem?.mediaId
        if (isBluetoothMetadataTransition(
                mediaItem = mediaItem,
                reason = reason,
                lastHandledMediaId = lastHandledControllerTransitionMediaId,
                lastHandledToken = lastHandledControllerEntryToken
            )
        ) {
            Log.d(TAG, "Ignoring metadata-only controller transition for mediaId=$transitionMediaId")
            return
        }

        // Preserve lyrics already loaded for the exact incoming song (e.g. if playerListener
        // already cleared the old song synchronously and the new song finished loading before
        // this async controller callback arrived); otherwise clear stale lyrics.
        if (currentLyricsSongId != transitionMediaId || transitionMediaId != lastHandledControllerTransitionMediaId) {
            if (currentLyricsSongId != transitionMediaId) {
                resetLyricsForTrackTransition()
            } else {
                bluetoothMetadataRateLimiter.reset()
            }
        }
        Log.d(TAG, "Media item transitioned: ${mediaItem?.mediaMetadata?.title}, reason=$reason")
        
        // Update custom layout when song changes to reflect correct favorite state
        scheduleCustomLayoutUpdate(50) // Shorter delay for song transitions
        
        // Update widget with new song info
        updateWidgetFromMediaItem(mediaItem)

        lastHandledControllerTransitionMediaId = transitionMediaId
        lastHandledControllerEntryToken = mediaItem?.mediaMetadata?.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
    }
    
    override fun onIsPlayingChanged(isPlaying: Boolean) {
        super.onIsPlayingChanged(isPlaying)
        Log.d(TAG, "Is playing changed: $isPlaying")
        // Update widget when play/pause state changes
        updateWidgetFromMediaItem(player.currentMediaItem)
    }

    private var lyricInteractive = true
    private var watchingLyricPower = false
    private var lastLyricsMetadataEnabled: Boolean? = null
    private val notificationLyricGate = MediaNotificationLyricGate()
    private var notificationCustomLayoutRevision = 0L
    private val lyricPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!watchingLyricPower) return
            // Read the current state even if the system coalesced rapid wake/sleep broadcasts.
            lyricInteractive = context.getSystemService(PowerManager::class.java)?.isInteractive != false
            reconcileMediaDisplayLyricsLoop()
        }
    }

    private fun observeMediaLyricsPower() {
        serviceScope.launch {
            kotlinx.coroutines.flow.combine(
                appSettings.bluetoothLyricsEnabled,
                appSettings.pauseMediaLyricsScreenOff,
                appSettings.broadcastStatusEnabled,
            ) { enabled, pause, _ -> enabled && pause }.collect { observe ->
                if (observe && !watchingLyricPower) {
                    ContextCompat.registerReceiver(
                        this@MediaPlaybackService,
                        lyricPowerReceiver,
                        IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) },
                        ContextCompat.RECEIVER_NOT_EXPORTED,
                    )
                    watchingLyricPower = true
                } else if (!observe && watchingLyricPower) {
                    unregisterReceiver(lyricPowerReceiver)
                    watchingLyricPower = false
                }
                lyricInteractive = !observe || getSystemService(PowerManager::class.java)?.isInteractive != false
                reconcileMediaDisplayLyricsLoop()
            }
        }
    }

    private fun currentLyricsDelivery(): MediaLyricsDelivery = mediaLyricsDelivery(
        enabled = appSettings.bluetoothLyricsEnabled.value,
        pauseWithScreenOff = appSettings.pauseMediaLyricsScreenOff.value,
        interactive = lyricInteractive,
        activeOutputCompatibility = appSettings.effectiveBluetoothDisplayCompatibility(
            appSettings.currentBluetoothDisplayDevice.value
        ),
        broadcastEnabled = appSettings.broadcastStatusEnabled.value,
    )

    private fun reconcileMediaDisplayLyricsLoop() {
        if (!::player.isInitialized || !::appSettings.isInitialized) return
        val delivery = currentLyricsDelivery()
        if (lastLyricsMetadataEnabled != delivery.metadata) {
            lastLyricsMetadataEnabled = delivery.metadata
            // Resume from the current playhead even when broadcasts kept the timer alive.
            bluetoothMetadataRateLimiter.reset()
            val current = player.currentMediaItem
            val song = serviceBtCanonicalSong?.takeIf { it.id == current?.mediaId }
                ?: current?.let(::convertMediaItemToSong)
            if (!delivery.metadata && lastServiceBtAppliedSongId != null) {
                if (song != null && song.id == lastServiceBtAppliedSongId) {
                    restoreServiceBtMetadata(song)
                } else {
                    (player as? RhythmForwardingPlayer)?.clearLyricMetadata()
                    lastServiceBtAppliedSongId = null
                }
            }
            if (song != null) publishCanonicalSessionIdentity(song)
        }
        if (!delivery.suppressPhoneNotificationLyrics && notificationLyricGate.consumeDeferredRefresh()) {
            triggerNotificationUpdate()
        }
        if (player.isPlaying && delivery.needsTiming) startBluetoothLyricsLoop()
        else stopBluetoothLyricsLoop()
    }

    /**
     * Android 16+ (SDK 36+) car AVRCP bridges need a real same-item metadata replacement when
     * Bluetooth display compatibility is enabled for the active device (e.g. Citroën head unit).
     * Headphones, speakers, and other non-compatibility outputs keep the lightweight forwarding
     * path so Notification / Now Bar lyrics update without ExoPlayer item-replacement churn.
     */
    private fun useForwardingBluetoothMetadata(): Boolean {
        val compatibilityEnabled = ::appSettings.isInitialized &&
            appSettings.effectiveBluetoothDisplayCompatibility(
                appSettings.currentBluetoothDisplayDevice.value
            )
        return shouldUseForwardingBluetoothMetadata(
            sdkInt = Build.VERSION.SDK_INT,
            bluetoothDisplayCompatibilityEnabled = compatibilityEnabled
        )
    }
    private var bluetoothLyricsLoopJob: kotlinx.coroutines.Job? = null
    private var lastServiceBtLyricLine: String? = null
    private var lastServiceBtLyricSongId: String? = null
    private var lastServiceBtAppliedSongId: String? = null
    private var serviceBtCanonicalSong: Song? = null
    private val bluetoothMetadataRateLimiter =
        BluetoothMetadataRateLimiter(defaultMinimumIntervalMs = 1_500L)

    /**
     * Replacing only the current item's metadata is reported by ExoPlayer as a SEEK transition
     * when its window UID changes, even though playback never seeks. Some player implementations
     * instead report PLAYLIST_CHANGED. Ignore either form only while it still targets the song
     * whose Bluetooth lyric metadata the service owns.
     */
    private fun isBluetoothMetadataTransition(
        mediaItem: MediaItem?,
        reason: Int,
        lastHandledMediaId: String?,
        lastHandledToken: String?
    ): Boolean {
        val mediaId = mediaItem?.mediaId ?: return false
        if (mediaId != lastHandledMediaId) return false
        val token = mediaItem.mediaMetadata.extras?.getString(PlayNextCommand.ENTRY_TOKEN)
        if (token.isNullOrBlank() || token != lastHandledToken) return false
        if (isUnchangedOccurrenceAutoTransition(reason, mediaId, token, lastHandledMediaId, lastHandledToken)) {
            return true
        }
        val isMetadataReason =
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
        if (!isMetadataReason) return false

        val targetsServiceOwnedSong =
            mediaId == lastServiceBtAppliedSongId ||
                mediaId == lastServiceBtLyricSongId ||
                mediaId == serviceBtCanonicalSong?.id
        val repeatedPlaylistCallback =
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                mediaId == lastHandledMediaId
        return targetsServiceOwnedSong || repeatedPlaylistCallback
    }

    private val serviceMusicRepository by lazy {
        chromahub.rhythm.app.features.local.data.repository.MusicRepository(applicationContext)
    }
    @Volatile private var serviceLyricsLoadedSongId: String? = null
    @Volatile
    private var serviceRomanizationLoadedSongId: String? = null
    private var serviceRomanizationAttemptCount: Int = 0
    private var serviceRomanizationNextRetryAtMs: Long = 0L
    @Volatile
    private var serviceTranslationLoadedSongId: String? = null
    private var serviceTranslationAttemptCount: Int = 0
    private var serviceTranslationNextRetryAtMs: Long = 0L
    private var serviceLyricsLoadJob: kotlinx.coroutines.Job? = null
    private val serviceEnrichmentRetryDelaysMs =
        longArrayOf(3_000L, 10_000L, 30_000L, 60_000L)

    private fun currentLyricsHaveUsableRomanization(songId: String? = currentLyricsSongId): Boolean =
        !songId.isNullOrBlank() &&
            currentLyricsSongId == songId &&
            LyricsRomanizationPolicy.hasUsableCoverage(
                original = currentLyricTexts,
                supplemental = currentLyricRomanizations
            )

    private fun currentLyricsHaveUsableTranslation(songId: String? = currentLyricsSongId): Boolean =
        !songId.isNullOrBlank() &&
            currentLyricsSongId == songId &&
            LyricsTranslationPolicy.hasUsableCoverage(
                original = currentLyricTexts,
                supplemental = currentLyricTranslations
            )

    private fun startBluetoothLyricsLoop() {
        if (bluetoothLyricsLoopJob?.isActive == true) return
        Log.i(
            TAG,
            "Bluetooth lyrics loop started: sdk=${Build.VERSION.SDK_INT}, " +
                "metadataPath=${if (useForwardingBluetoothMetadata()) "forwarding" else "replace"}"
        )
        bluetoothLyricsLoopJob = serviceScope.launch {
            while (isActive) {
                val profile = appSettings.effectiveBluetoothLyricsProfile()
                try {
                    tickBluetoothLyrics(profile)
                } catch (e: Exception) {
                    Log.w(TAG, "Bluetooth lyrics tick failed", e)
                }
                delay(
                    if (profile.auto) autoLyricDelayMs(profile)
                    else profile.metadataUpdateIntervalMs
                        .coerceIn(
                            BluetoothLyricsFormatter.MIN_METADATA_UPDATE_INTERVAL_MS,
                            350
                        )
                        .toLong()
                )
            }
        }
    }

    private fun stopBluetoothLyricsLoop() {
        bluetoothLyricsLoopJob?.cancel()
        bluetoothLyricsLoopJob = null
        Log.i(TAG, "Bluetooth lyrics loop stopped")
    }

    private fun ensureServiceLyricsLoaded(
        song: Song,
        initialDelayMs: Long = 1200L,
        textMode: BluetoothLyricsTextMode = appSettings.effectiveBluetoothLyricsProfile().textMode
    ) {
        if (serviceLyricsLoadJob?.isActive == true) return
        val hasLyrics = currentLyricsSongId == song.id &&
            (currentLyricTexts.isNotEmpty() || currentPlainLyricsLines.isNotEmpty())
        val needsBaseLyrics = serviceLyricsLoadedSongId != song.id && !hasLyrics
        val now = SystemClock.elapsedRealtime()
        val needsRomanization =
            textMode == BluetoothLyricsTextMode.ROMANIZATION &&
                    serviceRomanizationLoadedSongId != song.id &&
                    now >= serviceRomanizationNextRetryAtMs &&
                    !currentLyricsHaveUsableRomanization(song.id)
        val needsTranslation =
            textMode == BluetoothLyricsTextMode.TRANSLATION &&
                serviceTranslationLoadedSongId != song.id &&
                now >= serviceTranslationNextRetryAtMs &&
                !currentLyricsHaveUsableTranslation(song.id)
        if (!needsBaseLyrics && !needsRomanization && !needsTranslation) return
        serviceLyricsLoadJob = serviceScope.launch {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            if (player.currentMediaItem?.mediaId != song.id) return@launch
            try {
                val stillHasLyrics = currentLyricsSongId == song.id &&
                    (currentLyricTexts.isNotEmpty() || currentPlainLyricsLines.isNotEmpty())
                if (serviceLyricsLoadedSongId != song.id && !stillHasLyrics) {
                    val baseLyrics = serviceMusicRepository.fetchLyrics(
                        artist = song.artist,
                        title = song.title,
                        songId = song.id,
                        songUri = song.uri,
                        album = song.album,
                        durationMs = song.duration,
                        sourcePreference = appSettings.lyricsSourcePreference.value,
                        requireRomanization = false,
                        requireTranslation = false
                    )
                    if (player.currentMediaItem?.mediaId != song.id) return@launch
                    applyServiceLyrics(
                        song = song,
                        data = baseLyrics,
                        requireRomanization = false,
                        requireTranslation = false
                    )
                    serviceLyricsLoadedSongId = song.id
                }

                if (
                    appSettings.effectiveBluetoothLyricsProfile().textMode == BluetoothLyricsTextMode.ROMANIZATION &&
                    serviceRomanizationLoadedSongId != song.id &&
                    !currentLyricsHaveUsableRomanization(song.id) &&
                    SystemClock.elapsedRealtime() >= serviceRomanizationNextRetryAtMs
                ) {
                    val attempt = ++serviceRomanizationAttemptCount
                    val retryDelay = serviceEnrichmentRetryDelaysMs[
                        (attempt - 1).coerceAtMost(serviceEnrichmentRetryDelaysMs.lastIndex)
                    ]
                    Log.d(TAG, "Romaji lookup attempt $attempt for '${song.title}'")
                    val romanizedLyrics = serviceMusicRepository.fetchLyrics(
                        artist = song.artist,
                        title = song.title,
                        songId = song.id,
                        songUri = song.uri,
                        album = song.album,
                        durationMs = song.duration,
                        sourcePreference = appSettings.lyricsSourcePreference.value,
                        requireRomanization = true
                    )
                    if (player.currentMediaItem?.mediaId != song.id) return@launch
                    if (
                        applyServiceLyrics(
                            song = song,
                            data = romanizedLyrics,
                            requireRomanization = true,
                            requireTranslation = false
                        )
                    ) {
                        serviceRomanizationLoadedSongId = song.id
                        serviceRomanizationAttemptCount = 0
                        serviceRomanizationNextRetryAtMs = 0L
                    } else {
                        serviceRomanizationNextRetryAtMs =
                            SystemClock.elapsedRealtime() + retryDelay
                        Log.d(
                            TAG,
                            "Romaji lookup attempt $attempt found no usable track; retry in ${retryDelay}ms"
                        )
                    }
                }

                if (
                    appSettings.effectiveBluetoothLyricsProfile().textMode ==
                        BluetoothLyricsTextMode.TRANSLATION &&
                    serviceTranslationLoadedSongId != song.id &&
                    !currentLyricsHaveUsableTranslation(song.id) &&
                    SystemClock.elapsedRealtime() >= serviceTranslationNextRetryAtMs
                ) {
                    val attempt = ++serviceTranslationAttemptCount
                    val retryDelay = serviceEnrichmentRetryDelaysMs[
                        (attempt - 1).coerceAtMost(serviceEnrichmentRetryDelaysMs.lastIndex)
                    ]
                    Log.d(TAG, "Translation lookup attempt $attempt for '${song.title}'")
                    val translatedLyrics = serviceMusicRepository.fetchLyrics(
                        artist = song.artist,
                        title = song.title,
                        songId = song.id,
                        songUri = song.uri,
                        album = song.album,
                        durationMs = song.duration,
                        sourcePreference = appSettings.lyricsSourcePreference.value,
                        requireRomanization = true,
                        requireTranslation = true
                    )
                    if (player.currentMediaItem?.mediaId != song.id) return@launch
                    val hasTranslation = translatedLyrics?.hasUsableTimedTranslation() == true
                    val hasRomanization = translatedLyrics?.hasUsableTimedRomanization() == true
                    val applied = when {
                        hasTranslation -> applyServiceLyrics(
                            song = song,
                            data = translatedLyrics,
                            requireRomanization = false,
                            requireTranslation = true
                        )
                        hasRomanization -> applyServiceLyrics(
                            song = song,
                            data = translatedLyrics,
                            requireRomanization = true,
                            requireTranslation = false
                        )
                        else -> false
                    }
                    if (hasTranslation && applied) {
                        serviceTranslationLoadedSongId = song.id
                        serviceTranslationAttemptCount = 0
                        serviceTranslationNextRetryAtMs = 0L
                    } else {
                        serviceTranslationNextRetryAtMs =
                            SystemClock.elapsedRealtime() + retryDelay
                        Log.d(
                            TAG,
                            "Translation lookup attempt $attempt found no usable track; " +
                                "retry in ${retryDelay}ms"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (
                    appSettings.effectiveBluetoothLyricsProfile().textMode == BluetoothLyricsTextMode.ROMANIZATION &&
                    !currentLyricsHaveUsableRomanization(song.id)
                ) {
                    val retryDelay = serviceEnrichmentRetryDelaysMs[
                        (serviceRomanizationAttemptCount - 1)
                            .coerceAtLeast(0)
                            .coerceAtMost(serviceEnrichmentRetryDelaysMs.lastIndex)
                    ]
                    serviceRomanizationNextRetryAtMs = SystemClock.elapsedRealtime() + retryDelay
                }
                if (
                    appSettings.effectiveBluetoothLyricsProfile().textMode ==
                        BluetoothLyricsTextMode.TRANSLATION &&
                    !currentLyricsHaveUsableTranslation(song.id)
                ) {
                    val retryDelay = serviceEnrichmentRetryDelaysMs[
                        (serviceTranslationAttemptCount - 1)
                            .coerceAtLeast(0)
                            .coerceAtMost(serviceEnrichmentRetryDelaysMs.lastIndex)
                    ]
                    serviceTranslationNextRetryAtMs = SystemClock.elapsedRealtime() + retryDelay
                }
                Log.w(TAG, "Service lyric load failed for '${song.title}'", e)
            }
        }
    }

    private fun applyServiceLyrics(
        song: Song,
        data: chromahub.rhythm.app.shared.data.model.LyricsData?,
        requireRomanization: Boolean,
        requireTranslation: Boolean
    ): Boolean {
        val synced = data?.syncedLyrics ?: return false
        val parsed = chromahub.rhythm.app.util.LyricsParser.parseLyrics(synced)
        if (parsed.isEmpty()) return false
        if (requireRomanization && !data.hasUsableTimedRomanization()) return false
        if (requireTranslation && !data.hasUsableTimedTranslation()) return false

        currentLyricTexts = parsed.map { it.text }
        currentLyricTranslations = parsed.map { it.translation ?: "" }
        currentLyricRomanizations = parsed.map { it.romanization ?: "" }
        currentLyricTimestamps = parsed.map { it.timestamp }.toLongArray()
        currentPlainLyricsLines = data.plainLyrics
            ?.split("\n")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        currentSyncedLyricsRaw = synced
        currentWordByWordLyrics = data.wordByWordLyrics
        currentLyricsSongId = song.id
        currentLyricsSource = data.source
        currentLyricIndex = -1
        if (data.hasUsableTimedRomanization()) {
            serviceRomanizationLoadedSongId = song.id
            serviceRomanizationAttemptCount = 0
            serviceRomanizationNextRetryAtMs = 0L
        }
        if (data.hasUsableTimedTranslation()) {
            serviceTranslationLoadedSongId = song.id
            serviceTranslationAttemptCount = 0
            serviceTranslationNextRetryAtMs = 0L
        }
        chromahub.rhythm.app.infrastructure.widget.glance.GlanceWidgetUpdater
            .updateLyrics(this@MediaPlaybackService, getProcessedLyricTexts(), -1)
        Log.d(
            TAG,
            "Service-loaded synced lyrics for '${song.title}' " +
                "(${parsed.size} lines, source=${data.source}, " +
                "romanization=$requireRomanization, translation=$requireTranslation)"
        )
        return true
    }

    /** Returns the active Bluetooth device's offset, or zero for non-Bluetooth output. */
    private fun resolvedBluetoothLyricsOffsetMs(): Long {
        return inSongTime(appSettings.effectiveBluetoothDisplayOffsetMs(
            appSettings.currentBluetoothDisplayDevice.value
        ))
    }

    /** A display delay is real time. At 1.5x the song moves 1.5 times as far during it. */
    private fun inSongTime(realMs: Int): Long =
        (realMs * player.playbackParameters.speed.toDouble()).toLong()

    private fun tickBluetoothLyrics(profile: BluetoothLyricsProfile) {
        if (!::player.isInitialized || !::appSettings.isInitialized) return
        val item = player.currentMediaItem ?: return
        val song = serviceBtCanonicalSong?.takeIf { it.id == item.mediaId }
            ?: convertMediaItemToSong(item)?.also { serviceBtCanonicalSong = it }
            ?: return
        // Defensive song-ownership check: never resolve or hold lyrics from another song.
        if (currentLyricsSongId != song.id &&
            (currentLyricsSongId != null || currentLyricTexts.isNotEmpty() || currentPlainLyricsLines.isNotEmpty())
        ) {
            clearLyricsState()
            (player as? RhythmForwardingPlayer)?.clearLyricMetadata()
            lastServiceBtLyricLine = null
            lastServiceBtLyricSongId = null
            bluetoothMetadataRateLimiter.reset()
            serviceBtCanonicalSong = song
        }
        val delivery = currentLyricsDelivery()
        publishCanonicalSessionIdentity(song, lyrics = delivery.metadata)
        if (!delivery.needsTiming) {
            if (lastServiceBtAppliedSongId != null) restoreServiceBtMetadata(song)
            lastServiceBtLyricLine = null
            lastServiceBtLyricSongId = null
            bluetoothMetadataRateLimiter.reset()
            return
        }
        ensureServiceLyricsLoaded(song, textMode = profile.textMode)
        val playbackPositionMs = player.currentPosition
        val ruler = bluetoothRulerLine()
        val line = ruler ?: resolveServiceBtLyricLine(
            song.id, playbackPositionMs + inSongTime(profile.offsetMs), profile = profile
        )
        // Keep the current text for the moment a new plan takes, instead of flashing the title.
        if (ruler == null && profile.auto && autoLyricPlanJob?.isActive == true) return
        lastServiceBtLyricSongId = song.id
        lastServiceBtLyricLine = line
        val nextLine = if (ruler == null && profile.auto && profile.showNextLine && currentLyricsSongId == song.id) {
            autoLyricPlan?.nextTextAfter(
                playbackPositionMs + inSongTime(profile.offsetMs - BluetoothLyricsAutoPlan.MANUAL_TIMING_MS))
        } else null
        // A repeated line still has to be sent when the one after it changes.
        val published = if (nextLine == null) line else "${line.orEmpty()}\n$nextLine"
        if (!bluetoothMetadataRateLimiter.shouldPublish(
                songId = song.id,
                line = published,
                nowMs = SystemClock.elapsedRealtime(),
                // The plan already keeps its lines MIN_GAP_MS apart. This only guards seeks.
                minimumIntervalMs = if (profile.auto) AUTO_LYRIC_GUARD_MS
                    else profile.metadataUpdateIntervalMs.toLong(),
                minChunkHoldMs = if (profile.auto) 0L else profile.minChunkHoldMs.toLong()
            )
        ) {
            autoLyricPending = profile.auto && published != lastPublishedAutoLine
            return
        }
        autoLyricPending = false
        lastPublishedAutoLine = published
        if (delivery.broadcast) {
            statusBroadcaster.broadcastMetadataChanged(
                song = song,
                position = player.currentPosition,
                queueSize = player.mediaItemCount,
                queuePosition = player.currentMediaItemIndex,
                bluetoothLyricsMode = true,
                currentLyricLine = line
            )
        }
        if (delivery.metadata) {
            Log.d(TAG, "Bluetooth lyric publish: path=${if (useForwardingBluetoothMetadata()) "forwarding" else "replace"}")
            applyServiceBtMetadata(song, line, nextLine)
        }
    }

    private fun resolveServiceBtLyricLine(
        songId: String,
        positionMs: Long,
        updateCurrentIndex: Boolean = true,
        profile: BluetoothLyricsProfile = appSettings.effectiveBluetoothLyricsProfile()
    ): String? {
        if (currentLyricsSongId != songId) return null
        if (profile.auto) {
            val plan = autoLyricPlan(songId, profile)
            if (plan != null) {
                val cue = plan.cueAt(positionMs - inSongTime(BluetoothLyricsAutoPlan.MANUAL_TIMING_MS)) ?: return null
                if (updateCurrentIndex) currentLyricIndex = cue.lineIndex
                return cue.text.ifEmpty { null }
            }
            if (autoLyricPlanJob?.isActive == true) return null
            // Planning failed: the manual settings below still show the lyrics.
        }
        val resolved = BluetoothLyricsFormatter.resolveLine(
            positionMs = positionMs,
            timestamps = currentLyricTimestamps,
            texts = currentLyricTexts,
            mode = profile.textMode,
            translations = currentLyricTranslations,
            romanizations = currentLyricRomanizations,
            tuning = BluetoothLyricsFormatter.Tuning(
                maxChunkChars = profile.maxChunkChars,
                scrollCharsPerSecond = profile.scrollCharsPerSecond,
                minChunkHoldMs = profile.minChunkHoldMs
            )
        ) ?: return null
        if (updateCurrentIndex) currentLyricIndex = resolved.sourceLineIndex
        return resolved.text
    }

    private class AutoLyricPlanKey(
        val songId: String, val timestamps: LongArray, val texts: List<String>,
        val translations: List<String>, val romanizations: List<String>,
        val mode: BluetoothLyricsTextMode, val panelDigits: Int, val scrolls: Boolean, val speed: Float
    ) {
        fun matches(other: AutoLyricPlanKey?): Boolean = other != null && songId == other.songId &&
            timestamps === other.timestamps && texts === other.texts &&
            translations === other.translations && romanizations === other.romanizations &&
            mode == other.mode && panelDigits == other.panelDigits && scrolls == other.scrolls && speed == other.speed
    }

    private var autoLyricPlanKey: AutoLyricPlanKey? = null
    private var autoLyricPlan: BluetoothLyricsAutoPlan? = null
    private var autoLyricPlanJob: kotlinx.coroutines.Job? = null
    private var autoLyricPending = false
    private var lastPublishedAutoLine: String? = null

    private fun clearAutoLyricPlan() {
        autoLyricPlanJob?.cancel()
        autoLyricPlanJob = null
        autoLyricPlanKey = null
        autoLyricPlan = null
        autoLyricPending = false
    }

    /** Planned once per song and display setting, off the main thread. Null until it is ready. */
    private fun autoLyricPlan(songId: String, profile: BluetoothLyricsProfile): BluetoothLyricsAutoPlan? {
        val key = AutoLyricPlanKey(songId, currentLyricTimestamps, currentLyricTexts, currentLyricTranslations,
            currentLyricRomanizations, profile.textMode, profile.panelDigits, profile.panelScrolls,
            player.playbackParameters.speed)
        if (key.matches(autoLyricPlanKey)) return autoLyricPlan
        clearAutoLyricPlan()
        autoLyricPlanKey = key
        val synced = currentSyncedLyricsRaw
        val wordByWord = currentWordByWordLyrics
        autoLyricPlanJob = serviceScope.launch {
            val plan = withContext(Dispatchers.Default) {
                runCatching {
                    val texts = BluetoothLyricsFormatter.selectTexts(
                        key.mode, key.texts, key.translations, key.romanizations)
                    val timed = runCatching { BluetoothLyricsWordTiming.read(synced, wordByWord) }
                        .getOrDefault(emptyList())
                    BluetoothLyricsAutoPlan.build(
                        timestamps = key.timestamps,
                        texts = texts,
                        wordStarts = BluetoothLyricsWordTiming.align(key.timestamps, texts, timed),
                        panelDigits = key.panelDigits,
                        scrolls = key.scrolls,
                        speed = key.speed,
                        originals = key.texts
                    )
                }.onFailure { Log.w(TAG, "Bluetooth lyrics Auto plan failed", it) }.getOrNull()
            }
            if (key === autoLyricPlanKey) autoLyricPlan = plan
        }
        return null
    }

    /** Wakes at the next planned line instead of polling, and often enough to follow a seek. */
    private fun autoLyricDelayMs(profile: BluetoothLyricsProfile): Long {
        if (autoLyricPending || autoLyricPlanJob?.isActive == true) return AUTO_LYRIC_RETRY_MS
        val position = player.currentPosition + inSongTime(profile.offsetMs - BluetoothLyricsAutoPlan.MANUAL_TIMING_MS)
        val untilNext = autoLyricPlan?.untilNextMs(position) ?: return AUTO_LYRIC_MAX_DELAY_MS
        val speed = player.playbackParameters.speed.coerceAtLeast(0.1f)
        return (untilNext / speed).toLong().coerceIn(AUTO_LYRIC_MIN_DELAY_MS, AUTO_LYRIC_MAX_DELAY_MS)
    }

    /** A changing last character, past the visible edge, restarts scrolling so the ruler stays put. */
    private fun bluetoothRulerLine(): String? {
        val remaining = appSettings.bluetoothRulerUntilMs.value - SystemClock.elapsedRealtime()
        if (remaining <= 0L) return null
        return BluetoothLyricsAutoPlan.RULER + if (remaining / 1_500L % 2L == 0L) "a" else "b"
    }

    private fun applyServiceBtMetadata(song: Song, line: String?, nextLine: String? = null) {
        try {
            val idx = player.currentMediaItemIndex
            if (idx < 0 || idx >= player.mediaItemCount) return
            val current = player.getMediaItemAt(idx)
            if (current.mediaId != song.id) return
            val merged = listOf(song.title, song.artist)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .joinToString(" - ")
                .ifBlank { song.title }
            // Avoid leaving AVRCP displays stuck on "No lyrics" during instrumental gaps.
            val title = line?.takeIf { it.isNotBlank() } ?: song.title.ifBlank { merged }
            val album = BluetoothLyricsAutoPlan.albumRow(song.album, nextLine)
            val forwarding = player as? RhythmForwardingPlayer
            // Player transition callbacks can be asynchronous. Mark this before dispatch so the
            // first lyric update after a cold start cannot clear its own freshly loaded lyrics.
            lastServiceBtAppliedSongId = song.id
            if (useForwardingBluetoothMetadata() && forwarding != null) {
                forwarding.injectLyricMetadata(title, merged, song.id, album)
            } else {
                // Ensure any prior forwarding-only override from a headphone session does not
                // shadow the replaced item metadata when switching to a car AVRCP device.
                forwarding?.clearLyricMetadata()
                val updated = current.mediaMetadata.buildUpon()
                    .setTitle(title)
                    .setArtist(merged)
                    .apply { if (album != null) setAlbumTitle(album) }
                    .setExtras(buildServiceBtCanonicalMetadataExtras(song, current.mediaMetadata.extras))
                    .build()
                val updatedItem = current.buildUpon().setMediaMetadata(updated).build()
                if (forwarding != null) {
                    forwarding.replaceLyricMetadata(idx, updatedItem)
                } else {
                    player.replaceMediaItem(idx, updatedItem)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to apply Bluetooth lyric metadata", e)
        }
    }

    private fun restoreServiceBtMetadata(song: Song) {
        try {
            val forwarding = player as? RhythmForwardingPlayer
            // Always clear forwarding override first so switching between car (replace) and
            // headphone (forwarding) paths never leaves stale metadata on either layer.
            forwarding?.clearLyricMetadata()
            val idx = player.currentMediaItemIndex
            if (idx < 0 || idx >= player.mediaItemCount) return
            val current = player.getMediaItemAt(idx)
            val md = current.mediaMetadata
            if (md.title?.toString() == song.title && md.artist?.toString() == song.artist &&
                (song.album.isBlank() || md.albumTitle?.toString() == song.album)
            ) {
                lastServiceBtAppliedSongId = null
                return
            }
            val restored = md.buildUpon()
                .setTitle(song.title)
                .setArtist(song.artist)
                .apply { if (song.album.isNotBlank()) setAlbumTitle(song.album) }
                .setExtras(buildServiceBtCanonicalMetadataExtras(song, md.extras))
                .build()
            val restoredItem = current.buildUpon().setMediaMetadata(restored).build()
            if (forwarding != null) {
                forwarding.replaceLyricMetadata(idx, restoredItem)
            } else {
                player.replaceMediaItem(idx, restoredItem)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore standard metadata", e)
        } finally {
            lastServiceBtAppliedSongId = null
        }
    }

    private var lastCanonicalSessionIdentity: List<String>? = null

    /** Stable identity for media-session observers, separate from changing display lyrics. */
    private fun publishCanonicalSessionIdentity(
        song: Song?,
        lyrics: Boolean = ::appSettings.isInitialized && currentLyricsDelivery().metadata
    ) {
        val session = mediaSession ?: return
        val identity = listOf(song?.id.orEmpty(), song?.title.orEmpty(), song?.artist.orEmpty(),
            song?.album.orEmpty(), lyrics.toString())
        if (identity == lastCanonicalSessionIdentity) return
        val extras = Bundle(session.sessionExtras).apply {
            putInt("chromahub.rhythm.app.extra.identity_version", 1)
            putString("chromahub.rhythm.app.extra.original_media_id", song?.id.orEmpty())
            putString(METADATA_EXTRA_ORIGINAL_TITLE, song?.title.orEmpty())
            putString(METADATA_EXTRA_ORIGINAL_ARTIST, song?.artist.orEmpty())
            putString(METADATA_EXTRA_ORIGINAL_ALBUM, song?.album.orEmpty())
            putBoolean("chromahub.rhythm.app.extra.lyrics_active", lyrics)
        }
        session.setSessionExtras(extras)
        lastCanonicalSessionIdentity = identity
    }

    private fun buildServiceBtCanonicalMetadataExtras(
        song: Song,
        existingExtras: Bundle?
    ): Bundle = Bundle(existingExtras ?: Bundle()).apply {
        putString(METADATA_EXTRA_ORIGINAL_TITLE, song.title)
        putString(METADATA_EXTRA_ORIGINAL_ARTIST, song.artist)
        putString(METADATA_EXTRA_ORIGINAL_ALBUM, song.album)
    }
    
    /**
     * Helper function to convert MediaItem to Song for scrobbling and widgets
     */
    private fun convertMediaItemToSong(mediaItem: MediaItem): Song? {
        return try {
            val extras = mediaItem.mediaMetadata.extras
            val canonicalTitle = extras?.getString(METADATA_EXTRA_ORIGINAL_TITLE)
            val canonicalArtist = extras?.getString(METADATA_EXTRA_ORIGINAL_ARTIST)
            val canonicalAlbum = extras?.getString(METADATA_EXTRA_ORIGINAL_ALBUM)

            Song(
                id = mediaItem.mediaId,
                title = canonicalTitle
                    ?.takeIf { it.isNotBlank() }
                    ?: mediaItem.mediaMetadata.title?.toString()
                    ?: "Unknown",
                artist = canonicalArtist
                    ?.takeIf { it.isNotBlank() }
                    ?: mediaItem.mediaMetadata.artist?.toString()
                    ?: "Unknown",
                album = canonicalAlbum
                    ?.takeIf { it.isNotBlank() }
                    ?: mediaItem.mediaMetadata.albumTitle?.toString()
                    ?: "",
                uri = mediaItem.requestMetadata.mediaUri ?: Uri.EMPTY,
                artworkUri = mediaItem.mediaMetadata.artworkUri,
                duration = player.duration.takeIf { it > 0 } ?: 0L,
                trackNumber = 0,
                year = 0,
                genre = "",
                albumId = "",
                albumArtist = mediaItem.mediaMetadata.albumArtist?.toString()
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error converting MediaItem to Song", e)
            null
        }
    }
    
    private fun updateWidgetFromMediaItem(mediaItem: MediaItem?) {
        if (!appSettings.widgetAutoUpdate.value) {
            return
        }
        if (mediaItem != null) {
            val song = convertMediaItemToSong(mediaItem)
            if (song != null) {
                val isFavorite = isCurrentSongFavorite()
                val hasPrevious = player.hasPreviousMediaItem()
                val hasNext = player.hasNextMediaItem()
                val isShuffleEnabled = player.shuffleModeEnabled
                val repeatMode = player.repeatMode
                val snapshotKey = buildString {
                    append(song.id)
                    append('|')
                    append(player.isPlaying)
                    append('|')
                    append(hasPrevious)
                    append('|')
                    append(hasNext)
                    append('|')
                    append(isFavorite)
                    append('|')
                    append(isShuffleEnabled)
                    append('|')
                    append(repeatMode)
                }

                if (snapshotKey == lastWidgetSnapshotKey) {
                    return
                }
                lastWidgetSnapshotKey = snapshotKey

                WidgetUpdater.updateWidget(this, song, player.isPlaying, hasPrevious, hasNext, isFavorite, isShuffleEnabled, repeatMode)
            } else {
                if (lastWidgetSnapshotKey == "empty|false") {
                    return
                }
                lastWidgetSnapshotKey = "empty|false"
                WidgetUpdater.updateWidget(this, null, false)
            }
        } else {
            if (lastWidgetSnapshotKey == "empty|false") {
                return
            }
            lastWidgetSnapshotKey = "empty|false"
            WidgetUpdater.updateWidget(this, null, false)
        }
    }

    private fun playRandomFromCurrentQueue() {
        val queueSize = player.mediaItemCount
        if (queueSize <= 0) {
            Log.w(TAG, "Cannot start explore playback: queue is empty")
            return
        }

        val randomIndex = if (queueSize == 1) 0 else kotlin.random.Random.nextInt(queueSize)
        player.seekTo(randomIndex, 0L)
        player.playWhenReady = true
        player.play()

        serviceScope.launch {
            delay(120)
            updateWidgetFromMediaItem(player.currentMediaItem)
        }
    }

    // Sleep Timer functionality
    private var sleepTimerOriginalVolume: Float? = null

    private fun launchTimerCoroutine(startTime: Long, durationMs: Long, fadeOut: Boolean, pauseOnly: Boolean): Job {
        return serviceScope.launch {
            val localStartTime = startTime
            val localFadeOut = fadeOut
            val localPauseOnly = pauseOnly

            try {
                if (localFadeOut && durationMs > 10000) {
                    var remainingTime = durationMs
                    while (remainingTime > 10000) {
                        delay(1000)
                        remainingTime = durationMs - (System.currentTimeMillis() - localStartTime)
                        if (remainingTime <= 0) break
                        broadcastSleepTimerStatus()
                    }

                    val originalVolume = player.volume
                    sleepTimerOriginalVolume = originalVolume
                    rhythmPlayerEngine.isInternalVolumeAdjustment = true
                    val fadeSteps = 100
                    val fadeInterval = 10000L / fadeSteps

                    for (i in fadeSteps downTo 0) {
                        val volume = originalVolume * (i.toFloat() / fadeSteps)
                        player.volume = volume
                        delay(fadeInterval)
                        if (i % 10 == 0) {
                            broadcastSleepTimerStatus()
                        }
                    }
                } else {
                    var remainingTime = durationMs
                    while (remainingTime > 0) {
                        delay(1000)
                        remainingTime = durationMs - (System.currentTimeMillis() - localStartTime)
                        if (remainingTime <= 0) break
                        broadcastSleepTimerStatus()
                    }
                }

                if (localPauseOnly) {
                    player.pause()
                    Log.d(TAG, "Sleep timer paused playback")
                } else {
                    player.stop()
                    Log.d(TAG, "Sleep timer stopped playback")
                }

                if (localFadeOut) {
                    sleepTimerOriginalVolume?.let { player.volume = it }
                }
                rhythmPlayerEngine.isInternalVolumeAdjustment = false

                resetSleepTimer()

            } catch (e: CancellationException) {
                Log.d(TAG, "Sleep timer was cancelled")
                rhythmPlayerEngine.isInternalVolumeAdjustment = false
            } catch (e: Exception) {
                Log.e(TAG, "Error in sleep timer", e)
                rhythmPlayerEngine.isInternalVolumeAdjustment = false
                resetSleepTimer()
            } finally {
                rhythmPlayerEngine.isInternalVolumeAdjustment = false
                broadcastSleepTimerStatus()
            }
        }
    }

    fun startSleepTimer(durationMs: Long, fadeOut: Boolean = true, pauseOnly: Boolean = false) {
        Log.d(TAG, "Starting sleep timer: ${durationMs}ms, fadeOut: $fadeOut, pauseOnly: $pauseOnly")
        stopSleepTimer()

        if (durationMs <= 0) {
            Log.e(TAG, "Invalid sleep timer duration: $durationMs")
            return
        }

        sleepTimerDurationMs = durationMs
        sleepTimerStartTime = System.currentTimeMillis()
        fadeOutEnabled = fadeOut
        pauseOnlyEnabled = pauseOnly

        broadcastSleepTimerStatus()

        sleepTimerJob = launchTimerCoroutine(sleepTimerStartTime, durationMs, fadeOut, pauseOnly)
        Log.d(TAG, "Sleep timer job started for ${durationMs}ms")
    }

    fun extendSleepTimer() {
        if (sleepTimerDurationMs <= 0L || sleepTimerStartTime <= 0L) return

        val now = System.currentTimeMillis()
        if (now - lastVolumeExtendTimeMs < 3000) return
        lastVolumeExtendTimeMs = now

        Log.d(TAG, "Extending sleep timer due to volume change")

        val duration = sleepTimerDurationMs
        val fadeOut = fadeOutEnabled
        val pauseOnly = pauseOnlyEnabled

        sleepTimerJob?.cancel()
        sleepTimerJob = null
        rhythmPlayerEngine.isInternalVolumeAdjustment = false

        sleepTimerStartTime = now
        sleepTimerJob = launchTimerCoroutine(now, duration, fadeOut, pauseOnly)
        broadcastSleepTimerStatus()
        Log.d(TAG, "Sleep timer extended for ${duration}ms")
    }

    fun stopSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null

        if (fadeOutEnabled) {
            sleepTimerOriginalVolume?.let { player.volume = it }
        }
        rhythmPlayerEngine.isInternalVolumeAdjustment = false

        resetSleepTimer()
        broadcastSleepTimerStatus()
        Log.d(TAG, "Sleep timer stopped")
    }

    fun getRemainingTimeMs(): Long {
        if (sleepTimerDurationMs <= 0L || sleepTimerStartTime <= 0L) {
            return 0L
        }

        val elapsed = System.currentTimeMillis() - sleepTimerStartTime
        return maxOf(0L, sleepTimerDurationMs - elapsed)
    }

    private fun resetSleepTimer() {
        sleepTimerDurationMs = 0L
        sleepTimerStartTime = 0L
        fadeOutEnabled = true
        pauseOnlyEnabled = false
    }
    
    private fun broadcastSleepTimerStatus() {
        val timerActive = isSleepTimerActive()
        val remainingTimeMs = getRemainingTimeMs()

        val intent = Intent(BROADCAST_SLEEP_TIMER_STATUS).apply {
            putExtra(EXTRA_TIMER_ACTIVE, timerActive)
            putExtra(EXTRA_REMAINING_TIME, remainingTimeMs)
            putExtra(EXTRA_TOTAL_TIME, sleepTimerDurationMs)
            setPackage(packageName)
        }
        sendBroadcast(intent)

        if (timerActive && sleepTimerDurationMs > 0L) {
            updateSleepTimerProgressNotification(
                remainingMs = remainingTimeMs,
                totalMs = sleepTimerDurationMs,
                pauseOnly = pauseOnlyEnabled
            )
        } else {
            cancelSleepTimerProgressNotification()
        }
    }

    private fun updateSleepTimerProgressNotification(
        remainingMs: Long,
        totalMs: Long,
        pauseOnly: Boolean
    ) {
        val safeTotalSeconds = (totalMs / 1000L).coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val remainingSeconds = (remainingMs / 1000L).coerceIn(0L, safeTotalSeconds.toLong()).toInt()
        val completedSeconds = (safeTotalSeconds - remainingSeconds).coerceIn(0, safeTotalSeconds)

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            2001,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = getString(chromahub.rhythm.app.R.string.notification_sleep_timer_title)
        val timeText = formatSleepTimerDuration(remainingMs)
        val content = if (pauseOnly) {
            getString(chromahub.rhythm.app.R.string.notification_sleep_timer_pause_in, timeText)
        } else {
            getString(chromahub.rhythm.app.R.string.notification_sleep_timer_stop_in, timeText)
        }

        val notification = NotificationCompat.Builder(this, SLEEP_TIMER_CHANNEL_ID)
            .setSmallIcon(chromahub.rhythm.app.R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setProgress(safeTotalSeconds, completedSeconds, false)
            .setContentIntent(pendingIntent)
            .build()

        val appSettings = chromahub.rhythm.app.shared.data.model.AppSettings.getInstance(this)
        if (!appSettings.sleepTimerNotificationsEnabled.value) {
            return
        }

        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(SLEEP_TIMER_NOTIFICATION_ID, notification)
    }

    private fun cancelSleepTimerProgressNotification() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(SLEEP_TIMER_NOTIFICATION_ID)
    }

    private fun formatSleepTimerDuration(milliseconds: Long): String {
        val totalSeconds = (milliseconds / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L

        return if (hours > 0L) {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
        }
    }
    
    private fun getPlayerAudioSessionId(): Int {
        return musicAssistantPlayer?.sessionId ?: if (::rhythmPlayerEngine.isInitialized) rhythmPlayerEngine.getAudioSessionId() else 0
    }

    /**
     * Announces the active player session to system and third-party audio effects.
     *
     * ExoPlayer exposes an audio session ID but does not announce that session on every
     * device. Conventional-mode effects such as JamesDSP rely on these broadcasts to
     * attach their engine to the app's session. Keep the OPEN/CLOSE pair balanced when
     * the dual-player engine swaps sessions or the service shuts down.
     */
    @Synchronized
    private fun updateExternalAudioEffectSession(audioSessionId: Int) {
        if (externalAudioEffectSessionId == audioSessionId) return

        if (externalAudioEffectSessionId != 0) {
            sendAudioEffectSessionBroadcast(
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION,
                externalAudioEffectSessionId
            )
            externalAudioEffectSessionId = 0
        }

        if (audioSessionId != 0) {
            sendAudioEffectSessionBroadcast(
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION,
                audioSessionId
            )
            externalAudioEffectSessionId = audioSessionId
        }
        chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateDsp {
            it.copy(
                externalEffectSessionSent = externalAudioEffectSessionId,
                platformEqualizerAttached = equalizer != null
            )
        }
    }

    private fun sendAudioEffectSessionBroadcast(action: String, audioSessionId: Int) {
        try {
            sendBroadcast(Intent(action).apply {
                putExtra(AudioEffect.EXTRA_AUDIO_SESSION, audioSessionId)
                putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
            })
            Log.d(TAG, "Audio effect session broadcast: action=$action, session=$audioSessionId")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to broadcast audio effect session $audioSessionId", e)
        }
    }

    // Audio Effects (Equalizer) functionality
    fun getAudioSessionId(): Int {
        return try {
            getPlayerAudioSessionId()
        } catch (e: Exception) {
            Log.e(TAG, "Error getting audio session ID", e)
            0
        }
    }
    
    private fun initializeRhythmProcessors() {
        if (rhythmBassBoostProcessor == null) {
            Log.w(TAG, "Rhythm bass boost processor is null, creating new instance")
            try {
                rhythmBassBoostProcessor = chromahub.rhythm.app.infrastructure.audio.RhythmBassBoostProcessor()
                isBassBoostAvailable = true
                appSettings.setBassBoostAvailable(true)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create bass boost processor", e)
                isBassBoostAvailable = false
                appSettings.setBassBoostAvailable(false)
            }
        }
        
        if (rhythmSpatializationProcessor == null) {
            Log.w(TAG, "Rhythm spatialization processor is null, creating new instance")
            try {
                rhythmSpatializationProcessor = chromahub.rhythm.app.infrastructure.audio.RhythmSpatializationProcessor()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create spatialization processor", e)
            }
        }
        
        if (rhythmMonoAudioProcessor == null) {
            Log.w(TAG, "Rhythm mono audio processor is null, creating new instance")
            try {
                rhythmMonoAudioProcessor = chromahub.rhythm.app.infrastructure.audio.RhythmMonoAudioProcessor()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create mono audio processor", e)
            }
        }
    }

    fun initializeAudioEffects() {
        // Initialize Rhythm processors unconditionally, they don't need session IDs
        initializeRhythmProcessors()

        val requestedSessionId = try {
            getPlayerAudioSessionId()
        } catch (e: Exception) {
            Log.e(TAG, "Error reading audio session ID", e)
            0
        }

        updateExternalAudioEffectSession(requestedSessionId)

        if (requestedSessionId == 0) {
            Log.w(TAG, "Invalid audio session ID (0), skipping effects initialization")
            return
        }

        pendingAudioEffectsSessionId = requestedSessionId

        if (audioEffectsInitJob?.isActive == true) {
            Log.d(TAG, "Audio effects initialization already in progress; queued latest session: $requestedSessionId")
            return
        }

        audioEffectsInitJob = serviceScope.launch(Dispatchers.Default) {
            while (isActive) {
                val audioSessionId = pendingAudioEffectsSessionId
                pendingAudioEffectsSessionId = 0
                if (audioSessionId == 0) {
                    break
                }

                audioEffectsInitMutex.withLock {
                    initializeAudioEffectsInternal(audioSessionId)
                }
            }
        }
    }

    private suspend fun initializeAudioEffectsInternal(audioSessionId: Int) {
        try {
            isInitializingAudioEffects = true
            val equalizerShouldBeEnabled = appSettings.equalizerEnabled.value

            // STATE_READY and session callbacks can arrive more than once for the same
            // ExoPlayer session. Avoid effect churn: repeatedly disconnecting/recreating
            // an effect is unsafe on AudioFlinger and was the trigger for the observed
            // createEffect/disconnect timeout.
            if (audioEffectsInitialized && currentAudioEffectsSessionId == audioSessionId &&
                (!equalizerShouldBeEnabled || equalizer != null)
            ) {
                // Nothing changed at the AudioFlinger boundary. Settings changes are
                // applied by their explicit actions; do not rewrite bands on every
                // duplicate STATE_READY callback.
                if (!equalizerShouldBeEnabled && equalizer != null) {
                    try {
                        equalizer?.release()
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to release disabled platform Equalizer", e)
                    }
                    equalizer = null
                }
                return
            }

            Log.d(TAG, "Initializing audio effects with session ID: $audioSessionId (previously initialized: $audioEffectsInitialized)")

            // Release the old session-bound effect only when moving to a new session.
            try {
                equalizer?.release()
                equalizer = null

                // Reset Rhythm processors
                rhythmBassBoostProcessor?.reset()
                rhythmSpatializationProcessor?.reset()

                Log.d(TAG, "Released existing audio effects before reinitialization")

                // Small non-blocking delay to allow Android AudioFlinger to fully release resources.
                delay(50)
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing existing effects: ${e.message}")
            }

            if (getPlayerAudioSessionId() != audioSessionId) return

            // Do not allocate a platform effect when the user has EQ disabled. A flat,
            // enabled hardware Equalizer is still a real AudioFlinger effect and conflicts
            // with global DSP engines such as JamesDSP.
            if (equalizerShouldBeEnabled) {
                try {
                    equalizer = android.media.audiofx.Equalizer(0, audioSessionId).apply {
                        enabled = false
                    }
                    Log.d(TAG, "Equalizer initialized with ${equalizer?.numberOfBands} bands for session $audioSessionId")
                } catch (e: Exception) {
                    Log.w(TAG, "Equalizer is not available on this device: ${e.message}")
                    equalizer = null
                }
            } else {
                Log.d(TAG, "Platform Equalizer disabled; skipping AudioFlinger effect allocation for session $audioSessionId")
            }

            // Initialize Rhythm audio processors (replaces Android BassBoost and Spatializer)
            // Processors are created unconditionally now, just load their settings here
            Log.d(TAG, "Loading Rhythm processor settings")

            // Load saved settings and apply them
            loadSavedAudioEffects()

            // Mark as successfully initialized
            audioEffectsInitialized = true
            currentAudioEffectsSessionId = audioSessionId
            chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateDsp {
                it.copy(platformEqualizerAttached = equalizer != null)
            }
            Log.d(TAG, "Audio effects initialization completed successfully")

        } catch (e: Exception) {
            Log.e(TAG, "Error initializing audio effects", e)
            audioEffectsInitialized = false
        } finally {
            isInitializingAudioEffects = false
        }
    }
    
    private fun loadSavedAudioEffects() {
        try {
            if (isEffectBypassActive()) {
                Log.i(TAG, "Effect bypass active (usbBitPerfect=${isUsbDspBypassActive()}, liteOffload=${isLiteModeOffloadEnforced()}), setting flat EQ and bypassing DSP audio effects")
                withEqualizerSafe("effect bypass flat EQ", Unit) { eq ->
                    val numberOfBands = eq.numberOfBands.toInt()
                    for (i in 0 until numberOfBands) {
                        eq.setBandLevel(i.toShort(), 0)
                    }
                }
                setEqualizerEnabledSafe(false)
                rhythmBassBoostProcessor?.setEnabled(false)
                rhythmSpatializationProcessor?.setEnabled(false)
                rhythmMonoAudioProcessor?.setEnabled(false)
                return
            }

            if (equalizer != null) {
                val shouldBeEnabled = appSettings.equalizerEnabled.value
                Log.d(TAG, "Loading saved effects - EQ should be enabled: $shouldBeEnabled")
                
                if (shouldBeEnabled) {
                    val pending = pendingEqualizerLevels
                    if (pending != null) {
                        pendingEqualizerLevels = null
                        applyEqualizerPreset(pending)
                    } else {
                        val bandLevelsString = appSettings.equalizerBandLevels.value
                        val bandLevels = bandLevelsString.split(",").mapNotNull { it.toFloatOrNull() }
                        if (bandLevels.isNotEmpty()) {
                            applyEqualizerPreset(bandLevels.toFloatArray())
                        }
                    }
                    // Enable equalizer AFTER applying levels to avoid audio glitches
                    setEqualizerEnabledSafe(true)
                } else {
                    pendingEqualizerLevels = null
                    // EQ-off means no platform effect. If an older service instance left
                    // one attached, release it so JamesDSP can own the route cleanly.
                    equalizer?.release()
                    equalizer = null
                    Log.d(TAG, "Platform Equalizer disabled; no session effect retained")
                }
                
                if (shouldBeEnabled) {
                    val actualState = getEqualizerEnabledSafe()
                    if (!actualState) {
                        Log.d(TAG, "Equalizer remains disabled until its saved settings are applied")
                    }
                }
            } else {
                Log.w(TAG, "Cannot load saved equalizer settings: equalizer is null")
            }
            
            // Load Rhythm bass boost settings
            val bassBoostShouldBeEnabled = appSettings.bassBoostEnabled.value
            if (rhythmBassBoostProcessor != null) {
                rhythmBassBoostProcessor?.setEnabled(bassBoostShouldBeEnabled)
                if (bassBoostShouldBeEnabled) {
                    rhythmBassBoostProcessor?.setStrength(appSettings.bassBoostStrength.value.toShort())
                }
                Log.d(TAG, "Rhythm bass boost loaded: enabled=$bassBoostShouldBeEnabled, strength=${rhythmBassBoostProcessor?.getStrength()}")
            } else {
                Log.w(TAG, "Cannot load bass boost settings: Rhythm processor is null")
            }
            
            // Load Rhythm spatialization settings
            val virtualizerEnabled = appSettings.virtualizerEnabled.value
            virtualizerStrength = appSettings.virtualizerStrength.value.toShort()
            if (rhythmSpatializationProcessor != null) {
                rhythmSpatializationProcessor?.setEnabled(virtualizerEnabled)
                rhythmSpatializationProcessor?.setStrength(virtualizerStrength)
                Log.d(TAG, "Rhythm spatialization loaded: enabled=$virtualizerEnabled, strength=$virtualizerStrength")
            } else {
                Log.d(TAG, "Cannot load spatialization settings: Rhythm processor is null")
            }
            
            // Load Rhythm mono audio settings
            val monoAudioEnabled = appSettings.monoAudioEnabled.value
            if (rhythmMonoAudioProcessor != null) {
                rhythmMonoAudioProcessor?.setEnabled(monoAudioEnabled)
                Log.d(TAG, "Rhythm mono audio loaded: enabled=$monoAudioEnabled")
            }
            
            Log.d(TAG, "Loaded saved audio effects - EQ: ${appSettings.equalizerEnabled.value}, Bass: ${appSettings.bassBoostEnabled.value}, Virtualizer: ${appSettings.virtualizerEnabled.value}, Mono: ${appSettings.monoAudioEnabled.value}")
            if (::rhythmPlayerEngine.isInitialized) {
                rhythmPlayerEngine.updateTrackSelectionParameters()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading saved audio effects", e)
        }
    }
    
    fun setEqualizerEnabled(enabled: Boolean) {
        if (enabled && isEffectBypassActive()) {
            Log.i(TAG, "Cannot enable equalizer: DSP effect bypass is active")
            return
        }

        if (enabled && equalizer == null) {
            Log.w(TAG, "Attempting to enable equalizer but equalizer is null. Will reinitialize.")
            // Try to initialize if we have a valid session ID
            if (getPlayerAudioSessionId() != 0) {
                initializeAudioEffects()
            } else {
                Log.e(TAG, "Cannot enable equalizer: invalid audio session ID")
                return
            }
        }
        
        if (enabled) {
            // Restore saved band levels first before enabling to avoid dynamic transition glitch
            val bandLevelsString = appSettings.equalizerBandLevels.value
            val bandLevels = bandLevelsString.split(",").mapNotNull { it.toFloatOrNull() }
            if (bandLevels.isNotEmpty()) {
                applyEqualizerPreset(bandLevels.toFloatArray())
            }
            
            val actualState = setEqualizerEnabledWithVolumeGuard(true)
            Log.d(TAG, "Equalizer enabled: true, actual state: $actualState")
            if (!actualState) {
                Log.e(TAG, "Equalizer state mismatch! Requested: true, Actual: false")
            }
        } else {
            val actualState = setEqualizerEnabledWithVolumeGuard(false)
            // A disabled EQ must not remain registered as a session effect: global DSP
            // engines (JamesDSP, Wavelet, etc.) need the route free. The transition guard
            // above prevents an audible click; this single release removes the conflict.
            try {
                equalizer?.release()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to release platform Equalizer after disable", e)
            }
            equalizer = null
            Log.d(TAG, "Equalizer disabled and platform session effect released (actual=$actualState)")
        }
    }
    
    fun setEqualizerBandLevel(band: Short, level: Short) {
        try {
            val bandLevelsString = appSettings.equalizerBandLevels.value
            val bandLevels = bandLevelsString.split(",").mapNotNull { it.toFloatOrNull() }
            
            if (bandLevels.isNotEmpty()) {
                applyEqualizerPreset(bandLevels.toFloatArray())
                Log.d(TAG, "Re-applied equalizer preset with headroom after band $band change")
            } else {
                equalizer?.let { eq ->
                    val range = eq.bandLevelRange
                    val clamped = level.coerceIn(range[0], range[1])
                    withEqualizerSafe("setBandLevel", Unit) {
                        it.setBandLevel(band, clamped)
                    }
                    Log.d(TAG, "Set equalizer band $band to level $clamped")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error setting equalizer band level", e)
        }
    }
    
    fun getEqualizerBandLevel(band: Short): Short {
        return withEqualizerSafe("band level read", 0) { it.getBandLevel(band) }
    }
    
    fun getNumberOfBands(): Short {
        return withEqualizerSafe("band count read", 0) { it.numberOfBands }
    }
    
    fun getBandFreqRange(band: Short): IntArray? {
        return withEqualizerSafe("band frequency range read", null) { it.getBandFreqRange(band) }
    }
    
    fun isEqualizerSupported(): Boolean {
        // All devices now support equalizer with software implementation
        return true
    }
    
    /**
     * Get diagnostic information about audio effects state for debugging
     */
    fun getEqualizerDiagnostics(): String {
        return buildString {
            appendLine("=== Audio Effects Diagnostics ===")
            appendLine("Audio effects initialized: $audioEffectsInitialized")
            appendLine("Currently initializing: $isInitializingAudioEffects")
            appendLine("Audio session ID: ${getPlayerAudioSessionId()}")
            appendLine("")
            appendLine("--- Equalizer ---")
            appendLine("Equalizer object: ${if (equalizer != null) "initialized" else "null"}")
            equalizer?.let { eq ->
                appendLine("Enabled state: ${withEqualizerSafe("diagnostics enabled read", false) { it.enabled }}")
                val bandCount = withEqualizerSafe("diagnostics band count read", 0) { it.numberOfBands.toInt() }
                appendLine("Number of bands: $bandCount")
                appendLine("Band levels: ${(0 until bandCount).map { bandIndex -> withEqualizerSafe("diagnostics band level read", 0) { it.getBandLevel(bandIndex.toShort()) } }}")
            }
            appendLine("Settings - Enabled: ${appSettings.equalizerEnabled.value}")
            appendLine("Settings - Preset: ${appSettings.equalizerPreset.value}")
            appendLine("Settings - AutoEQ: ${appSettings.autoEQProfile.value}")
            appendLine("Settings - Band levels: ${appSettings.equalizerBandLevels.value}")
            appendLine("")
            appendLine("--- Rhythm Bass Boost ---")
            appendLine("Processor: ${if (rhythmBassBoostProcessor != null) "initialized" else "null"}")
            rhythmBassBoostProcessor?.let { bb ->
                appendLine("Enabled state: ${bb.isEnabled()}")
                appendLine("Strength: ${bb.getStrength()}")
            }
            appendLine("Settings - Enabled: ${appSettings.bassBoostEnabled.value}")
            appendLine("Settings - Strength: ${appSettings.bassBoostStrength.value}")
            appendLine("Available: $isBassBoostAvailable")
            appendLine("")
            appendLine("--- Rhythm Spatialization ---")
            appendLine("Processor: ${if (rhythmSpatializationProcessor != null) "initialized" else "null"}")
            rhythmSpatializationProcessor?.let { sp ->
                appendLine("Enabled state: ${sp.isEnabled()}")
                appendLine("Strength: ${sp.getStrength()}")
            }
            appendLine("Settings - Enabled: ${appSettings.virtualizerEnabled.value}")
            appendLine("Settings - Strength: ${appSettings.virtualizerStrength.value}")
        }
    }
    
    fun isBassBoostSupported(): Boolean {
        return isBassBoostAvailable
    }
    
    fun applyEqualizerPreset(levels: FloatArray) {
        try {
            if (equalizer == null) {
                Log.w(TAG, "Equalizer is null when applying preset, queuing pending levels and ensuring init")
                pendingEqualizerLevels = levels.copyOf()
                if (getPlayerAudioSessionId() != 0) {
                    initializeAudioEffects()
                }
                return
            }
            
            equalizer?.let { eq ->
                val numberOfBands = eq.numberOfBands.toInt()
                val inputBands = levels.size
                val bandRange = eq.bandLevelRange
                
                val interpolatedLevels = if (inputBands == numberOfBands) {
                    levels.copyOf()
                } else {
                    interpolateBands(levels, numberOfBands, eq)
                }

                val maxGain = interpolatedLevels.maxOrNull() ?: 0f
                val headroom = if (maxGain > 0f) maxGain else 0f

                for (i in 0 until numberOfBands) {
                    val effectiveLevelDb = interpolatedLevels[i] - headroom
                    val rawLevel = (effectiveLevelDb * 100).toInt().toShort()
                    val level = rawLevel.coerceIn(bandRange[0], bandRange[1])
                    eq.setBandLevel(i.toShort(), level)
                }
                Log.d(TAG, "Applied equalizer preset: ${levels.size} UI bands -> $numberOfBands hardware bands (headroom: -${headroom}dB)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error applying equalizer preset", e)
        }
    }
    
    /**
     * Interpolates 10-band EQ settings to the available hardware bands.
     * Uses logarithmic frequency mapping based on actual hardware center frequencies when available.
     * 
     * Standard 10-band frequencies: 31Hz, 62Hz, 125Hz, 250Hz, 500Hz, 1kHz, 2kHz, 4kHz, 8kHz, 16kHz
     */
    private fun interpolateBands(inputLevels: FloatArray, outputBands: Int, eq: android.media.audiofx.Equalizer? = null): FloatArray {
        if (outputBands <= 0 || inputLevels.isEmpty()) return FloatArray(outputBands.coerceAtLeast(0))
        if (outputBands == 1) {
            return FloatArray(1) { inputLevels.average().toFloat() }
        }
        
        val result = FloatArray(outputBands)
        val inputBands = inputLevels.size
        val standard10Freqs = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)

        if (inputBands == 10 && eq != null) {
            try {
                val hwFreqs = FloatArray(outputBands) { b ->
                    (eq.getCenterFreq(b.toShort()) / 1000f).coerceAtLeast(20f)
                }
                for (i in 0 until outputBands) {
                    val targetFreq = hwFreqs[i]
                    val logTarget = kotlin.math.ln(targetFreq.toDouble())
                    if (targetFreq <= standard10Freqs.first()) {
                        result[i] = inputLevels.first()
                    } else if (targetFreq >= standard10Freqs.last()) {
                        result[i] = inputLevels.last()
                    } else {
                        var idx = 0
                        while (idx < standard10Freqs.size - 1 && standard10Freqs[idx + 1] < targetFreq) {
                            idx++
                        }
                        val logLow = kotlin.math.ln(standard10Freqs[idx].toDouble())
                        val logHigh = kotlin.math.ln(standard10Freqs[idx + 1].toDouble())
                        val fraction = ((logTarget - logLow) / (logHigh - logLow)).toFloat().coerceIn(0f, 1f)
                        result[i] = inputLevels[idx] * (1f - fraction) + inputLevels[idx + 1] * fraction
                    }
                }
                return result
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query hardware center frequencies, falling back to heuristic interpolation", e)
            }
        }
        
        if (outputBands == 5 && inputBands == 10) {
            result[0] = (inputLevels[0] * 0.25f + inputLevels[1] * 0.5f + inputLevels[2] * 0.25f)
            result[1] = (inputLevels[3] * 0.5f + inputLevels[4] * 0.5f)
            result[2] = (inputLevels[5] * 0.5f + inputLevels[6] * 0.5f)
            result[3] = (inputLevels[7] * 0.5f + inputLevels[8] * 0.5f)
            result[4] = (inputLevels[8] * 0.25f + inputLevels[9] * 0.75f)
        } else {
            // General linear interpolation for other cases
            val ratio = (inputBands - 1).toFloat() / (outputBands - 1).toFloat()
            for (i in 0 until outputBands) {
                val srcPos = i * ratio
                val lowerIndex = srcPos.toInt().coerceIn(0, inputBands - 1)
                val upperIndex = (lowerIndex + 1).coerceIn(0, inputBands - 1)
                val fraction = srcPos - lowerIndex
                result[i] = inputLevels[lowerIndex] * (1 - fraction) + inputLevels[upperIndex] * fraction
            }
        }
        
        return result
    }
    
    fun setBassBoostEnabled(enabled: Boolean) {
        if (rhythmBassBoostProcessor == null) {
            Log.w(TAG, "Attempting to enable bass boost but Rhythm processor is null. Reinitializing.")
            initializeRhythmProcessors()
        }
        
        val actualEnabled = if (isEffectBypassActive()) false else enabled
        rhythmBassBoostProcessor?.setEnabled(actualEnabled)
        Log.d(TAG, "Rhythm bass boost enabled: $actualEnabled (applies to next audio buffer)")
        if (::rhythmPlayerEngine.isInitialized) {
            rhythmPlayerEngine.updateTrackSelectionParameters()
        }
    }
    
    fun setBassBoostStrength(strength: Short) {
        try {
            if (rhythmBassBoostProcessor == null) {
                Log.w(TAG, "Cannot set bass boost strength: Rhythm processor is null")
                return
            }
            rhythmBassBoostProcessor?.setStrength(strength)
            Log.d(TAG, "Rhythm bass boost strength set to $strength (applies to next audio buffer)")
        } catch (e: Exception) {
            Log.e(TAG, "Error setting bass boost strength", e)
        }
    }
    
    fun getBassBoostStrength(): Short {
        return rhythmBassBoostProcessor?.getStrength() ?: 0
    }
    
    fun setVirtualizerEnabled(enabled: Boolean) {
        if (rhythmSpatializationProcessor == null) {
            Log.w(TAG, "Rhythm spatialization processor is null, reinitializing")
            initializeRhythmProcessors()
        }
        
        val actualEnabled = if (isEffectBypassActive()) false else enabled
        rhythmSpatializationProcessor?.setEnabled(actualEnabled)
        virtualizerStrength = if (actualEnabled) virtualizerStrength else 0
        Log.d(TAG, "Rhythm spatialization enabled: $actualEnabled (applies to next audio buffer)")
        if (::rhythmPlayerEngine.isInitialized) {
            rhythmPlayerEngine.updateTrackSelectionParameters()
        }
    }
    
    fun setVirtualizerStrength(strength: Short) {
        try {
            virtualizerStrength = strength
            rhythmSpatializationProcessor?.setStrength(strength)
            Log.d(TAG, "Rhythm spatialization strength set to $strength (applies to next audio buffer)")
        } catch (e: Exception) {
            Log.e(TAG, "Error setting virtualizer strength", e)
        }
    }
    
    fun getVirtualizerStrength(): Short {
        return rhythmSpatializationProcessor?.getStrength() ?: virtualizerStrength
    }
    
    fun isSpatializationAvailable(): Boolean {
        // Rhythm spatialization is always available
        return rhythmSpatializationProcessor != null
    }
    
    fun getSpatializationStatus(): String {
        return when {
            rhythmSpatializationProcessor == null -> "Not initialized"
            !rhythmSpatializationProcessor!!.isEnabled() -> "Available (Rhythm-based)"
            else -> "Active (Rhythm-based)"
        }
    }
    
    fun setMonoAudioEnabled(enabled: Boolean) {
        if (rhythmMonoAudioProcessor == null) {
            Log.w(TAG, "Attempting to enable mono audio but Rhythm processor is null. Reinitializing.")
            initializeRhythmProcessors()
        }
        
        val actualEnabled = if (isEffectBypassActive()) false else enabled
        rhythmMonoAudioProcessor?.setEnabled(actualEnabled)
        Log.d(TAG, "Rhythm mono audio enabled: $actualEnabled (applies to next audio buffer)")
        if (::rhythmPlayerEngine.isInitialized) {
            rhythmPlayerEngine.updateTrackSelectionParameters()
        }
    }

    
    // Public methods for external access
    fun getMediaSession(): MediaLibrarySession? = mediaSession
    
    fun getSleepTimerRemainingTime(): Long = sleepTimerDurationMs - (System.currentTimeMillis() - sleepTimerStartTime)
    
    fun isSleepTimerActive(): Boolean =
        sleepTimerDurationMs > 0L && sleepTimerStartTime > 0L && getRemainingTimeMs() > 0L
    
    private fun releaseAudioEffects() {
        try {
            equalizer?.release()
            equalizer = null
            currentAudioEffectsSessionId = 0
            audioEffectsInitialized = false
            chromahub.rhythm.app.infrastructure.audio.AudioOutputStatusHub.updateDsp {
                it.copy(platformEqualizerAttached = false)
            }
            
            // Reset Rhythm processors
            rhythmBassBoostProcessor?.reset()
            rhythmSpatializationProcessor?.reset()
            rhythmMonoAudioProcessor?.reset()
            rhythmBassBoostProcessor = null
            rhythmSpatializationProcessor = null
            rhythmMonoAudioProcessor = null
            
            Log.d(TAG, "Audio effects released")
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing audio effects", e)
        }
    }
    
    /**
     * Called when the app is removed from recents (swiped away).
     * Implements the "stop playback on app close" setting.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (rootIntent.isVoiceCommandTask()) return
        val shouldStopPlayback = appSettings.stopPlaybackOnAppClose.value
        
        Log.d(TAG, "onTaskRemoved called - stopPlaybackOnAppClose: $shouldStopPlayback")
        
        if (shouldStopPlayback) {
            // Persist the user's queue and pending requests before stopping so app-close
            // never destroys remembered playback state or queued songs.
            if (::player.isInitialized && appSettings.queuePersistenceEnabled.value &&
                player.currentMediaItemIndex != C.INDEX_UNSET
            ) {
                persistServiceQueue()
                appSettings.setSavedPlaybackPosition(player.currentPosition)
            }
            val prevMutating = isMutatingBtVirtualQueue
            isMutatingBtVirtualQueue = true
            try {
                // User wants playback to stop when app is closed without wiping saved queue.
                if (::player.isInitialized) {
                    player.playWhenReady = false
                    player.stop()
                    player.clearMediaItems()
                }
            } finally {
                isMutatingBtVirtualQueue = prevMutating
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            super.onTaskRemoved(rootIntent)
            return
        }
        
        // If not stopping on close, check if we should keep the service alive
        // Only keep alive if actually playing or has media
        if (!player.playWhenReady || player.mediaItemCount == 0 || player.playbackState == Player.STATE_ENDED) {
            // Nothing playing, stop the service
            Log.d(TAG, "No active playback, stopping service")
            stopSelf()
        } else {
            Log.d(TAG, "Continuing playback in background")
        }
        
        super.onTaskRemoved(rootIntent)
    }
}
