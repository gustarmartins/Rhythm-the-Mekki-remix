/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.shared.presentation

import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.foundation.background
import chromahub.rhythm.app.shared.presentation.components.player.MiniPlayerProgressBackground
import chromahub.rhythm.app.features.local.presentation.screens.HomeScreen
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import chromahub.rhythm.app.shared.data.model.Album
import chromahub.rhythm.app.shared.data.model.Song
import android.app.Activity
import android.speech.RecognizerIntent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import chromahub.rhythm.app.shared.presentation.screens.PlayByVoiceButton
import android.app.ActivityOptions
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import chromahub.rhythm.app.shared.presentation.components.player.playerEntranceMotion
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.infrastructure.service.player.RhythmPlayerEngine
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.presentation.components.bottomsheets.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Runs in the isolated debug package; never changes the owner's release preferences or queue. */
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalMaterial3Api::class)
class PlaybackRegressionAndroidTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var host: ComponentActivity? = null
    private var restoreSettings: () -> Unit = {}

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    @Test fun playByVoiceOnlySubmitsTheSuccessfulSystemSpeechResult() {
        val spoken = "Santana The Game of Love"
        var accepted = false
        val requests = mutableListOf<String>()
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) {
                    val recognizer = contract.createIntent(context, input)
                    assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, recognizer.action)
                    val result = Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(spoken))
                    dispatchResult(requestCode, if (accepted) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
                }
            }
        }
        main {
            host!!.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    PlayByVoiceButton { requests.add(it) }
                }
            }
        }
        val button = compose.onNodeWithContentDescription(context.getString(chromahub.rhythm.app.R.string.voice_play))
        button.performClick()
        compose.runOnIdle { assertTrue(requests.isEmpty()); accepted = true }
        button.performClick()
        compose.runOnIdle { assertEquals(listOf(spoken), requests) }
    }

    @Test fun listeningControlsExposeLyricsAndPreserveChoiceAfterDismissal() {
        val settings = AppSettings.getInstance(context)
        val original = settings.bluetoothLyricsEnabled.value
        try {
            main {
                settings.setBluetoothLyricsEnabled(true)
                host!!.setContent {
                    MaterialTheme {
                        var visible by remember { mutableStateOf(true) }
                        if (visible) chromahub.rhythm.app.shared.presentation.screens.settings.ListeningControlsDialog(
                            settings, onDismiss = { visible = false })
                    }
                }
            }
            compose.onNodeWithText(context.getString(chromahub.rhythm.app.R.string.bluetooth_lyrics_enabled))
                .performScrollTo().performClick()
            compose.runOnIdle { assertFalse(settings.bluetoothLyricsEnabled.value) }
            // Quick switches apply immediately; closing the tuning editor must not revert them.
            compose.onNodeWithText(context.getString(chromahub.rhythm.app.R.string.ui_cancel)).performClick()
            compose.runOnIdle { assertFalse(settings.bluetoothLyricsEnabled.value) }
        } finally {
            main { settings.setBluetoothLyricsEnabled(original) }
        }
    }

    @Before fun startHost() {
        require(context.packageName.endsWith(".debug"))
        val display = InstrumentationRegistry.getArguments().getString("displayId")?.toInt()
        val intent = Intent(context, ComponentActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        host = if (display == null) instrumentation.startActivitySync(intent) as ComponentActivity
        else instrumentation.startActivitySync(intent, ActivityOptions.makeBasic()
            .setLaunchDisplayId(display).toBundle()) as ComponentActivity
        main {
            if (display != null) assertEquals(display, host!!.window.decorView.display.displayId)
            val settings = AppSettings.getInstance(context)
            val rate = settings.playbackRate.value
            restoreSettings = { settings.setPlaybackRate(rate.speed, rate.pitch, rate.synced) }
        }
    }

    @After fun closeHost() {
        main { restoreSettings(); host?.finishAndRemoveTask() }
    }

    private fun showRateSheet(showPitch: Boolean = true, save: (Float, Float, Boolean) -> Unit) {
        main {
            host!!.setContent {
                MaterialTheme {
                    var visible by remember { mutableStateOf(true) }
                    if (visible) PlaybackSpeedAndPitchBottomSheet(
                        currentSpeed = 1.25f, currentPitch = 0.8f,
                        showPitchControls = showPitch,
                        onSave = save, onDismiss = { visible = false }
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun progressFillUpdatesPixelsWithoutRemeasuringContent() {
        val progress = mutableFloatStateOf(0f)
        val direction = mutableStateOf(LayoutDirection.Ltr)
        var measures = 0
        var compositions = 0
        main {
            host!!.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                SideEffect { compositions++ }
                MiniPlayerProgressBackground(
                    progress = { progress.floatValue },
                    color = Color.Red,
                    modifier = Modifier.size(200.dp, 40.dp).background(Color.Blue)
                        .testTag("progress-fill")
                        .layout { measurable, constraints ->
                            measures++
                            val child = measurable.measure(constraints)
                            layout(child.width, child.height) { child.place(0, 0) }
                        }
                )
                }
            }
        }
        compose.waitForIdle()
        val initialMeasures = main { measures }
        val initialCompositions = main { compositions }
        fun assertPixel(fraction: Float, expected: Color) {
            val pixels = compose.onNodeWithTag("progress-fill").captureToImage().toPixelMap()
            val actual = pixels[(pixels.width * fraction).toInt(), pixels.height / 2]
            assertEquals(expected.red, actual.red, 0.01f)
            assertEquals(expected.blue, actual.blue, 0.01f)
        }
        assertPixel(0.1f, Color.Blue)
        main { progress.floatValue = 0.25f }
        compose.waitForIdle()
        assertPixel(0.1f, Color.Red)
        assertPixel(0.5f, Color.Blue)
        main { progress.floatValue = 0.75f }
        compose.waitForIdle()
        assertPixel(0.5f, Color.Red)
        assertPixel(0.9f, Color.Blue)
        main { progress.floatValue = 0f }
        compose.waitForIdle()
        assertPixel(0.1f, Color.Blue)
        main {
            assertEquals("Progress must not trigger layout", initialMeasures, measures)
            assertEquals("Progress must not recompose content", initialCompositions, compositions)
            direction.value = LayoutDirection.Rtl
            progress.floatValue = 0.25f
        }
        compose.waitForIdle()
        assertPixel(0.9f, Color.Red)
        assertPixel(0.1f, Color.Blue)
    }

    @Test fun syncToggleAndPresetApplyOneLinkedPair() {
        var saved: chromahub.rhythm.app.shared.data.model.PlaybackRate? = null
        showRateSheet { speed, pitch, synced ->
            saved = chromahub.rhythm.app.shared.data.model.PlaybackRate(speed, pitch, synced)
        }
        compose.onNodeWithText(context.getString(chromahub.rhythm.app.R.string.player_sync_speed_pitch)).performClick()
        compose.onAllNodesWithText("0.5x")[0].performScrollTo().performClick()
        assertNull("Draft edits must wait for Apply", saved)
        compose.onNodeWithText(context.getString(chromahub.rhythm.app.R.string.ui_apply)).performClick()
        assertEquals(chromahub.rhythm.app.shared.data.model.PlaybackRate(0.5f, 0.5f, true), saved)
    }

    @Test fun unlinkedPitchPresetDoesNotChangeTempo() {
        var saved: chromahub.rhythm.app.shared.data.model.PlaybackRate? = null
        showRateSheet { speed, pitch, synced ->
            saved = chromahub.rhythm.app.shared.data.model.PlaybackRate(speed, pitch, synced)
        }
        compose.onAllNodesWithText("0.5x")[1].performScrollTo().performClick()
        compose.onNodeWithText(context.getString(chromahub.rhythm.app.R.string.ui_apply)).performClick()
        assertEquals(chromahub.rhythm.app.shared.data.model.PlaybackRate(1.25f, 0.5f, false), saved)
    }

    @Test fun defaultSpeedEditorDoesNotOfferUnsavedPitchOrSyncControls() {
        showRateSheet(showPitch = false) { _, _, _ -> }
        compose.onNodeWithText(context.getString(chromahub.rhythm.app.R.string.player_sync_speed_pitch)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(chromahub.rhythm.app.R.string.player_pitch_label)).assertDoesNotExist()
    }

    @Test fun serviceEngineRestoresAndObservesBothRatesWithoutAViewModel() {
        val settings = main { AppSettings.getInstance(context) }
        var engine: RhythmPlayerEngine? = null
        try {
            main {
                settings.setPlaybackRate(1.3f, 0.8f, false)
                engine = RhythmPlayerEngine(context).also { it.initialize() }
                assertEquals(1.3f, engine!!.masterPlayer.playbackParameters.speed)
                assertEquals(0.8f, engine!!.masterPlayer.playbackParameters.pitch)
                settings.setSyncSpeedAndPitch(true)
            }
            compose.waitUntil(5000) { main { engine!!.masterPlayer.playbackParameters.pitch == 1.3f } }
            main { settings.setPlaybackPitch(0.75f) }
            compose.waitUntil(5000) { main { engine!!.masterPlayer.playbackParameters.speed == 0.75f } }
            // Match the effects worker's access: this test thread is deliberately not Main.
            val sessionId = main { (engine!!.masterPlayer as androidx.media3.exoplayer.ExoPlayer).audioSessionId }
            assertEquals(sessionId, engine!!.getAudioSessionId())
            main {
                engine!!.release()
                engine = RhythmPlayerEngine(context).also { it.initialize() }
                assertEquals(0.75f, engine!!.masterPlayer.playbackParameters.speed)
                assertEquals(0.75f, engine!!.masterPlayer.playbackParameters.pitch)
            }
        } finally { main { engine?.release() } }
        assertEquals(0, engine!!.getAudioSessionId())
    }

    private fun silentTrack(): java.io.File {
        val file = java.io.File.createTempFile("playback-regression-", ".wav", context.cacheDir)
        val bytes = java.nio.ByteBuffer.allocate(44 + 48000 * 30 * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(bytes.capacity() - 8).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(bytes.capacity() - 44)
        file.writeBytes(bytes.array())
        return file
    }

    @Test fun homeCarouselPlaySendsAlbumChoiceToNavigationOwner() {
        val settings = AppSettings.getInstance(context)
        val savedRule = settings.listQueueActionBehavior.value
        val savedSections = settings.homeSectionOrder.value
        val savedPersistence = settings.queuePersistenceEnabled.value
        val file = silentTrack()
        val albumSong = Song(
            id = "carousel-song", title = "Carousel song", artist = "Fixture", album = "Carousel album",
            albumId = "carousel", duration = 30000, uri = android.net.Uri.fromFile(file)
        )
        val album = Album(id = "carousel", title = albumSong.album, artist = albumSong.artist, songs = listOf(albumSong))
        val existing = albumSong.copy(id = "existing-song", title = "Existing song")
        val store = androidx.lifecycle.ViewModelStore()
        val owner = main {
            settings.setQueuePersistenceEnabled(false)
            settings.setListQueueActionBehavior("ask")
            settings.setHomeSectionOrder(listOf("DISCOVER"))
            MusicViewModel(context.applicationContext as android.app.Application).also { store.put("navigation", it) }
        }
        try {
            compose.waitUntil(15000) { owner.serviceConnected.value }
            main { owner.playQueue(listOf(existing), respectQueueRule = false) }
            compose.waitUntil(15000) { owner.currentQueue.value.songs.any { it.id == existing.id } }
            main {
                // The activity supplies a different default ViewModelStoreOwner, just as a
                // Home navigation entry does. The list dialog observes the explicit owner.
                host!!.setContent {
                    MaterialTheme {
                        HomeScreen(
                            musicViewModel = owner, songs = listOf(albumSong), albums = listOf(album),
                            artists = emptyList(), recentlyPlayed = emptyList(), currentSong = existing,
                            isPlaying = true, onSongClick = {}, onAlbumClick = {}, onArtistClick = {},
                            onPlayPause = {}, onPlayerClick = {}, onViewAllSongs = {},
                            onViewAllAlbums = {}, onViewAllArtists = {}
                        )
                    }
                }
            }
            val play = hasText(context.getString(chromahub.rhythm.app.R.string.action_play)) and hasClickAction()
            compose.waitUntil(15000) { compose.onAllNodes(play).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(play).performClick()
            compose.waitUntil(10000) { owner.queueListActionRequest.value != null }
            assertEquals(listOf(albumSong.id), owner.queueListActionRequest.value!!.songs.map { it.id })
            main { owner.handleQueueListActionChoice("replace") }
            compose.waitUntil(15000) { owner.currentSong.value?.id == albumSong.id && owner.isPlaying.value }
        } finally {
            main {
                owner.stopMusic()
                store.clear()
                settings.setHomeSectionOrder(savedSections)
                settings.setListQueueActionBehavior(savedRule)
                settings.setQueuePersistenceEnabled(savedPersistence)
            }
            file.delete()
        }
    }

    @Test fun reopeningUiPreservesPlayingRateAndSpeakerSessionLyrics() {
        val settings = main { AppSettings.getInstance(context) }
        val savedDefault = settings.useDefaultPlaybackSpeed.value
        val savedDefaultSpeed = settings.defaultPlaybackSpeed.value
        val savedLyrics = settings.bluetoothLyricsEnabled.value
        val savedQueue = settings.queuePersistenceEnabled.value
        val savedClose = settings.stopPlaybackOnAppClose.value
        val file = silentTrack()
        val store = androidx.lifecycle.ViewModelStore()
        var controller: androidx.media3.session.MediaController? = null
        try {
            main {
                settings.setUseDefaultPlaybackSpeed(false)
                settings.setQueuePersistenceEnabled(false)
                settings.setStopPlaybackOnAppClose(false)
                settings.setBluetoothLyricsEnabled(true)
                settings.setPlaybackRate(1.3f, 0.8f, false)
            }
            controller = main {
                androidx.media3.session.MediaController.Builder(context,
                    androidx.media3.session.SessionToken(context, android.content.ComponentName(context,
                        chromahub.rhythm.app.infrastructure.service.MediaPlaybackService::class.java)))
                    .buildAsync()
            }.get(15, java.util.concurrent.TimeUnit.SECONDS)
            val activeController = controller!!
            main {
                activeController.volume = 0f
                activeController.setMediaItem(androidx.media3.common.MediaItem.Builder()
                    .setMediaId("rate-regression").setUri(android.net.Uri.fromFile(file))
                    .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder()
                        .setTitle("Original title").setArtist("Regression fixture").build()).build())
                activeController.prepare()
                activeController.play()
            }
            compose.waitUntil(10000) { main { activeController.isPlaying } }
            main {
                settings.setDefaultPlaybackSpeed(1f)
                settings.setUseDefaultPlaybackSpeed(true)
            }
            repeat(2) {
                val vm = main {
                    chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel(
                        context.applicationContext as android.app.Application).also { store.put("player", it) }
                }
                compose.waitUntil(10000) { vm.serviceConnected.value }
                main {
                    assertEquals(1.3f, activeController.playbackParameters.speed)
                    assertEquals(0.8f, activeController.playbackParameters.pitch)
                    assertTrue(activeController.isPlaying)
                    store.clear()
                }
            }
            // Keep a UI controller alive as it is when the owner backgrounds the app.
            val liveVm = main {
                chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel(
                    context.applicationContext as android.app.Application).also { store.put("player", it) }
            }
            compose.waitUntil(10000) { liveVm.serviceConnected.value }
            android.os.SystemClock.sleep(1000)
            val historyTimestamp = main { settings.lastPlayedTimestamp.value }
            repeat(3) { line ->
                val text = "Speaker lyric $line"
                val lyrics = android.os.Bundle().apply {
                    putString("song_id", "rate-regression")
                    putStringArrayList("lyric_texts", arrayListOf(text))
                    putLongArray("lyric_timestamps", longArrayOf(0L))
                }
                val result = main {
                    activeController.sendCustomCommand(androidx.media3.session.SessionCommand(
                        "UPDATE_LYRICS_DATA", android.os.Bundle.EMPTY), lyrics)
                }.get(10, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, result.resultCode)
                compose.waitUntil(10000) { main { activeController.mediaMetadata.title.toString() == text } }
                // Let asynchronous timeline/transition callbacks run before asserting stability.
                android.os.SystemClock.sleep(1200)
                main {
                    assertEquals(1.3f, activeController.playbackParameters.speed)
                    assertEquals(0.8f, activeController.playbackParameters.pitch)
                    assertEquals(historyTimestamp, settings.lastPlayedTimestamp.value)
                    assertTrue(activeController.isPlaying)
                }
            }
            main {
                assertEquals(1.3f, activeController.playbackParameters.speed)
                assertEquals(0.8f, activeController.playbackParameters.pitch)
                assertTrue(activeController.isPlaying)
                activeController.addMediaItem(androidx.media3.common.MediaItem.Builder()
                    .setMediaId("rate-regression-next").setUri(android.net.Uri.fromFile(file))
                    .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder()
                        .setTitle("Next title").setArtist("Regression fixture").build()).build())
                assertEquals(1.3f, activeController.playbackParameters.speed)
            }
            // MediaController receives the service's updated command availability asynchronously.
            // An immediate Next in the same call as Add can still be unavailable and ignored.
            compose.waitUntil(5000) { main { activeController.mediaItemCount == 2 &&
                activeController.isCommandAvailable(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) } }
            main { activeController.seekToNextMediaItem() }
            compose.waitUntil(5000) { main { activeController.currentMediaItemIndex == 1 &&
                activeController.playbackParameters.speed == 1f } }
            main { assertEquals(0.8f, activeController.playbackParameters.pitch) }
        } finally {
            main {
                store.clear()
                controller?.stop()
                controller?.release()
                context.stopService(Intent(context, chromahub.rhythm.app.infrastructure.service.MediaPlaybackService::class.java))
                settings.setUseDefaultPlaybackSpeed(savedDefault)
                settings.setDefaultPlaybackSpeed(savedDefaultSpeed)
                settings.setBluetoothLyricsEnabled(savedLyrics)
                settings.setQueuePersistenceEnabled(savedQueue)
                settings.setStopPlaybackOnAppClose(savedClose)
            }
            file.delete()
        }
    }

    @Test fun entranceFramesDoNotRecomposeOrRemeasureContent() {
        val progress = mutableFloatStateOf(0f)
        var compositions = 0
        var layouts = 0
        main {
            host!!.setContent {
                SideEffect { compositions++ }
                Box(Modifier.size(100.dp)
                    .layout { measurable, constraints ->
                        layouts++
                        val placeable = measurable.measure(constraints)
                        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                    }
                    .playerEntranceMotion(progress, 0f, 1f, 40.dp))
            }
        }
        compose.waitForIdle()
        val initialCompositions = compositions
        val initialLayouts = layouts
        repeat(20) { step ->
            main { progress.floatValue = (step + 1) / 20f }
            compose.waitForIdle()
        }
        assertEquals(initialCompositions, compositions)
        assertEquals(initialLayouts, layouts)
    }

    @Test fun canvasKeepsRenderingWhenTheArtworkUrlChanges() {
        val files = listOf("red", "blue").map { color ->
            java.io.File(context.cacheDir, "canvas-$color.mp4").also { file ->
                instrumentation.context.assets.open("canvas-regression/$color.mp4").use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
            }
        }
        val url = mutableStateOf(android.net.Uri.fromFile(files[0]).toString())
        fun texture(view: android.view.View): android.view.TextureView? {
            if (view is android.view.TextureView) return view
            if (view is android.view.ViewGroup) {
                for (index in 0 until view.childCount) texture(view.getChildAt(index))?.let { return it }
            }
            return null
        }
        fun hasColor(red: Boolean): Boolean = main {
            val bitmap = texture(host!!.window.decorView)?.getBitmap(16, 16) ?: return@main false
            try {
                val pixel = bitmap.getPixel(8, 8)
                if (red) android.graphics.Color.red(pixel) > 200 && android.graphics.Color.blue(pixel) < 50
                else android.graphics.Color.blue(pixel) > 200 && android.graphics.Color.red(pixel) < 50
            } finally { bitmap.recycle() }
        }
        fun waitForColor(red: Boolean) {
            try { compose.waitUntil(15000) { hasColor(red) } }
            catch (error: androidx.compose.ui.test.ComposeTimeoutException) {
                val details = main {
                    val view = texture(host!!.window.decorView)
                    "available=${view?.isAvailable}, size=${view?.width}x${view?.height}, hardware=${view?.isHardwareAccelerated}"
                }
                throw AssertionError("Missing ${if (red) "red" else "blue"} decoded frame: $details", error)
            }
        }
        try {
            main {
                host!!.setContent {
                    // Exercise the production renderer with local clips. Network/consent
                    // eligibility belongs to CanvasArtworkPlayer and has separate policy tests.
                    chromahub.rhythm.app.shared.presentation.components.player.CanvasVideoSurface(
                        primaryUrl = url.value, fallbackUrl = null, modifier = Modifier.size(100.dp))
                }
            }
            compose.waitForIdle()
            waitForColor(red = true)
            val originalView = main { texture(host!!.window.decorView) }
            main { url.value = android.net.Uri.fromFile(files[1]).toString() }
            waitForColor(red = false)
            main { assertSame("Changing artwork should retain the video view", originalView, texture(host!!.window.decorView)) }
        } finally {
            main {
                host!!.setContent { }
            }
            files.forEach { it.delete() }
        }
    }

    @Test fun firstMetadataLoadDoesNotMoveAnchorsOrRequireASecondDismissSwipe() {
        val loaded = mutableStateOf(false)
        var dismissals = 0
        var state: SheetState? = null
        main {
            host!!.setContent {
                MaterialTheme {
                    val list = rememberLazyListState()
                    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden,
                        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
                    SideEffect { state = sheet }
                    RhythmAdaptiveModalSheet(
                        adaptiveType = SheetAdaptiveType.BOTTOM_SHEET_ONLY,
                        sheetState = sheet, onDismissRequest = { dismissals++ }
                    ) {
                        SongInfoSheetViewport {
                            Text("Song information", Modifier.fillMaxWidth().height(80.dp).testTag("info-header"))
                            AdaptiveSheetScrollContainer(lazyListState = list,
                                reserveScrollBarSpace = true, modifier = Modifier.weight(1f)) { end ->
                                LazyColumn(state = list, contentPadding = PaddingValues(end = end)) {
                                    items(if (loaded.value) 30 else 1) { Text("Metadata $it", Modifier.height(64.dp)) }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.waitUntil(5000) { main { state?.currentValue == SheetValue.Expanded && !state!!.isAnimationRunning } }
        val initialOffset = main { state!!.requireOffset() }
        val node = compose.onNodeWithTag("info-header")
        node.performTouchInput { down(center); moveBy(Offset(0f, 100f), 100) }
        val before = main { state!!.requireOffset() }
        assertTrue("The first movement must actually drag the sheet: $initialOffset -> $before", before > initialOffset)
        main { loaded.value = true }
        compose.waitForIdle()
        val after = main { state!!.requireOffset() }
        assertEquals("Loading must not move the drag anchor", before, after, 1f)
        // Supply normal motion samples so VelocityTracker sees a flick, not one event after
        // a 150 ms gap (outside its velocity history window).
        node.performTouchInput { repeat(5) { moveBy(Offset(0f, 80f), 16) }; up() }
        compose.waitForIdle()
        main {
            assertTrue("Dismissals=$dismissals, current=${state!!.currentValue}, target=${state!!.targetValue}, offset=${state!!.requireOffset()}", dismissals > 0)
            assertEquals(SheetValue.Hidden, state!!.currentValue)
        }
    }
}
