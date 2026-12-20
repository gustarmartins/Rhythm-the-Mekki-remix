/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio

import chromahub.rhythm.app.util.BtCodecCapabilityStatus
import chromahub.rhythm.app.util.BtCodecInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

enum class AudioHealthLevel {
    GOOD,
    CAUTION,
    WARNING
}

data class AudioOutputRouteSnapshot(
    val typeLabel: String = "Speaker",
    val deviceName: String? = null,
    val isBluetoothA2dp: Boolean = false,
    val isBleAudio: Boolean = false,
    val isUsb: Boolean = false,
    val supportedSampleRatesHz: List<Int> = emptyList(),
    val supportedEncodings: List<String> = emptyList()
)

data class AudioTrackSnapshot(
    val formatMime: String? = null,
    val sampleRateHz: Int = 0,
    val channelCount: Int = 0,
    val bitrateBps: Int = 0,
    val inputPcmLabel: String? = null,
    val outputEncodingLabel: String? = null,
    val isFloatPipeline: Boolean = false,
    val isActualOffload: Boolean = false,
    val audioTrackInitialized: Boolean = false,
    val bufferSizeBytes: Int = 0,
    val audioSessionId: Int = 0,
    val peakDbfs: Float? = null,
    val clippedSampleCount: Long = 0L,
    val totalScannedSamples: Long = 0L
)

data class OffloadProbeSnapshot(
    val requested: Boolean = false,
    val eligible: Boolean = false,
    val blockers: List<String> = emptyList(),
    val routeSupportsOffload: Boolean? = null,
    val directPlaybackMode: String? = null,
    val probedFormatLabel: String? = null
)

data class InstalledDspApp(
    val packageName: String,
    val label: String,
    val hasLaunchOrPanel: Boolean = false
)

data class DspStatusSnapshot(
    val platformEqualizerAttached: Boolean = false,
    val equalizerEnabled: Boolean = false,
    val bassBoostEnabled: Boolean = false,
    val bassBoostStrength: Int = 0,
    val spatializerEnabled: Boolean = false,
    val monoAudioEnabled: Boolean = false,
    val replayGainEnabled: Boolean = false,
    val replayGainModeLabel: String = "Off",
    val replayGainHasTags: Boolean? = null,
    val replayGainGainDb: Float? = null,
    val replayGainDrc: Boolean = false,
    val replayGainUntaggedPreampDb: Float = 0f,
    val skipSilenceEnabled: Boolean = false,
    val crossfadeEnabled: Boolean = false,
    val playbackRateModified: Boolean = false,
    val usbBitPerfectActive: Boolean = false,
    val liteOffloadEnforced: Boolean = false,
    val jamesInAppScope: String = "OFF",
    val jamesInAppActive: Boolean = false,
    val jamesInAppPresetName: String? = null,
    val jamesInAppGainDb: Double? = null,
    val jamesInAppCeilingDb: Double? = null,
    val jamesInAppOmittedStages: List<String> = emptyList(),
    val externalEffectSessionSent: Int = 0,
    val systemEffectDescriptors: List<String> = emptyList(),
    val installedDspApps: List<InstalledDspApp> = emptyList(),
    val lastUpdatedMs: Long = 0L
)

data class AudioOutputStatusSnapshot(
    val route: AudioOutputRouteSnapshot = AudioOutputRouteSnapshot(),
    val btCodec: BtCodecInfo? = null,
    val track: AudioTrackSnapshot = AudioTrackSnapshot(),
    val offload: OffloadProbeSnapshot = OffloadProbeSnapshot(),
    val dsp: DspStatusSnapshot = DspStatusSnapshot(),
    val rootStatus: RootAudioSnapshot = RootAudioSnapshot()
)

data class AudioOutputVerdict(
    val healthLevel: AudioHealthLevel,
    val healthLabel: String,
    val summaryHeader: String,
    val summaryDetail: String,
    val actionHint: String?,
    val offloadTitle: String,
    val offloadDetail: String,
    val routeSummary: String,
    val btCodecLine: String?,
    val btCapabilitiesLine: String?,
    val clippingLine: String?,
    val rhythmDspSummary: String,
    val externalDspSummary: String,
    val visibilityNote: String,
    val warnings: List<String>
)

