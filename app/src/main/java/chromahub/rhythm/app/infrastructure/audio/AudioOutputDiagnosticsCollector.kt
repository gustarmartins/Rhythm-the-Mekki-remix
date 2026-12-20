/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.os.Build
import android.util.Log
import chromahub.rhythm.app.util.AudioCapabilitiesMonitor
import java.util.Locale

/**
 * Reads public, non-root Android audio route, offload-support, and system/external DSP metadata.
 * Android does not let ordinary apps query live ON/OFF state of OEM or third-party DSP engines.
 */
object AudioOutputDiagnosticsCollector {
    private const val TAG = "AudioOutputDiag"

    private data class KnownDspApp(val packageName: String, val label: String)

    private val KNOWN_DSP_APPS = listOf(
        KnownDspApp("james.dsp", "JamesDSP"),
        KnownDspApp("dev.gustar.jamescontrol", "JamesControl"),
        KnownDspApp("com.sec.android.app.soundalive", "Samsung SoundAlive / Dolby"),
        KnownDspApp("com.dolby.daxappui", "Dolby Atmos"),
        KnownDspApp("com.samsung.android.soundassistant", "Samsung SoundAssistant")
    )

    fun readRouteSnapshot(context: Context, preferUsbOutput: Boolean): AudioOutputRouteSnapshot {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return AudioOutputRouteSnapshot()

        val activeDevice = selectActiveOutputDevice(audioManager, context, preferUsbOutput)
        val btActive = if (preferUsbOutput && activeDevice?.isUsbType() == true) {
            null
        } else {
            runCatching { AudioCapabilitiesMonitor.activeBluetoothOutputDevice(audioManager, context) }.getOrNull()
        }

        val type = activeDevice?.type
        val isA2dp = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || btActive != null && (type == null || type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val isBle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
        } else false
        val isUsb = activeDevice?.isUsbType() == true

        val typeLabel = when {
            isUsb -> "USB Audio"
            isA2dp -> "Bluetooth A2DP"
            isBle -> "Bluetooth LE Audio"
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headphones"
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO"
            type == AudioDeviceInfo.TYPE_HDMI || type == AudioDeviceInfo.TYPE_HDMI_ARC || type == AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI"
            type == AudioDeviceInfo.TYPE_LINE_ANALOG || type == AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line Out"
            else -> "Speaker"
        }

        val deviceName = when {
            isA2dp && !btActive?.name.isNullOrBlank() -> btActive?.name
            else -> activeDevice?.productName?.toString()?.trim()?.takeIf {
                it.isNotEmpty() && !it.equals(Build.MODEL, ignoreCase = true)
            }
        }

        val sampleRates = activeDevice?.sampleRates?.toList()?.sorted() ?: emptyList()
        val encodings = activeDevice?.encodings?.toList()?.mapNotNull { formatAudioEncoding(it) }?.distinct() ?: emptyList()

        return AudioOutputRouteSnapshot(
            typeLabel = typeLabel,
            deviceName = deviceName,
            isBluetoothA2dp = isA2dp,
            isBleAudio = isBle,
            isUsb = isUsb,
            supportedSampleRatesHz = sampleRates,
            supportedEncodings = encodings
        )
    }

