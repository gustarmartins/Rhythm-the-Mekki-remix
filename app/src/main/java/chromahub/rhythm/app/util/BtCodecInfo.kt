/*
 * Copyright (C) 2025 nift4 (Gramophone)
 * Modified for Rhythm by Anjishnu Nandi (cromaguy)
 *
 * SPDX-FileCopyrightText: 2025 nift4 <https://github.com/FoedusProgramme/Gramophone>
 * SPDX-FileCopyrightText: 2025-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Parcelable
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import android.util.Log
import kotlinx.parcelize.Parcelize

enum class BtCodecCapabilityStatus {
    UNKNOWN,
    AVAILABLE,
    PERMISSION_MISSING,
    PRIVILEGED_DENIED,
    NO_ACTIVE_DEVICE,
    NO_A2DP_PROFILE,
    UNAVAILABLE
}

@Parcelize
data class BtCodecInfo(
    val codec: String?,
    val sampleRateHz: Int?,
    val channelConfig: Int?,
    val bitsPerSample: Int?,
    val quality: String?,
    val selectableCodecs: List<String> = emptyList(),
    val localCodecs: List<String> = emptyList(),
    val codecSpecific1: Long? = null,
    val capabilityStatus: BtCodecCapabilityStatus = BtCodecCapabilityStatus.UNKNOWN,
    val deviceName: String? = null
) : Parcelable {
    companion object {
        private const val TAG = "BtCodecInfo"

        fun unavailable(
            status: BtCodecCapabilityStatus,
            deviceName: String? = null
        ): BtCodecInfo = BtCodecInfo(
            codec = null,
            sampleRateHz = null,
            channelConfig = null,
            bitsPerSample = null,
            quality = null,
            capabilityStatus = status,
            deviceName = deviceName
        )

        fun formatLdacQuality(codecSpecific1: Long, sampleRateHz: Int?): String = when {
            codecSpecific1 == 1003L || codecSpecific1 == 0L -> "Auto"
            codecSpecific1 == 1002L && ((sampleRateHz ?: 1) % 48000) == 0 -> "330kbps"
            codecSpecific1 == 1001L && ((sampleRateHz ?: 1) % 48000) == 0 -> "660kbps"
            codecSpecific1 == 1000L && ((sampleRateHz ?: 1) % 48000) == 0 -> "990kbps"
            codecSpecific1 == 1002L && ((sampleRateHz ?: 1) % 44100) == 0 -> "303kbps"
            codecSpecific1 == 1001L && ((sampleRateHz ?: 1) % 44100) == 0 -> "606kbps"
            codecSpecific1 == 1000L && ((sampleRateHz ?: 1) % 44100) == 0 -> "909kbps"
            else -> "Mode $codecSpecific1"
        }

        fun normalizeCodecName(raw: String): String {
            val trimmed = raw.trim()
            return when (trimmed.uppercase(java.util.Locale.ROOT)) {
                "SBC" -> "SBC"
                "AAC" -> "AAC"
                "LDAC" -> "LDAC"
                "LC3" -> "LC3"
                "OPUS" -> "OPUS"
                "SSC" -> "SSC"
                "APTX" -> "aptX"
                "APTX HD", "APTX_HD", "APTXHD" -> "aptX HD"
                "APTX ADAPTIVE", "APTX_ADAPTIVE", "APTXADAPTIVE" -> "aptX Adaptive"
                "LHDCV2", "LHDC V2" -> "LHDC V2"
                "LHDCV3", "LHDC V3" -> "LHDC V3"
                "LHDCV5", "LHDC V5" -> "LHDC V5"
                else -> trimmed
            }
        }

        fun distinctOrderedCodecNames(names: Iterable<String>): List<String> {
            val priority = listOf("LDAC", "LHDC V5", "LHDC V3", "LHDC V2", "aptX Adaptive", "aptX HD", "aptX", "SSC", "OPUS", "LC3", "AAC", "SBC")
            return names
                .map { normalizeCodecName(it) }
                .filter {
                    it.isNotEmpty() &&
                        !it.equals("INVALID CODEC", ignoreCase = true) &&
                        !it.uppercase(java.util.Locale.ROOT).startsWith("UNKNOWN CODEC")
                }
                .distinctBy { it.lowercase(java.util.Locale.ROOT) }
                .sortedWith(compareBy<String> { name ->
                    val idx = priority.indexOfFirst { it.equals(name, ignoreCase = true) }
                    if (idx >= 0) idx else priority.size
                }.thenBy(String.CASE_INSENSITIVE_ORDER) { it })
        }

        fun fromCodecStatus(
            codecStatus: BluetoothCodecStatus?,
            deviceName: String? = null
        ): BtCodecInfo? {
            if (codecStatus == null) return null
            val active = fromCodecConfig(codecStatus.codecConfig)
            val selectable = extractCodecNames(
                runCatching { codecStatus.codecsSelectableCapabilities }.getOrNull()
            )
            val local = extractCodecNames(
                runCatching { codecStatus.codecsLocalCapabilities }.getOrNull()
            )
            if (active == null && selectable.isEmpty() && local.isEmpty()) return null
            return (active ?: unavailable(BtCodecCapabilityStatus.AVAILABLE, deviceName)).copy(
                selectableCodecs = selectable,
                localCodecs = local,
                capabilityStatus = BtCodecCapabilityStatus.AVAILABLE,
                deviceName = deviceName ?: active?.deviceName
            )
        }

        private fun extractCodecNames(configs: List<BluetoothCodecConfig>?): List<String> {
            if (configs.isNullOrEmpty()) return emptyList()
            return distinctOrderedCodecNames(configs.mapNotNull { resolveCodecName(it) })
        }

        private fun resolveCodecName(codecConfig: BluetoothCodecConfig): String? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                codecConfig.extendedCodecType?.codecName?.let { normalizeCodecName(it) }
            } else {
                val ct = @Suppress("deprecation") @SuppressLint("NewApi") codecConfig.codecType
                val name = getCodecNameReflection(codecConfig)?.trim() ?: when (ct) {
                    @Suppress("deprecation") BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC -> "SBC"
                    @Suppress("deprecation") BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC -> "AAC"
                    @Suppress("deprecation") BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX -> "aptX"
                    @Suppress("deprecation") BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX_HD -> "aptX HD"
                    @Suppress("deprecation") BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC -> "LDAC"
                    @Suppress("deprecation") BluetoothCodecConfig.SOURCE_CODEC_TYPE_LC3 -> "LC3"
                    @Suppress("deprecation") BluetoothCodecConfig.SOURCE_CODEC_TYPE_OPUS -> "OPUS"
                    @Suppress("deprecation") BluetoothCodecConfig.SOURCE_CODEC_TYPE_INVALID -> "INVALID CODEC"
                    else -> "UNKNOWN CODEC($ct)"
                }
                normalizeCodecName(name)
            }
        } catch (_: Throwable) {
            null
        }

        fun fromCodecConfig(codecConfig: BluetoothCodecConfig?): BtCodecInfo? {
            if (codecConfig == null) return null
            try {
                val codec = resolveCodecName(codecConfig)
                val sr = when ((@SuppressLint("NewApi") codecConfig.sampleRate)) {
                    BluetoothCodecConfig.SAMPLE_RATE_44100 -> 44100
                    BluetoothCodecConfig.SAMPLE_RATE_48000 -> 48000
                    BluetoothCodecConfig.SAMPLE_RATE_88200 -> 88200
                    BluetoothCodecConfig.SAMPLE_RATE_96000 -> 96000
                    BluetoothCodecConfig.SAMPLE_RATE_176400 -> 176400
                    BluetoothCodecConfig.SAMPLE_RATE_192000 -> 192000
                    else -> {
                        Log.e(
                            TAG, "unknown sample rate flag " +
                                    (@SuppressLint("NewApi") codecConfig.sampleRate)
                        ); null
                    }
                }
                val spec1 = runCatching { @SuppressLint("NewApi") codecConfig.codecSpecific1 }.getOrNull()
                val quality = if (codec == "LDAC" && spec1 != null) {
                    formatLdacQuality(spec1, sr)
                } else {
                    null
                }
                return BtCodecInfo(
                    codec = codec,
                    sampleRateHz = sr,
                    channelConfig = when ((@SuppressLint("NewApi") codecConfig.channelMode)) {
                        BluetoothCodecConfig.CHANNEL_MODE_NONE -> AudioFormat.CHANNEL_INVALID
                        BluetoothCodecConfig.CHANNEL_MODE_MONO -> AudioFormat.CHANNEL_OUT_MONO
                        BluetoothCodecConfig.CHANNEL_MODE_STEREO -> AudioFormat.CHANNEL_OUT_STEREO
                        else -> {
                            Log.e(
                                TAG, "unknown channel mode flag " +
                                        (@SuppressLint("NewApi") codecConfig.channelMode)
                            ); null
                        }
                    },
                    bitsPerSample = when ((@SuppressLint("NewApi") codecConfig.bitsPerSample)) {
                        BluetoothCodecConfig.BITS_PER_SAMPLE_16 -> 16
                        BluetoothCodecConfig.BITS_PER_SAMPLE_24 -> 24
                        BluetoothCodecConfig.BITS_PER_SAMPLE_32 -> 32
                        else -> {
                            Log.e(
                                TAG, "unknown bit per sample flag " +
                                        (@SuppressLint("NewApi") codecConfig.bitsPerSample)
                            ); null
                        }
                    },
                    quality = quality,
                    codecSpecific1 = spec1?.takeIf { it != 0L },
                    capabilityStatus = BtCodecCapabilityStatus.AVAILABLE
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Failed fromCodecConfig", t)
                return null
            }
        }

        private fun getCodecNameReflection(codecConfig: BluetoothCodecConfig): String? {
            return try {
                @SuppressLint("NewApi")
                BluetoothCodecConfig::class.java.getMethod("getCodecName")
                    .invoke(codecConfig) as String
            } catch (_: Throwable) {
                try {
                    @SuppressLint("NewApi")
                    BluetoothCodecConfig::class.java.getMethod("getCodecName", Int::class.java)
                        .invoke(
                            null,
                            @Suppress("deprecation") codecConfig.codecType
                        ) as String
                } catch (t: Throwable) {
                    Log.d(TAG, "reflection failed: ${t.message}")
                    return null
                }
            }.takeIf { !it.startsWith("UNKNOWN CODEC") }
        }

        fun getCodec(context: Context, callback: (BtCodecInfo?) -> Unit): Proxy? {
            val adapter =
                ContextCompat.getSystemService(context, BluetoothManager::class.java)?.adapter
                    ?: run {
                        callback(unavailable(BtCodecCapabilityStatus.NO_A2DP_PROFILE))
                        return null
                    }
            val sl = Proxy(adapter, callback, context)
            if (!adapter.getProfileProxy(context, sl, BluetoothProfile.A2DP)) {
                Log.e(TAG, "getProfileProxy error")
                callback(unavailable(BtCodecCapabilityStatus.NO_A2DP_PROFILE))
                return null
            }
            return sl
        }

        class Proxy(
            val adapter: BluetoothAdapter, private val callback: (BtCodecInfo?) -> Unit,
            private val context: Context
        ) : BluetoothProfile.ServiceListener {
            var a2dp: BluetoothA2dp? = null

            fun refresh() {
                val proxy = a2dp ?: return
                queryActiveDevice(proxy)
            }

            fun close() {
                a2dp?.let { runCatching { adapter.closeProfileProxy(BluetoothProfile.A2DP, it) } }
                a2dp = null
            }

            private fun queryActiveDevice(proxy: BluetoothA2dp) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.BLUETOOTH_CONNECT
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Log.w(TAG, "missing bluetooth permission")
                    callback(unavailable(BtCodecCapabilityStatus.PERMISSION_MISSING))
                    return
                }
                val cd = runCatching { proxy.connectedDevices }.getOrDefault(emptyList())
                val device = if (cd.size <= 1) cd.firstOrNull() else try {
                    BluetoothA2dp::class.java.getMethod("getActiveDevice")
                        .invoke(proxy) as BluetoothDevice?
                } catch (t: Throwable) {
                    val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                    if (cause is SecurityException) {
                        Log.d(TAG, "getActiveDevice not permitted by system: ${cause.message}")
                        callback(unavailable(BtCodecCapabilityStatus.PRIVILEGED_DENIED))
                    } else {
                        Log.w(TAG, "getActiveDevice failed: ${cause.message}")
                        callback(unavailable(BtCodecCapabilityStatus.UNAVAILABLE))
                    }
                    return
                }
                if (device == null) {
                    callback(unavailable(BtCodecCapabilityStatus.NO_ACTIVE_DEVICE))
                    return
                }
                val deviceName = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
                @SuppressLint("NewApi")
                val codecStatus = try {
                    BluetoothA2dp::class.java.getMethod(
                        "getCodecStatus",
                        BluetoothDevice::class.java
                    )
                        .invoke(proxy, device) as BluetoothCodecStatus?
                } catch (t: Throwable) {
                    val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                    if (cause is SecurityException) {
                        Log.d(
                            TAG,
                            "getCodecStatus not permitted by system (requires CDM association or privileged permission): ${cause.message}"
                        )
                        callback(unavailable(BtCodecCapabilityStatus.PRIVILEGED_DENIED, deviceName))
                    } else if (cause is NoSuchMethodException) {
                        Log.d(TAG, "getCodecStatus method not found on this device")
                        callback(unavailable(BtCodecCapabilityStatus.UNAVAILABLE, deviceName))
                    } else {
                        Log.w(TAG, "getCodecStatus failed: ${cause.message}")
                        callback(unavailable(BtCodecCapabilityStatus.UNAVAILABLE, deviceName))
                    }
                    return
                }
                callback(
                    fromCodecStatus(codecStatus, deviceName)
                        ?: unavailable(BtCodecCapabilityStatus.UNAVAILABLE, deviceName)
                )
            }

            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile != BluetoothProfile.A2DP) {
                    Log.e(TAG, "wrong profile $profile connected")
                    return
                }
                a2dp = proxy as BluetoothA2dp
                queryActiveDevice(a2dp!!)
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile != BluetoothProfile.A2DP) {
                    Log.e(TAG, "wrong profile $profile disconnected")
                    return
                }
                a2dp = null
            }
        }
    }
}
