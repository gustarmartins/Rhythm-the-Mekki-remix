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
    val dsp: DspStatusSnapshot = DspStatusSnapshot()
)

data class AudioOutputVerdict(
    val healthLevel: AudioHealthLevel,
    val healthLabel: String,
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

private val LOSSY_BT_CODECS = setOf("SBC", "AAC")

fun evaluateAudioOutputStatus(snapshot: AudioOutputStatusSnapshot): AudioOutputVerdict {
    val route = snapshot.route
    val bt = snapshot.btCodec
    val track = snapshot.track
    val offload = snapshot.offload
    val dsp = snapshot.dsp

    val routeSummary = buildString {
        if (!route.deviceName.isNullOrBlank()) {
            append(route.deviceName)
            append(" · ")
        }
        append(route.typeLabel)
    }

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
                "Codec hidden by Android (requires privileged permission / CDM association)"
            bt?.capabilityStatus == BtCodecCapabilityStatus.PERMISSION_MISSING ->
                "Codec unavailable (Bluetooth Connect permission missing)"
            bt?.capabilityStatus == BtCodecCapabilityStatus.NO_ACTIVE_DEVICE ->
                "No active A2DP device reported"
            route.isBleAudio ->
                "LE Audio active (codec details not exposed on A2DP API)"
            else ->
                "Codec unavailable (waiting for Bluetooth codec status)"
        }
    } else null

    val btCapabilitiesLine = if (route.isBluetoothA2dp) {
        when {
            bt != null && bt.selectableCodecs.isNotEmpty() ->
                "Supports: ${bt.selectableCodecs.joinToString(", ")}"
            bt != null && bt.localCodecs.isNotEmpty() ->
                "Phone supports: ${bt.localCodecs.joinToString(", ")}"
            bt?.capabilityStatus == BtCodecCapabilityStatus.PRIVILEGED_DENIED ->
                "Supported codecs: hidden by Android on this device"
            else -> null
        }
    } else null

    val offloadTitle: String
    val offloadDetail: String
    when {
        dsp.usbBitPerfectActive -> {
            offloadTitle = "Off · USB Bit-Perfect"
            offloadDetail = "Bypassed so USB DAC receives direct PCM without offload interference."
        }
        !offload.requested && !dsp.liteOffloadEnforced -> {
            offloadTitle = "Off · Software PCM"
            offloadDetail = if (offload.routeSupportsOffload == false && route.isBluetoothA2dp) {
                "Bluetooth A2DP on this device uses the PCM mixer, so enabling offload won't engage hardware offload here."
            } else if (offload.routeSupportsOffload == true) {
                "This output route reports compressed offload support for the probed format."
            } else {
                "Audio is decoded in Rhythm and sent via PCM${if (track.isFloatPipeline) " (32-bit float)" else ""}."
            }
        }
        track.audioTrackInitialized && track.isActualOffload -> {
            offloadTitle = "On · Active (Hardware Offload)"
            offloadDetail = "Active AudioTrack is running compressed hardware offload."
        }
        !offload.eligible -> {
            val activeBlockers = offload.blockers.filterNot { it == "Toggle off" }
            offloadTitle = "On · Blocked"
            offloadDetail = if (activeBlockers.isNotEmpty()) {
                "Blocked by: ${activeBlockers.joinToString(", ")}"
            } else {
                "Blocked by active playback settings."
            }
        }
        offload.routeSupportsOffload == false -> {
            offloadTitle = "On · Route uses PCM mixer"
            offloadDetail = "Eligible in Rhythm, but ${route.typeLabel} does not engage compressed offload for ${offload.probedFormatLabel ?: "this format"}."
        }
        track.audioTrackInitialized && !track.isActualOffload -> {
            offloadTitle = "On · Fallback to PCM"
            offloadDetail = "Rhythm requested offload, but Android opened a standard PCM AudioTrack for this track/route."
        }
        else -> {
            offloadTitle = "On · Requested"
            offloadDetail = "Waiting for playback track initialization to confirm hardware offload vs PCM fallback."
        }
    }

    val clippingDetected = track.peakDbfs != null &&
        (track.clippedSampleCount > 0L || track.peakDbfs >= -0.05f)
    val clippingLine = when {
        track.totalScannedSamples <= 0L || track.peakDbfs == null -> null
        track.clippedSampleCount > 0L ->
            "Peak ${formatDb(track.peakDbfs)} dBFS · ${track.clippedSampleCount} full-scale clipped sample${if (track.clippedSampleCount == 1L) "" else "s"}"
        track.peakDbfs >= -0.05f ->
            "Peak ${formatDb(track.peakDbfs)} dBFS (very hot / near clipping)"
        else ->
            "Peak ${formatDb(track.peakDbfs)} dBFS · No clipping detected in Rhythm output"
    }

    val rhythmActiveStages = buildList {
        if (dsp.usbBitPerfectActive) add("USB Bit-Perfect")
        if (dsp.equalizerEnabled) add(if (dsp.platformEqualizerAttached) "EQ (Platform)" else "EQ")
        if (dsp.bassBoostEnabled) add("Bass Boost (${dsp.bassBoostStrength / 10}%)")
        if (dsp.spatializerEnabled) add("Spatializer")
        if (dsp.monoAudioEnabled) add("Mono")
        if (dsp.replayGainEnabled) {
            val rgDetail = buildString {
                append("ReplayGain")
                if (dsp.replayGainGainDb != null) {
                    append(" ${formatSignedDb(dsp.replayGainGainDb)} dB")
                } else if (dsp.replayGainHasTags == false) {
                    append(" (no tags, ${formatSignedDb(dsp.replayGainUntaggedPreampDb)} dB)")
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
        val pipeline = when {
            track.isActualOffload -> "Offload"
            track.isFloatPipeline -> "Float 32-bit"
            track.outputEncodingLabel != null -> track.outputEncodingLabel
            else -> "Clean PCM"
        }
        "Rhythm DSP: Off ($pipeline)"
    } else {
        "Rhythm DSP: ${rhythmActiveStages.joinToString(" · ")}"
    }

    val detectedExternalNames = buildList {
        dsp.systemEffectDescriptors.forEach { add(it) }
        dsp.installedDspApps.forEach { app ->
            if (none { it.equals(app.label, ignoreCase = true) }) add(app.label)
        }
    }
    val externalDspSummary = buildString {
        if (detectedExternalNames.isEmpty()) {
            append("External / OEM DSP: None detected")
        } else {
            append("System / External DSP detected: ${detectedExternalNames.joinToString(", ")}")
        }
        if (dsp.externalEffectSessionSent > 0) {
            append(" · Session #${dsp.externalEffectSessionSent} broadcast")
        }
    }

    val visibilityNote =
        "Android blocks non-root apps from reading live ON/OFF or EQ state of external & OEM DSPs (Dolby Atmos, SoundAlive, JamesDSP)."

    val warnings = buildList {
        if (track.clippedSampleCount > 0L) {
            add("Audio hits 0 dBFS inside Rhythm's output (hot/clipped master or boost). Lowering volume won't stop digital clipping. Check OEM EQ/Dolby or use ReplayGain / JamesDSP negative postgain.")
        } else if (track.peakDbfs != null && track.peakDbfs >= -0.05f) {
            add("Track peaks near 0 dBFS with little headroom. Adding bass/EQ downstream (Dolby, SoundAlive, or JamesDSP) can clip even at quiet volume.")
        }
        if (dsp.replayGainEnabled && dsp.replayGainHasTags == false && kotlin.math.abs(dsp.replayGainUntaggedPreampDb) < 0.1f) {
            add("ReplayGain is ON, but this track has no ReplayGain tags (0 dB untagged preamp).")
        }
        if (dsp.jamesInAppScope == "PROJECTION" && !dsp.jamesInAppActive) {
            add("In-app JamesDSP preset is set to Android Auto only (inactive on phone/Bluetooth).")
        }
        if (dsp.jamesInAppActive && dsp.jamesInAppOmittedStages.isNotEmpty()) {
            add("In-app JamesDSP skips: ${dsp.jamesInAppOmittedStages.joinToString(", ")} (EQ/postgain/limiter only).")
        }
        if (offload.requested && offload.routeSupportsOffload == false && route.isBluetoothA2dp) {
            add("Audio Offload is ON, but ${route.typeLabel} on this device routes through the PCM mixer.")
        }
        if (offload.requested && !offload.eligible && !dsp.usbBitPerfectActive) {
            val activeBlockers = offload.blockers.filterNot { it == "Toggle off" }
            if (activeBlockers.isNotEmpty()) {
                add("Audio Offload is blocked by ${activeBlockers.joinToString(", ")}.")
            }
        }
        if (route.isBluetoothA2dp && bt?.codec?.uppercase(Locale.US) in LOSSY_BT_CODECS) {
            val extra = if (bt?.selectableCodecs?.isNotEmpty() == true && bt.selectableCodecs.all { it.uppercase(Locale.US) in LOSSY_BT_CODECS }) {
                " (this headset only advertises ${bt.selectableCodecs.joinToString("/")})"
            } else ""
            add("Lossy Bluetooth codec (${bt?.codec})$extra — keep headroom before encoding to avoid bass distortion.")
        }
        if (dsp.platformEqualizerAttached && dsp.installedDspApps.any { it.packageName == "james.dsp" }) {
            add("Rhythm's platform Equalizer is attached while JamesDSP is installed; turning Rhythm EQ off avoids stacking effects.")
        }
    }

    val healthLevel = when {
        track.clippedSampleCount > 0L -> AudioHealthLevel.WARNING
        clippingDetected -> AudioHealthLevel.CAUTION
        dsp.platformEqualizerAttached && dsp.installedDspApps.any { it.packageName == "james.dsp" } -> AudioHealthLevel.CAUTION
        offload.requested && !offload.eligible && !dsp.usbBitPerfectActive -> AudioHealthLevel.CAUTION
        offload.requested && offload.routeSupportsOffload == false && route.isBluetoothA2dp -> AudioHealthLevel.CAUTION
        else -> AudioHealthLevel.GOOD
    }
    val healthLabel = when (healthLevel) {
        AudioHealthLevel.WARNING -> "Clipping detected"
        AudioHealthLevel.CAUTION -> if (clippingDetected) "Hot peak / check DSP" else "Check route / DSP"
        AudioHealthLevel.GOOD -> "Audio path OK"
    }

    return AudioOutputVerdict(
        healthLevel = healthLevel,
        healthLabel = healthLabel,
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
}
