/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.TransitionMode
import chromahub.rhythm.app.shared.data.model.TransitionSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Orchestrates crossfade transitions by monitoring the master player's playback position
 * and firing transitions at the right moment via [RhythmPlayerEngine].
 *
 * Listens for media item transitions, play/pause changes, timeline changes, and repeat mode
 * changes to schedule or cancel transitions dynamically.
 *
 * Uses global crossfade settings from [AppSettings] (no per-playlist rules in Rhythm).
 */
@OptIn(UnstableApi::class)
class TransitionController(
    private val engine: RhythmPlayerEngine,
    private val appSettings: AppSettings,
    context: android.content.Context,
    private val isMetadataOnlyUpdate: () -> Boolean = { false },
    private val isCrossfadeBlocked: () -> Boolean = { false },
    private val canonicalizeItem: (MediaItem) -> MediaItem = { it },
) {
    companion object {
        private const val TAG = "TransitionController"
    }

    interface TransitionListener {
        fun onTransitionCompleted()
        fun onTransitionCancelled()
    }

    enum class TransitionState {
        IDLE,
        SCHEDULED,
        PREPARING,
        TRANSITIONING,
        CLEANUP
    }

    private val analyzer = TrackEdgeAnalyzer(context.applicationContext)
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var transitionListener: Player.Listener? = null
    private var transitionSchedulerJob: Job? = null
    private var transitionCompletionWatchJob: Job? = null
    private var currentObservedPlayer: Player? = null
    private var scheduleGeneration: Long = 0L
    private var currentState: TransitionState = TransitionState.IDLE
    private var completionListener: TransitionListener? = null
    private var pendingScheduleMediaItem: MediaItem? = null
    private var lastObservedMediaId: String? = null
    private var lastObservedEntryToken: String? = null

    private fun isCrossfadeEffectivelyEnabled(): Boolean =
        appSettings.crossfade.value &&
            !(appSettings.batterySaverActive.value && appSettings.batterySaverEnableOffload.value) &&
            !isCrossfadeBlocked()

    fun setTransitionListener(listener: TransitionListener) {
        completionListener = listener
    }

    private fun nextScheduleGeneration(): Long {
        scheduleGeneration += 1L
        return scheduleGeneration
    }

    private fun setState(newState: TransitionState) {
        Log.d(TAG, "Transition state: $currentState -> $newState")
        currentState = newState
        
        if (newState == TransitionState.IDLE) {
            completionListener?.onTransitionCompleted()
        }
    }

    /**
     * Check if currently in a destructive state where cancellation would cause issues
     */
    fun isInDestructiveState(): Boolean {
        return currentState == TransitionState.TRANSITIONING || currentState == TransitionState.CLEANUP
    }

    /**
     * Update state based on engine status
     */
    fun updateTransitionState() {
        if (currentState == TransitionState.TRANSITIONING && !engine.isTransitionRunning()) {
            setState(TransitionState.CLEANUP)
            // Reset to IDLE after a short delay to allow cleanup
            scope.launch {
                kotlinx.coroutines.delay(100)
                setState(TransitionState.IDLE)
            }
        }
    }

    private fun watchForTransitionCompletion(generation: Long) {
        transitionCompletionWatchJob?.cancel()
        transitionCompletionWatchJob = scope.launch {
            while (isActive && engine.isTransitionRunning()) {
                delay(100)
            }

            if (isActive) {
                setState(TransitionState.IDLE)
                val itemToSchedule = pendingScheduleMediaItem ?: engine.masterPlayer.currentMediaItem
                pendingScheduleMediaItem = null
                val player = engine.masterPlayer
                if (itemToSchedule != null && (player.isPlaying || player.playWhenReady)) {
                    Log.d(TAG, "Transition finished. Rescheduling transition for track: ${itemToSchedule.mediaId}")
                    scheduleTransitionFor(itemToSchedule)
                }
            }
        }
    }

    private fun invalidateScheduledTransitions() {
        scheduleGeneration += 1L
    }

    private fun isLatestSchedule(
        generation: Long,
        expectedMediaId: String,
        player: Player = engine.masterPlayer,
    ): Boolean {
        return generation == scheduleGeneration && player.currentMediaItem?.mediaId == expectedMediaId
    }

    /** Re-attaches the listener when RhythmPlayerEngine swaps players */
    private val swapListener: (Player) -> Unit = { newPlayer ->
        Log.d(TAG, "Controller detected player swap. Moving listener.")
        transitionListener?.let { listener ->
            currentObservedPlayer?.removeListener(listener)
            currentObservedPlayer = newPlayer
            newPlayer.addListener(listener)

            val currentItem = newPlayer.currentMediaItem
            if (currentItem != null) {
                if (currentState == TransitionState.TRANSITIONING) {
                    pendingScheduleMediaItem = currentItem
                } else if (newPlayer.isPlaying || newPlayer.playWhenReady) {
                    scheduleTransitionFor(currentItem)
                }
            }
        }
    }

    /**
     * Attaches the transition listener to the master player.
     * Should be called once after the engine is initialized.
     */
    fun initialize() {
        if (transitionListener != null) return

        Log.d(TAG, "Initializing TransitionController...")

        transitionListener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val entryToken = mediaItem?.mediaMetadata?.extras
                    ?.getString(chromahub.rhythm.app.infrastructure.service.PlayNextCommand.ENTRY_TOKEN)
                val sameOccurrenceMetadataReplacement =
                    isMetadataOnlyUpdate() ||
                        ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK ||
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) &&
                            mediaItem != null &&
                            mediaItem.mediaId == lastObservedMediaId &&
                            !entryToken.isNullOrBlank() &&
                            entryToken == lastObservedEntryToken)
                if (sameOccurrenceMetadataReplacement) {
                    Log.d(TAG, "Ignoring metadata-only transition for ${mediaItem?.mediaId}")
                    return
                }
                lastObservedMediaId = mediaItem?.mediaId
                lastObservedEntryToken = entryToken
                Log.d(TAG, "onMediaItemTransition: ${mediaItem?.mediaId} (reason=$reason)")
                engine.setPauseAtEndOfMediaItems(false)

                if (mediaItem != null) {
                    scheduleTransitionFor(mediaItem)
                }
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                if (isCrossfadeEffectivelyEnabled() && !isInDestructiveState()) {
                    engine.setPauseAtEndOfMediaItems(false)
                    engine.masterPlayer.currentMediaItem?.let { scheduleTransitionFor(it) }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val job = transitionSchedulerJob
                if (isPlaying && (job == null || job.isCompleted)) {
                    Log.d(TAG, "Playback resumed. Checking if transition needs scheduling.")
                    engine.masterPlayer.currentMediaItem?.let { scheduleTransitionFor(it) }
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                    if (isMetadataOnlyUpdate()) {
                        return
                    }
                    if (isInDestructiveState()) {
                        Log.d(TAG, "Timeline changed (reason=$reason). Ignore cancellation since transitioning.")
                        return
                    }
                    Log.d(TAG, "Timeline changed (reason=$reason). Cancelling pending transition.")
                    invalidateScheduledTransitions()
                    transitionSchedulerJob?.cancel()
                    engine.cancelNext()
                    engine.masterPlayer.currentMediaItem?.let { scheduleTransitionFor(it) }
                }
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                if (isInDestructiveState()) return
                invalidateScheduledTransitions()
                transitionSchedulerJob?.cancel()
                engine.cancelNext()
                engine.masterPlayer.currentMediaItem?.let { scheduleTransitionFor(it) }
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                if (isInDestructiveState()) {
                    Log.d(TAG, "Repeat mode changed. Ignore cancellation since transitioning.")
                    return
                }
                Log.d(TAG, "Repeat mode changed to $repeatMode. Rescheduling transition.")
                invalidateScheduledTransitions()
                transitionSchedulerJob?.cancel()
                engine.cancelNext()
                engine.masterPlayer.currentMediaItem?.let { scheduleTransitionFor(it) }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    Log.d(TAG, "onPositionDiscontinuity: SEEK detected. Old pos=${oldPosition.positionMs}, New pos=${newPosition.positionMs}")
                    handleSeek(newPosition.positionMs)
                }
            }
        }

        currentObservedPlayer = engine.masterPlayer
        currentObservedPlayer?.addListener(transitionListener!!)
        engine.addPlayerSwapListener(swapListener)

        scope.launch {
            kotlinx.coroutines.flow.combine(
                appSettings.crossfade,
                appSettings.batterySaverActive,
                appSettings.batterySaverEnableOffload,
                appSettings.audioRoutingMode,
                appSettings.connectedUsbAudioOutput
            ) { _, _, _, _, _ -> isCrossfadeEffectivelyEnabled() }.collect { enabled ->
                Log.d(TAG, "Effective crossfade state changed: $enabled")
                if (!isInDestructiveState()) {
                    if (enabled) {
                        engine.masterPlayer.currentMediaItem?.let { scheduleTransitionFor(it) }
                    } else {
                        cancelPendingTransition()
                        engine.setPauseAtEndOfMediaItems(false)
                    }
                }
            }
        }
        scope.launch {
            kotlinx.coroutines.flow.combine(appSettings.crossfadeDuration, appSettings.smartCrossfade) { duration, smart -> duration to smart }.collect { (duration, _) ->
                Log.d(TAG, "Crossfade duration changed: $duration s")
                if (!isInDestructiveState() && isCrossfadeEffectivelyEnabled()) {
                    engine.masterPlayer.currentMediaItem?.let { scheduleTransitionFor(it) }
                }
            }
        }
        scope.launch {
            appSettings.crossfadeRepeatOne.collect { repeatOne ->
                Log.d(TAG, "Crossfade repeat-one setting changed: $repeatOne")
                if (!isInDestructiveState() && isCrossfadeEffectivelyEnabled()) {
                    engine.masterPlayer.currentMediaItem?.let { scheduleTransitionFor(it) }
                }
            }
        }
    }

    /**
     * Schedules a crossfade transition for the given [currentMediaItem].
     *
     * This method:
     * 1. Waits for any active transition to finish
     * 2. Resolves the next track (respecting repeat mode)
     * 3. Pre-buffers the next track on Player B
     * 4. Reads crossfade settings from AppSettings
     * 5. Calculates the transition point
     * 6. Polls playback position until the transition point, then fires
     */
    private fun scheduleTransitionFor(currentMediaItem: MediaItem) {
        if (currentState == TransitionState.TRANSITIONING) {
            Log.d(TAG, "Cannot schedule immediately while actively transitioning; stashing ${currentMediaItem.mediaId} for post-transition.")
            pendingScheduleMediaItem = currentMediaItem
            return
        }

        val expectedMediaId = currentMediaItem.mediaId
        val generation = nextScheduleGeneration()
        transitionSchedulerJob?.cancel()

        setState(TransitionState.SCHEDULED)
        transitionSchedulerJob = scope.launch {
            // Wait for any active transition to finish
            while (engine.isTransitionRunning()) {
                if (!isActive || !isLatestSchedule(generation, expectedMediaId)) {
                    Log.d(TAG, "Aborting stale schedule while waiting for active transition to finish.")
                    return@launch
                }
                Log.d(TAG, "Waiting for active transition to finish...")
                delay(500)
            }

            val player = engine.masterPlayer
            if (!isLatestSchedule(generation, expectedMediaId, player)) {
                Log.d(TAG, "Aborting stale schedule before transition preparation.")
                return@launch
            }

            val repeatMode = player.repeatMode

            if (repeatMode == Player.REPEAT_MODE_ONE && !appSettings.crossfadeRepeatOne.value) {
                Log.d(TAG, "Repeat-one active and crossfade-for-repeat-one disabled. Skipping transition.")
                if (currentState != TransitionState.TRANSITIONING) {
                    engine.cancelNext()
                }
                engine.setPauseAtEndOfMediaItems(false)
                setState(TransitionState.IDLE)
                return@launch
            }
            
            // Use ExoPlayer's timeline to get the next track correctly (respects shuffle mode)
            val currentWindowIndex = player.currentMediaItemIndex
            val timeline = player.currentTimeline
            val nextIndex: Int
            
            // Get the next window index using ExoPlayer's timeline (shuffle-aware)
            if (timeline.isEmpty || currentWindowIndex == C.INDEX_UNSET) {
                Log.d(TAG, "Timeline is empty or current index is unset. No transition.")
                engine.cancelNext()
                return@launch
            }
            
            nextIndex = timeline.getNextWindowIndex(
                currentWindowIndex,
                repeatMode,
                player.shuffleModeEnabled
            )
            
            Log.d(TAG, "Current index: $currentWindowIndex, Next index (shuffle-aware): $nextIndex, Shuffle enabled: ${player.shuffleModeEnabled}")

            // Resolve the next media item based on repeat mode and timeline
            val nextMediaItem = when {
                repeatMode == Player.REPEAT_MODE_ONE -> currentMediaItem
                nextIndex != C.INDEX_UNSET -> player.getMediaItemAt(nextIndex)
                else -> null
            }

            if (nextMediaItem == null) {
                Log.d(TAG, "No next track (repeat=$repeatMode). No transition.")
                if (currentState != TransitionState.TRANSITIONING) {
                    engine.cancelNext()
                }
                setState(TransitionState.IDLE)
                return@launch
            }

            if (!isLatestSchedule(generation, expectedMediaId, player)) {
                Log.d(TAG, "Aborting stale schedule before preparing next track.")
                return@launch
            }

            // Check if crossfade is effectively enabled (respecting Lite Mode offload & USB Bit-Perfect)
            val isCrossfadeEnabled = isCrossfadeEffectivelyEnabled()
            if (!isCrossfadeEnabled) {
                Log.d(TAG, "Crossfade effectively disabled. Using default gap.")
                engine.cancelNext()
                engine.setPauseAtEndOfMediaItems(false)
                setState(TransitionState.IDLE)
                return@launch
            }

            val fullQueue = if (player.mediaItemCount > 0) {
                (0 until player.mediaItemCount).map { canonicalizeItem(player.getMediaItemAt(it)) }
            } else {
                listOf(canonicalizeItem(nextMediaItem))
            }
            val targetIdx = if (repeatMode == Player.REPEAT_MODE_ONE) {
                currentWindowIndex
            } else {
                nextIndex.takeIf { it in fullQueue.indices } ?: 0
            }
            val shuffleIndices = if (player.shuffleModeEnabled) {
                val extracted = engine.extractShuffleIndices(player)
                if (extracted == null) {
                    Log.w(TAG, "Could not extract valid shuffle order; aborting crossfade to preserve queue order.")
                    engine.cancelNext()
                    engine.setPauseAtEndOfMediaItems(false)
                    setState(TransitionState.IDLE)
                    return@launch
                }
                extracted
            } else {
                null
            }

            Log.d(TAG, "Preparing next track: ${nextMediaItem.mediaId} at targetIndex=$targetIdx (queueSize=${fullQueue.size})")
            setState(TransitionState.PREPARING)
            engine.prepareNext(
                mediaItem = canonicalizeItem(nextMediaItem),
                targetIndex = targetIdx,
                fullQueue = fullQueue,
                shuffleIndices = shuffleIndices
            )

            // Build transition settings from global preferences
            val crossfadeDurationMs = (appSettings.crossfadeDuration.value * 1000).toInt()
            val settings = TransitionSettings(
                mode = TransitionMode.OVERLAP,
                durationMs = crossfadeDurationMs,
            )

            if (settings.mode == TransitionMode.NONE || settings.durationMs <= 0) {
                Log.d(TAG, "Transition disabled or zero duration.")
                engine.cancelNext()
                engine.setPauseAtEndOfMediaItems(false)
                setState(TransitionState.IDLE)
                return@launch
            }

            // Wait for track duration to become available
            var duration = player.duration
            while ((duration == C.TIME_UNSET || duration <= 0) && isActive) {
                if (!isLatestSchedule(generation, expectedMediaId, player)) {
                    Log.d(TAG, "Aborting stale schedule while waiting for duration.")
                    return@launch
                }
                delay(500)
                duration = player.duration
            }

            if (!isActive || !isLatestSchedule(generation, expectedMediaId, player)) return@launch

            val speed = player.playbackParameters.speed
            val outgoing = currentMediaItem.localConfiguration?.uri
            val incoming = nextMediaItem.localConfiguration?.uri
            val remaining = playbackTimeMs(duration - player.currentPosition, speed)
            val analyzedMs = if (appSettings.smartCrossfade.value && remaining > settings.durationMs + 9_000L) {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    val tail = analyzer.edge(outgoing, end = true) ?: return@withContext settings.durationMs
                    val head = analyzer.edge(incoming, end = false) ?: return@withContext settings.durationMs
                    SmartOverlap.duration(tail, head, settings.durationMs, speed)
                }
            } else settings.durationMs
            if (!isActive || !isLatestSchedule(generation, expectedMediaId, player)) return@launch
            val window = CrossfadeWindow.forTrack(duration, speed, analyzedMs)
            if (window == null) {
                engine.cancelNext()
                engine.setPauseAtEndOfMediaItems(false)
                setState(TransitionState.IDLE)
                return@launch
            }
            val transitionPoint = window.startPositionMs
            var fadeMs = window.durationMs
            if (player.currentPosition >= transitionPoint) {
                val remainingMs = playbackTimeMs(duration - player.currentPosition, speed)
                if (remainingMs <= 400L) {
                    engine.cancelNext()
                    engine.setPauseAtEndOfMediaItems(false)
                    setState(TransitionState.IDLE)
                    return@launch
                }
                // Leave the existing 150 ms end guard when re-entering an overlap late.
                fadeMs = (remainingMs - 150L).coerceIn(500L, window.durationMs)
            }

            // Adaptive polling — sleep longer when far from transition point
            val positionClock = CrossfadePositionClock()
            while (isActive) {
                if (!isLatestSchedule(generation, expectedMediaId, player)) {
                    Log.d(TAG, "Aborting stale schedule while polling transition point.")
                    return@launch
                }
                if (!player.isPlaying && !player.playWhenReady) {
                    // Do not busy-poll indefinitely while paused; onIsPlayingChanged reschedules.
                    engine.setPauseAtEndOfMediaItems(false)
                    setState(TransitionState.IDLE)
                    return@launch
                }
                val reported = player.currentPosition
                val nearFade = playbackTimeMs(transitionPoint - reported, speed) <= 2_000L
                val position = if (nearFade) {
                    positionClock.position(reported, player.bufferedPosition, player.isPlaying, speed, SystemClock.elapsedRealtime())
                } else reported
                if (position >= transitionPoint) break
                val remaining = playbackTimeMs(transitionPoint - position, speed)
                if (shouldArmCrossfadeEndPause(remaining)) engine.setPauseAtEndOfMediaItems(true)
                val sleep = when {
                    remaining > 5000 -> 1000L
                    remaining > 2000 -> 250L
                    remaining > 500 -> 50L
                    else -> 20L
                }
                delay(sleep)
            }

            if (!player.isPlaying) {
                // A near-end seek or a transient pause must not start the incoming item.
                // onIsPlayingChanged will schedule it again once playback resumes.
                engine.setPauseAtEndOfMediaItems(false)
                return@launch
            }
            if (isActive && isLatestSchedule(generation, expectedMediaId, player)) {
                setState(TransitionState.TRANSITIONING)
                Log.d(TAG, "FIRING TRANSITION NOW!")
                engine.setPauseAtEndOfMediaItems(true)
                val curve = appSettings.fadeCurve.value
                engine.performTransition(settings.copy(durationMs = fadeMs.toInt(), curveIn = curve, curveOut = curve))
                watchForTransitionCompletion(generation)
            } else {
                Log.d(TAG, "Job cancelled before firing.")
                engine.setPauseAtEndOfMediaItems(false)
            }
        }
    }

    private fun handleSeek(positionMs: Long) {
        val player = engine.masterPlayer
        val mediaItem = player.currentMediaItem ?: return

        if (isInDestructiveState()) {
            Log.d(TAG, "Seek during active transition. Snap-completing transition immediately.")
            engine.snapCompleteTransition()
            setState(TransitionState.IDLE)
        }

        Log.d(TAG, "Handling seek to ${positionMs}ms for ${mediaItem.mediaId}")

        // Cancel any pending transitions
        pendingScheduleMediaItem = null
        invalidateScheduledTransitions()
        transitionSchedulerJob?.cancel()
        transitionCompletionWatchJob?.cancel()

        // Check if crossfade is effectively enabled
        val isCrossfadeEnabled = isCrossfadeEffectivelyEnabled()
        if (!isCrossfadeEnabled) {
            Log.d(TAG, "Crossfade globally disabled. Skipping seek transition handling.")
            engine.cancelNext()
            engine.setPauseAtEndOfMediaItems(false)
            setState(TransitionState.IDLE)
            return
        }

        // Calculate the transition point
        val duration = player.duration
        if (duration == C.TIME_UNSET || duration <= 0) {
            Log.d(TAG, "Duration unset. Rescheduling transition normally.")
            engine.cancelNext()
            scheduleTransitionFor(mediaItem)
            return
        }

        val crossfadeDurationMs = (appSettings.crossfadeDuration.value * 1000).toInt()
        val window = CrossfadeWindow.forTrack(duration, player.playbackParameters.speed, crossfadeDurationMs)
        if (window == null || positionMs >= window.startPositionMs) {
            Log.d(TAG, "Seek reached the end overlap. Continuing native playback.")
            engine.cancelNext()
            engine.setPauseAtEndOfMediaItems(false)
            setState(TransitionState.IDLE)
        } else {
            Log.d(TAG, "Seek is BEFORE the transition point ($positionMs < ${window.startPositionMs}). Rescheduling transition.")
            engine.cancelNext()
            scheduleTransitionFor(mediaItem)
        }
    }

    fun cancelPendingTransition() {
        Log.d(TAG, "cancelPendingTransition requested")
        pendingScheduleMediaItem = null
        invalidateScheduledTransitions()
        transitionSchedulerJob?.cancel()
        transitionCompletionWatchJob?.cancel()
        engine.cancelNext()
        setState(TransitionState.IDLE)
    }

    fun setManualTransitioning() {
        Log.d(TAG, "setManualTransitioning requested")
        invalidateScheduledTransitions()
        transitionSchedulerJob?.cancel()
        
        setState(TransitionState.TRANSITIONING)
        watchForTransitionCompletion(scheduleGeneration)
    }

    /**
     * Releases the controller, removing all listeners and cancelling jobs.
     */
    fun release() {
        Log.d(TAG, "Releasing controller.")
        invalidateScheduledTransitions()
        transitionSchedulerJob?.cancel()
        transitionCompletionWatchJob?.cancel()
        engine.removePlayerSwapListener(swapListener)
        transitionListener?.let { currentObservedPlayer?.removeListener(it) }
        transitionListener = null
        currentObservedPlayer = null
        scope.cancel()
    }
}