    fun probeOffloadSupport(
        context: Context,
        formatMime: String?,
        sampleRateHz: Int,
        channelCount: Int
    ): Triple<Boolean?, String?, String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Triple(null, "API < 29", "Offload probe unavailable")
        }
        val effectiveMime = formatMime?.takeIf { it.startsWith("audio/") && it != "audio/raw" } ?: "audio/mpeg"
        val effectiveRate = if (sampleRateHz > 0) sampleRateHz else 44100
        val effectiveChannels = if (channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val label = buildString {
            append(effectiveMime.removePrefix("audio/").uppercase(Locale.US))
            append(" ")
            append(formatSampleRate(effectiveRate))
            if (formatMime == null || formatMime == "audio/raw") append(" (probe)")
        }

        val audioEncoding = mimeToOffloadEncoding(effectiveMime)
            ?: return Triple(
                null,
                if (effectiveMime.equals("audio/flac", ignoreCase = true)) {
                    "FLAC not probeable via public API"
                } else {
                    "PCM / unsupported offload codec"
                },
                label
            )

        return try {
            val format = AudioFormat.Builder()
                .setEncoding(audioEncoding)
                .setSampleRate(effectiveRate)
                .setChannelMask(effectiveChannels)
                .build()
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val supported = AudioManager.isOffloadedPlaybackSupported(format, attrs)
            val directMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                when (AudioManager.getDirectPlaybackSupport(format, attrs)) {
                    AudioManager.DIRECT_PLAYBACK_OFFLOAD_GAPLESS_SUPPORTED -> "Offload (gapless)"
                    AudioManager.DIRECT_PLAYBACK_OFFLOAD_SUPPORTED -> "Offload"
                    AudioManager.DIRECT_PLAYBACK_BITSTREAM_SUPPORTED -> "Direct bitstream"
                    AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED -> "PCM mixer only"
                    else -> "Unknown"
                }
            } else {
                if (supported) "Offload supported" else "PCM mixer only"
            }
            Triple(supported, directMode, label)
        } catch (t: Throwable) {
            Log.d(TAG, "Offload probe failed for $label: ${t.message}")
            Triple(null, null, label)
        }
    }

    fun querySystemEffectLabels(): List<String> = try {
        val effects = AudioEffect.queryEffects().orEmpty()
        val labels = linkedSetOf<String>()
        for (desc in effects) {
            val combined = "${desc.name.orEmpty()} ${desc.implementor.orEmpty()}".lowercase(Locale.US)
            when {
                combined.contains("jamesdsp") || combined.contains("james.dsp") -> labels.add("JamesDSP")
                combined.contains("dolby") || combined.contains("dap") || combined.contains("dax") -> labels.add("Dolby Atmos")
                combined.contains("soundalive") -> labels.add("SoundAlive")
                combined.contains("viper") -> labels.add("ViPER4Android")
                combined.contains("dirac") -> labels.add("Dirac")
                combined.contains("wavelet") -> labels.add("Wavelet")
                combined.contains("adapt") && combined.contains("sound") -> labels.add("Adapt Sound")
                combined.contains("myspace") || combined.contains("spatializer") -> labels.add("Spatializer")
            }
        }
        labels.toList()
    } catch (t: Throwable) {
        Log.d(TAG, "AudioEffect.queryEffects failed: ${t.message}")
        emptyList()
    }

    fun findInstalledDspApps(context: Context): List<InstalledDspApp> {
        val pm = context.packageManager
        val result = mutableListOf<InstalledDspApp>()
        for (candidate in KNOWN_DSP_APPS) {
            val installed = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(candidate.packageName, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(candidate.packageName, 0)
                }
            }.isSuccess
            if (installed) {
                val hasLaunch = pm.getLaunchIntentForPackage(candidate.packageName) != null ||
                    pm.resolveActivity(
                        Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)
                            .setPackage(candidate.packageName),
                        0
                    ) != null
                result.add(InstalledDspApp(candidate.packageName, candidate.label, hasLaunch))
            }
        }
        return result
    }

    fun buildOpenDspIntent(context: Context, packageName: String? = null): Intent? {
        val pm = context.packageManager
        if (packageName != null) {
            pm.getLaunchIntentForPackage(packageName)?.let { return it }
            val panel = Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL).setPackage(packageName)
            if (pm.resolveActivity(panel, 0) != null) return panel
            return null
        }
        val generic = Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)
        return if (pm.resolveActivity(generic, 0) != null) generic else null
    }

    private fun selectActiveOutputDevice(
        audioManager: AudioManager,
        context: Context,
        preferUsbOutput: Boolean
    ): AudioDeviceInfo? {
        val allOutputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }
        if (preferUsbOutput) {
            allOutputs.firstOrNull { it.isUsbType() }?.let { return it }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val routed = runCatching { audioManager.getAudioDevicesForAttributes(attrs) }.getOrNull()
            routed?.firstOrNull { it.isSink }?.let { return it }
        }
        return allOutputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            ?: allOutputs.firstOrNull { it.isUsbType() }
            ?: allOutputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
            }
            ?: allOutputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: allOutputs.firstOrNull()
    }

    private fun AudioDeviceInfo.isUsbType(): Boolean =
        type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET

    private fun mimeToOffloadEncoding(mime: String): Int? = when (mime.lowercase(Locale.US)) {
        "audio/mpeg", "audio/mp3" -> AudioFormat.ENCODING_MP3
        "audio/mp4a-latm", "audio/aac" -> AudioFormat.ENCODING_AAC_LC
        "audio/opus" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) AudioFormat.ENCODING_OPUS else null
        "audio/ac3" -> AudioFormat.ENCODING_AC3
        "audio/eac3" -> AudioFormat.ENCODING_E_AC3
        "audio/eac3-joc" -> AudioFormat.ENCODING_E_AC3_JOC
        else -> null
    }

    fun formatAudioEncoding(encoding: Int): String? = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> "16-bit PCM"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit PCM"
        AudioFormat.ENCODING_PCM_32BIT -> "32-bit PCM"
        AudioFormat.ENCODING_PCM_FLOAT -> "32-bit Float"
        AudioFormat.ENCODING_MP3 -> "MP3"
        AudioFormat.ENCODING_AAC_LC -> "AAC"
        AudioFormat.ENCODING_OPUS -> "Opus"
        else -> null
    }
}