private const val REAL_OVERLOAD_DBFS = 0.1f
private const val BOOST_CLIP_MIN_SAMPLES = 64L
private const val BOOST_CLIP_MIN_RATIO = 0.002

fun evaluateAudioOutputStatus(snapshot: AudioOutputStatusSnapshot): AudioOutputVerdict {
    val route = snapshot.route
    val root = snapshot.rootStatus
    val publicBt = snapshot.btCodec
    val bt = if (root.available && root.btCodec != null) {
        when {
            publicBt == null || publicBt.codec == null || publicBt.capabilityStatus == BtCodecCapabilityStatus.PRIVILEGED_DENIED ->
                root.btCodec.copy(deviceName = route.deviceName ?: root.btCodec.deviceName)
            publicBt.selectableCodecs.isEmpty() && root.btCodec.selectableCodecs.isNotEmpty() ->
                publicBt.copy(selectableCodecs = root.btCodec.selectableCodecs)
            else -> publicBt
        }
    } else {
        publicBt
    }
    val track = snapshot.track
    val offload = snapshot.offload
    val effectiveRouteSupportsOffload = if (route.isBluetoothA2dp && root.available && root.policy.btOffloadEnabled != null) {
        root.policy.btOffloadEnabled
    } else {
        offload.routeSupportsOffload
    }
    val dsp = snapshot.dsp

    val routeSummary = buildString {
        if (!route.deviceName.isNullOrBlank()) {
            append(route.deviceName)
            append(" · ")
        }
        append(route.typeLabel)
    }
    val shortDeviceName = route.deviceName?.takeIf { it.isNotBlank() } ?: route.typeLabel

    val btCodecLine = if (route.isBluetoothA2dp || route.isBleAudio) {
        when {
            bt?.codec != null -> buildList {
                add(bt.codec)
                bt.sampleRateHz?.let { add(formatSampleRate(it)) }
                bt.bitsPerSample?.let { add("$it-bit") }
                when (bt.channelConfig) {
                    12 /* AudioFormat.CHANNEL_OUT_STEREO */ -> add("Stereo")
                    4 /* AudioFormat.CHANNEL_OUT_MONO */ -> add("Mono")
                }
                bt.quality?.let { add(it) }
            }.joinToString(" · ")
            bt?.capabilityStatus == BtCodecCapabilityStatus.PRIVILEGED_DENIED ->
                "Codec hidden by Android"
            bt?.capabilityStatus == BtCodecCapabilityStatus.PERMISSION_MISSING ->
                "Bluetooth permission needed"
            bt?.capabilityStatus == BtCodecCapabilityStatus.NO_ACTIVE_DEVICE ->
                "No active BT device"
            route.isBleAudio ->
                "LE Audio"
            else ->
                "Codec unavailable"
        }
    } else null

    val btCapabilitiesLine = if (route.isBluetoothA2dp) {
        when {
            bt != null && bt.selectableCodecs.isNotEmpty() ->
                "Supports: ${bt.selectableCodecs.joinToString(", ")}"
            bt != null && bt.localCodecs.isNotEmpty() ->
                "Phone: ${bt.localCodecs.joinToString(", ")}"
            else -> null
        }
    } else null

    val offloadShort: String
    val offloadTitle: String
    val offloadDetail: String
    when {
        dsp.usbBitPerfectActive -> {
            offloadShort = "Bit-Perfect"
            offloadTitle = "Off · USB Bit-Perfect"
            offloadDetail = "Direct USB PCM active; offload stays off."
        }
        !offload.requested && !dsp.liteOffloadEnforced -> {
            offloadShort = "Offload Off"
            offloadTitle = "Off · Software PCM"
            offloadDetail = if (effectiveRouteSupportsOffload == false && route.isBluetoothA2dp) {
                "BT A2DP uses PCM mixing on this phone, so offload won't engage here."
            } else if (effectiveRouteSupportsOffload == true) {
                "This output supports compressed offload."
            } else {
                "Decoded in Rhythm via ${if (track.isFloatPipeline) "32-bit float PCM" else "PCM"}."
            }
        }
        track.audioTrackInitialized && track.isActualOffload -> {
            offloadShort = "Offload On"
            offloadTitle = "On · Active (Hardware Offload)"
            offloadDetail = "Hardware offload is running for this track."
        }
        !offload.eligible -> {
            val activeBlockers = offload.blockers.filterNot { it == "Toggle off" }
            offloadShort = "Offload Blocked"
            offloadTitle = "On · Blocked"
            offloadDetail = if (activeBlockers.isNotEmpty()) {
                "Blocked by ${activeBlockers.joinToString(", ")}."
            } else {
                "Blocked by active playback settings."
            }
        }
        effectiveRouteSupportsOffload == false -> {
            offloadShort = "PCM Only"
            offloadTitle = "On · Route uses PCM mixer"
            offloadDetail = "${route.typeLabel} uses PCM mixing on this phone instead of offload."
        }
        track.audioTrackInitialized && !track.isActualOffload -> {
            offloadShort = "PCM Fallback"
            offloadTitle = "On · Fallback to PCM"
            offloadDetail = "Requested offload, but Android opened standard PCM for this track."
        }
        else -> {
            offloadShort = "Offload On"
            offloadTitle = "On · Requested"
            offloadDetail = "Waiting for playback to confirm offload vs PCM."
        }
    }

    val rhythmBoostActive = dsp.equalizerEnabled ||
        dsp.bassBoostEnabled ||
        dsp.spatializerEnabled ||
        dsp.jamesInAppActive ||
        (dsp.replayGainEnabled && ((dsp.replayGainGainDb ?: dsp.replayGainUntaggedPreampDb) > 0.1f))

    val peakDb = track.peakDbfs
    val clippedRatio = if (track.totalScannedSamples > 0L) {
        track.clippedSampleCount.toDouble() / track.totalScannedSamples.toDouble()
    } else 0.0
    val isOverloadedInRhythm = peakDb != null && peakDb >= REAL_OVERLOAD_DBFS
    val isSustainedBoostClipping = rhythmBoostActive &&
        track.totalScannedSamples > 0L &&
        track.clippedSampleCount >= BOOST_CLIP_MIN_SAMPLES &&
        clippedRatio >= BOOST_CLIP_MIN_RATIO
    val isLoudMasterOnly = !isOverloadedInRhythm &&
        !isSustainedBoostClipping &&
        peakDb != null &&
        (track.clippedSampleCount > 0L || peakDb >= -0.1f)

    val clippingLine = when {
        track.totalScannedSamples <= 0L || peakDb == null -> null
        isOverloadedInRhythm ->
            "Peak ${formatSignedDb(peakDb)} dBFS · Overloaded in Rhythm"
        isSustainedBoostClipping ->
            "Peak ${formatDb(peakDb)} dBFS · Heavy peaks with Rhythm boost on"
        isLoudMasterOnly ->
            "Peak ${formatDb(peakDb)} dBFS · Loud master (Rhythm isn't clipping)"
        else ->
            "Peak ${formatDb(peakDb)} dBFS · Clean headroom"
    }

    val rhythmActiveStages = buildList {
        if (dsp.usbBitPerfectActive) add("USB Bit-Perfect")
        if (dsp.equalizerEnabled) add("EQ")
        if (dsp.bassBoostEnabled) add("Bass ${dsp.bassBoostStrength / 10}%")
        if (dsp.spatializerEnabled) add("Spatializer")
        if (dsp.monoAudioEnabled) add("Mono")
        if (dsp.replayGainEnabled) {
            val rgDetail = buildString {
                append("ReplayGain")
                if (dsp.replayGainGainDb != null) {
                    append(" ${formatSignedDb(dsp.replayGainGainDb)} dB")
                } else if (dsp.replayGainHasTags == false) {
                    append(" (untagged ${formatSignedDb(dsp.replayGainUntaggedPreampDb)} dB)")
                }
            }
            add(rgDetail)
        }
        if (dsp.jamesInAppActive) {
            val g = dsp.jamesInAppGainDb?.let { " ${formatSignedDb(it.toFloat())} dB" }.orEmpty()
            add("In-app JamesDSP$g")
        }
        if (dsp.skipSilenceEnabled) add("Skip Silence")
        if (dsp.crossfadeEnabled) add("Crossfade")
        if (dsp.playbackRateModified) add("Speed/Pitch")
    }
    val rhythmDspSummary = if (rhythmActiveStages.isEmpty()) {
        "Rhythm effects: Off"
    } else {
        "Rhythm effects: ${rhythmActiveStages.joinToString(" · ")}"
    }

    val installedExternalNames = dsp.installedDspApps.map { it.label }.distinct()
    val fallbackExternalDspSummary = if (installedExternalNames.isEmpty()) {
        "External DSP apps: None"
    } else {
        "External DSP apps: ${installedExternalNames.joinToString(", ")}"
    }
    val externalDspSummary = if (root.available) {
        val parts = buildList {
            if (root.jamesDsp.installed) {
                val jdspState = when (root.jamesDsp.enabled) {
                    true -> {
                        val extras = buildList {
                            root.jamesDsp.postGainDb?.let { add("${formatSignedDb(it.toFloat())} dB") }
                            root.jamesDsp.limiterThresholdDb?.let { add("lim ${formatDb(it.toFloat())} dB") }
                        }
                        if (extras.isNotEmpty()) "ON (${extras.joinToString(", ")})" else "ON"
                    }
                    false -> "OFF"
                    null -> "Unknown"
                }
                add("JamesDSP: $jdspState")
            }
            if (root.dolbyEnabled != null) {
                val dolbyState = if (root.dolbyEnabled) {
                    "ON (${RootAudioDiagnostics.formatDolbyProfile(root.dolbyProfile)})"
                } else {
                    "OFF"
                }
                add("Dolby: $dolbyState")
            }
            if (root.soundAlive.k2hdEnabled == true) {
                add("K2HD: ON")
            }
        }
        if (parts.isNotEmpty()) parts.joinToString(" · ") else fallbackExternalDspSummary
    } else {
        fallbackExternalDspSummary
    }

    val visibilityNote = when {
        root.available -> "Live root readback active"
        root.attempted && !root.available -> "Root unavailable (${root.error ?: "denied"})"
        else -> "Enable root reads for hidden BT codecs & live DSP state."
    }

    val hasStackedEq = dsp.platformEqualizerAttached &&
        dsp.installedDspApps.any { it.packageName == "james.dsp" } &&
        (!root.available || root.jamesDsp.enabled != false)
    val dolbyAndJamesBothOn = root.available && root.dolbyEnabled == true && root.jamesDsp.enabled == true
    val dolbyOnLoudTrack = root.available &&
        root.dolbyEnabled == true &&
        !dolbyAndJamesBothOn &&
        (isLoudMasterOnly || isOverloadedInRhythm)
    val jamesNoHeadroomLoud = root.available &&
        root.jamesDsp.enabled == true &&
        (root.jamesDsp.postGainDb ?: 0.0) >= 0.0 &&
        (root.jamesDsp.limiterThresholdDb ?: 0.0) > -0.5 &&
        isLoudMasterOnly
    val offloadBlocked = offload.requested && !offload.eligible && !dsp.usbBitPerfectActive
    val offloadPcmOnBt = offload.requested && effectiveRouteSupportsOffload == false && route.isBluetoothA2dp
    val confirmedExternalDspOff = root.available &&
        root.dolbyEnabled == false &&
        (!root.jamesDsp.installed || root.jamesDsp.enabled == false)

    val warnings = buildList {
        if (isOverloadedInRhythm) {
            add("Rhythm output exceeds 0 dBFS. Lower EQ/preamp or add negative ReplayGain headroom.")
        } else if (isSustainedBoostClipping) {
            add("Rhythm boosts are pushing a loud track into 0 dBFS. Lower EQ/bass boost.")
        }
        if (hasStackedEq) {
            add("Rhythm EQ is active while JamesDSP is installed — turn Rhythm EQ off to avoid stacking.")
        }
        if (dolbyAndJamesBothOn) {
            add("Dolby Atmos and JamesDSP are both ON — they may stack or fight each other.")
        }
        if (dolbyOnLoudTrack) {
            add("Dolby Atmos (${RootAudioDiagnostics.formatDolbyProfile(root.dolbyProfile)}) is ON during a loud 0 dBFS track — turn it off if distortion occurs.")
        }
        if (jamesNoHeadroomLoud) {
            val g = formatSignedDb((root.jamesDsp.postGainDb ?: 0.0).toFloat())
            val lim = formatDb((root.jamesDsp.limiterThresholdDb ?: 0.0).toFloat())
            add("JamesDSP is ON with no headroom (post-gain $g dB, limiter $lim dB) on a loud track.")
        }
        if (offloadBlocked) {
            val activeBlockers = offload.blockers.filterNot { it == "Toggle off" }
            if (activeBlockers.isNotEmpty()) {
                add("Offload is blocked by ${activeBlockers.joinToString(", ")}.")
            }
        }
        if (offloadPcmOnBt) {
            add("Offload toggle won't engage on Bluetooth A2DP on this phone.")
        }
        if (dsp.replayGainEnabled && dsp.replayGainHasTags == false && kotlin.math.abs(dsp.replayGainUntaggedPreampDb) < 0.1f) {
            add("ReplayGain is ON, but this song has no RG tags (0 dB applied).")
        }
        if (dsp.jamesInAppScope == "PROJECTION" && !dsp.jamesInAppActive) {
            add("In-app JamesDSP is set to Android Auto only.")
        }
        if (dsp.jamesInAppActive && dsp.jamesInAppOmittedStages.isNotEmpty()) {
            add("In-app JamesDSP skips: ${dsp.jamesInAppOmittedStages.joinToString(", ")}.")
        }
        if (isLoudMasterOnly && installedExternalNames.isNotEmpty() && !confirmedExternalDspOff && !dolbyOnLoudTrack && !jamesNoHeadroomLoud && !dolbyAndJamesBothOn) {
            add("Loud track (0 dBFS) — if it sounds distorted, check external EQ/Dolby/SoundAlive.")
        }
    }

    val healthLevel = when {
        isOverloadedInRhythm -> AudioHealthLevel.WARNING
        isSustainedBoostClipping || hasStackedEq || dolbyAndJamesBothOn || dolbyOnLoudTrack || jamesNoHeadroomLoud || offloadBlocked || offloadPcmOnBt -> AudioHealthLevel.CAUTION
        else -> AudioHealthLevel.GOOD
    }
    val healthLabel = when {
        isOverloadedInRhythm -> "Overloaded"
        isSustainedBoostClipping -> "Check boost"
        dolbyAndJamesBothOn -> "DSP conflict"
        hasStackedEq -> "Stacked EQ"
        dolbyOnLoudTrack -> "Dolby + loud track"
        jamesNoHeadroomLoud -> "No headroom"
        offloadBlocked -> "Offload blocked"
        offloadPcmOnBt -> "PCM only"
        else -> "OK"
    }
    val summaryHeader = "$shortDeviceName · $offloadShort"
    val summaryDetail = when {
        route.isBluetoothA2dp && bt?.codec != null -> buildString {
            append(bt.codec)
            bt.sampleRateHz?.let { append(" · ").append(formatSampleRate(it)) }
            bt.quality?.let { append(" · ").append(it) }
            if (bt.selectableCodecs.isNotEmpty()) {
                append(" (supports ").append(bt.selectableCodecs.joinToString(", ")).append(")")
            }
        }
        route.isBluetoothA2dp && bt?.capabilityStatus == BtCodecCapabilityStatus.PRIVILEGED_DENIED ->
            "Bluetooth · Codec hidden by Android"
        route.isBluetoothA2dp ->
            "Bluetooth A2DP"
        route.isBleAudio ->
            "Bluetooth LE Audio"
        route.isUsb && dsp.usbBitPerfectActive ->
            "USB DAC · Direct PCM"
        route.isUsb ->
            "USB Audio"
        else ->
            track.outputEncodingLabel?.let { "$it PCM" } ?: route.typeLabel
    }
    val actionHint = when {
        isOverloadedInRhythm -> "Lower EQ or preamp to stop digital overload."
        isSustainedBoostClipping -> "Lower Rhythm EQ/boost on this loud track."
        dolbyAndJamesBothOn -> "Turn off either Dolby Atmos or JamesDSP."
        hasStackedEq -> "Turn Rhythm EQ off while JamesDSP is installed."
        dolbyOnLoudTrack -> "Dolby Atmos is ON during a loud track — toggle off if harsh."
        jamesNoHeadroomLoud -> "Lower JamesDSP post-gain or limiter threshold on loud tracks."
        offloadBlocked -> warnings.firstOrNull()
        offloadPcmOnBt -> "Offload only works on Speaker/USB on this phone."
        else -> null
    }

    return AudioOutputVerdict(
        healthLevel = healthLevel,
        healthLabel = healthLabel,
        summaryHeader = summaryHeader,
        summaryDetail = summaryDetail,
        actionHint = actionHint,
        offloadTitle = offloadTitle,
        offloadDetail = offloadDetail,
        routeSummary = routeSummary,
        btCodecLine = btCodecLine,
        btCapabilitiesLine = btCapabilitiesLine,
        clippingLine = clippingLine,
        rhythmDspSummary = rhythmDspSummary,
        externalDspSummary = externalDspSummary,
        visibilityNote = visibilityNote,
        warnings = warnings
    )
}

fun formatSampleRate(hz: Int): String = when {
    hz <= 0 -> "Unknown"
    hz % 1000 == 0 -> "${hz / 1000} kHz"
    else -> String.format(Locale.US, "%.1f kHz", hz / 1000.0)
}

fun formatDb(db: Float): String = String.format(Locale.US, "%.1f", db)

fun formatSignedDb(db: Float): String = String.format(Locale.US, "%+.1f", db)

/**
 * Shared in-process snapshot holder linking playback engine / service telemetry to Settings UI
 * without holding Activity or Service references.
 */
object AudioOutputStatusHub {
    private val _snapshot = MutableStateFlow(AudioOutputStatusSnapshot())
    val snapshot: StateFlow<AudioOutputStatusSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var refreshHandler: (() -> Unit)? = null

    fun setRefreshHandler(handler: (() -> Unit)?) {
        refreshHandler = handler
    }

    fun hasRefreshHandler(): Boolean = refreshHandler != null

    fun requestRefresh() {
        refreshHandler?.invoke()
    }

    fun update(transform: (AudioOutputStatusSnapshot) -> AudioOutputStatusSnapshot) {
        _snapshot.update(transform)
    }

    fun updateRoute(route: AudioOutputRouteSnapshot) {
        _snapshot.update { it.copy(route = route) }
    }

    fun updateBtCodec(btCodec: BtCodecInfo?) {
        _snapshot.update { it.copy(btCodec = btCodec) }
    }

    fun updateTrack(transform: (AudioTrackSnapshot) -> AudioTrackSnapshot) {
        _snapshot.update { it.copy(track = transform(it.track)) }
    }

    fun updateOffload(offload: OffloadProbeSnapshot) {
        _snapshot.update { it.copy(offload = offload) }
    }

    fun updateDsp(transform: (DspStatusSnapshot) -> DspStatusSnapshot) {
        _snapshot.update { it.copy(dsp = transform(it.dsp).copy(lastUpdatedMs = System.currentTimeMillis())) }
    }

    fun updateRootStatus(rootStatus: RootAudioSnapshot) {
        _snapshot.update { it.copy(rootStatus = rootStatus) }
    }
}
