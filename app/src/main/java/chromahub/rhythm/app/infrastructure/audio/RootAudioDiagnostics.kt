/*
 * SPDX-FileCopyrightText: 2026 Gustavo Martins
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio

import chromahub.rhythm.app.util.BtCodecCapabilityStatus
import chromahub.rhythm.app.util.BtCodecInfo
import java.util.Locale

data class RootAudioPolicySnapshot(
    val btOffloadEnabled: Boolean? = null,
    val activeProfileName: String? = null,
    val mixerFormat: String? = null,
    val mixerSampleRateHz: Int = 0,
    val mixerFlags: String? = null
)

data class RootJamesDspSnapshot(
    val profileKey: String = "bluetooth",
    val installed: Boolean = false,
    val enabled: Boolean? = null,
    val postGainDb: Double? = null,
    val limiterThresholdDb: Double? = null,
    val limiterReleaseMs: Double? = null,
    val graphicEqActive: Boolean = false,
    val toneEqActive: Boolean = false,
    val tubeDrive: Double? = null,
    val stereoWideMode: Int? = null,
    val convolverActive: Boolean = false,
    val ddcActive: Boolean = false,
    val engineLoadedInFlinger: Boolean = false
)

data class RootSoundAliveSnapshot(
    val present: Boolean = false,
    val rawFlags: Map<String, String> = emptyMap(),
    val k2hdEnabled: Boolean? = null
)

data class RootAudioSnapshot(
    val attempted: Boolean = false,
    val available: Boolean = false,
    val error: String? = null,
    val btCodec: BtCodecInfo? = null,
    val policy: RootAudioPolicySnapshot = RootAudioPolicySnapshot(),
    val dolbyEnabled: Boolean? = null,
    val dolbyProfile: Int? = null,
    val absVolSupported: Boolean? = null,
    val jamesDsp: RootJamesDspSnapshot = RootJamesDspSnapshot(),
    val soundAlive: RootSoundAliveSnapshot = RootSoundAliveSnapshot(),
    val collectedAtMs: Long = 0L
)

/**
 * Single batched read-only root diagnostic collector + pure parsers for Android audio
 * surfaces hidden from non-root apps (BT codec status, AudioPolicy offload flags,
 * Dolby Atmos live state, JamesDSP prefs, and Samsung SoundAlive flags).
 */
object RootAudioDiagnostics {
    private const val MARK_BT = "===RHYTHM_BT==="
    private const val MARK_POLICY = "===RHYTHM_POLICY==="
    private const val MARK_FLINGER = "===RHYTHM_FLINGER==="
    private const val MARK_JDSP_BT = "===RHYTHM_JDSP_BT==="
    private const val MARK_JDSP_HS = "===RHYTHM_JDSP_HS==="
    private const val MARK_JDSP_SPK = "===RHYTHM_JDSP_SPK==="
    private const val MARK_SA = "===RHYTHM_SA==="
    private const val MARK_SYS = "===RHYTHM_SYS==="

    private const val READ_SCRIPT =
        "echo $MARK_BT; dumpsys bluetooth_manager 2>/dev/null | grep -A 16 'mCodecConfig:' | head -n 32; " +
            "echo $MARK_POLICY; dumpsys media.audio_policy 2>/dev/null | grep -E 'BtOffloadEnabled:'; " +
            "dumpsys media.audio_policy 2>/dev/null | grep -A 3 'IOProfile name:' | head -n 48; " +
            "echo $MARK_FLINGER; dumpsys media.audio_flinger 2>/dev/null | grep -E 'mDsEnable=|mDsProfile=|mSupportAbsVol=|mBtTypeHeadset=|JamesDSP v'; " +
            "echo $MARK_JDSP_BT; cat /data/data/james.dsp/shared_prefs/james.dsp.bluetooth.xml 2>/dev/null; " +
            "echo $MARK_JDSP_HS; cat /data/data/james.dsp/shared_prefs/james.dsp.headset.xml 2>/dev/null; " +
            "echo $MARK_JDSP_SPK; cat /data/data/james.dsp/shared_prefs/james.dsp.speaker.xml 2>/dev/null; " +
            "echo $MARK_SA; cat /data/data/com.sec.android.app.soundalive/shared_prefs/SoundAlive_Settings_Status.xml 2>/dev/null; " +
            "echo $MARK_SYS; echo k2hd=\$(settings get system k2hd_effect 2>/dev/null)"

    fun collect(
        route: AudioOutputRouteSnapshot,
        existingDeviceName: String? = null
    ): RootAudioSnapshot {
        val now = System.currentTimeMillis()
        val result = RootShell.runAllowlisted(READ_SCRIPT)
        if (!result.granted) {
            return RootAudioSnapshot(
                attempted = true,
                available = false,
                error = result.error ?: "Root unavailable or denied",
                collectedAtMs = now
            )
        }
        val activeJamesProfile = when {
            route.isBluetoothA2dp || route.isBleAudio -> "bluetooth"
            route.isUsb || route.typeLabel.contains("Wired", ignoreCase = true) -> "headset"
            else -> "speaker"
        }
        return parseRootAudioDump(
            dump = result.stdout,
            activeJamesProfile = activeJamesProfile,
            deviceName = existingDeviceName ?: route.deviceName,
            collectedAtMs = now
        )
    }

    fun parseRootAudioDump(
        dump: String,
        activeJamesProfile: String = "bluetooth",
        deviceName: String? = null,
        collectedAtMs: Long = 0L
    ): RootAudioSnapshot {
        val sections = splitSections(dump)
        val btCodec = parseBluetoothCodecBlock(sections[MARK_BT].orEmpty(), deviceName)
        val policy = parseAudioPolicyBlock(sections[MARK_POLICY].orEmpty())
        val flinger = parseAudioFlingerBlock(sections[MARK_FLINGER].orEmpty())
        val jdspXml = when (activeJamesProfile) {
            "headset" -> sections[MARK_JDSP_HS].orEmpty()
            "speaker" -> sections[MARK_JDSP_SPK].orEmpty()
            else -> sections[MARK_JDSP_BT].orEmpty()
        }
        val jamesDsp = parseJamesDspXml(
            xml = jdspXml,
            profileKey = activeJamesProfile,
            engineLoadedInFlinger = flinger.jamesDspLoaded
        )
        val k2hdRaw = Regex("""k2hd=(\d+)""")
            .find(sections[MARK_SYS].orEmpty())
            ?.groupValues?.get(1)?.toIntOrNull()
        val soundAlive = parseSoundAliveXml(sections[MARK_SA].orEmpty(), k2hdRaw)

        return RootAudioSnapshot(
            attempted = true,
            available = true,
            error = null,
            btCodec = btCodec,
            policy = policy,
            dolbyEnabled = flinger.dolbyEnabled,
            dolbyProfile = flinger.dolbyProfile,
            absVolSupported = flinger.absVolSupported,
            jamesDsp = jamesDsp,
            soundAlive = soundAlive,
            collectedAtMs = collectedAtMs
        )
    }

    internal data class FlingerParsed(
        val dolbyEnabled: Boolean? = null,
        val dolbyProfile: Int? = null,
        val absVolSupported: Boolean? = null,
        val jamesDspLoaded: Boolean = false
    )

    internal fun parseBluetoothCodecBlock(block: String, deviceName: String? = null): BtCodecInfo? {
        if (block.isBlank()) return null
        val configMatch = Regex("""mCodecConfig:\s*\{([^}]+)\}""").find(block) ?: return null
        val configMap = parseBraceMap(configMatch.groupValues[1])
        val codecRaw = configMap["codecName"]?.takeIf { it.isNotBlank() } ?: return null
        val codec = BtCodecInfo.normalizeCodecName(codecRaw)

        val sampleRateHz = configMap["mSampleRate"]?.let {
            Regex("""\((\d+)\)""").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val bitsPerSample = configMap["mBitsPerSample"]?.let {
            Regex("""\((\d+)\)""").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val channelConfig = configMap["mChannelMode"]?.uppercase(Locale.ROOT)?.let { mode ->
            when {
                mode.contains("STEREO") -> 12 // AudioFormat.CHANNEL_OUT_STEREO
                mode.contains("MONO") -> 4 // AudioFormat.CHANNEL_OUT_MONO
                else -> null
            }
        }
        val spec1 = configMap["mCodecSpecific1"]?.toLongOrNull()
        val quality = if (codec.equals("LDAC", ignoreCase = true) && spec1 != null) {
            BtCodecInfo.formatLdacQuality(spec1, sampleRateHz)
        } else null

        val selectable = mutableListOf<String>()
        val selStart = block.indexOf("mCodecsSelectableCapabilities:")
        if (selStart >= 0) {
            val tail = block.substring(selStart + "mCodecsSelectableCapabilities:".length)
            for (rawLine in tail.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("{")) {
                    parseBraceMap(trimmed.removePrefix("{").substringBefore("}"))["codecName"]
                        ?.takeIf { it.isNotBlank() }
                        ?.let(selectable::add)
                } else if (trimmed.contains("codecName:")) {
                    Regex("""codecName:([^,}\]]+)""").findAll(trimmed).forEach { m ->
                        selectable.add(m.groupValues[1].trim())
                    }
                } else if (!trimmed.startsWith("[")) {
                    break
                }
            }
        }

        return BtCodecInfo(
            codec = codec,
            sampleRateHz = sampleRateHz,
            channelConfig = channelConfig,
            bitsPerSample = bitsPerSample,
            quality = quality,
            selectableCodecs = BtCodecInfo.distinctOrderedCodecNames(selectable),
            codecSpecific1 = spec1?.takeIf { it != 0L },
            capabilityStatus = BtCodecCapabilityStatus.AVAILABLE,
            deviceName = deviceName
        )
    }

    internal fun parseAudioPolicyBlock(block: String): RootAudioPolicySnapshot {
        if (block.isBlank()) return RootAudioPolicySnapshot()
        val btOffload = Regex("""BtOffloadEnabled:\s*(\d+)""")
            .find(block)?.groupValues?.get(1)?.let { it != "0" }

        data class ProfileEntry(
            val name: String,
            val flags: String?,
            val format: String?,
            val sampleRateHz: Int,
            val activeCount: Int
        )

        val entries = mutableListOf<ProfileEntry>()
        val headerRegex = Regex("""IOProfile name:([^;]+);.*?\((AUDIO_OUTPUT_FLAG_[^)]+)\)""")
        val fmtRegex = Regex("""(AUDIO_FORMAT_[A-Z0-9_]+);\s*(\d+);""")
        val activeRegex = Regex("""Global active count:\s*(\d+)""")

        val lines = block.lines()
        var i = 0
        while (i < lines.size) {
            val h = headerRegex.find(lines[i])
            if (h != null) {
                val name = h.groupValues[1].trim()
                val flags = h.groupValues[2].trim()
                var format: String? = null
                var rate = 0
                var active = 0
                for (j in (i + 1)..minOf(i + 4, lines.lastIndex)) {
                    val f = fmtRegex.find(lines[j])
                    if (f != null && format == null) {
                        format = simplifyAudioFormat(f.groupValues[1])
                        rate = f.groupValues[2].toIntOrNull() ?: 0
                    }
                    activeRegex.find(lines[j])?.let { active = it.groupValues[1].toIntOrNull() ?: 0 }
                }
                entries.add(ProfileEntry(name, flags, format, rate, active))
            }
            i++
        }

        val chosen = entries.firstOrNull { it.activeCount > 0 }
            ?: entries.firstOrNull { it.name.contains("a2dp", ignoreCase = true) }
            ?: entries.firstOrNull()

        return RootAudioPolicySnapshot(
            btOffloadEnabled = btOffload,
            activeProfileName = chosen?.name,
            mixerFormat = chosen?.format,
            mixerSampleRateHz = chosen?.sampleRateHz ?: 0,
            mixerFlags = chosen?.flags
        )
    }

    internal fun parseAudioFlingerBlock(block: String): FlingerParsed {
        if (block.isBlank()) return FlingerParsed()
        val dolbyEnabled = Regex("""mDsEnable=(\d+)""").find(block)?.groupValues?.get(1)?.let { it != "0" }
        val dolbyProfile = Regex("""mDsProfile=(-?\d+)""").find(block)?.groupValues?.get(1)?.toIntOrNull()
        val absVol = Regex("""mSupportAbsVol=(\d+)""").find(block)?.groupValues?.get(1)?.let { it != "0" }
        val jdspLoaded = block.contains("JamesDSP v", ignoreCase = true)
        return FlingerParsed(
            dolbyEnabled = dolbyEnabled,
            dolbyProfile = dolbyProfile,
            absVolSupported = absVol,
            jamesDspLoaded = jdspLoaded
        )
    }

    internal fun parseJamesDspXml(
        xml: String,
        profileKey: String,
        engineLoadedInFlinger: Boolean = false
    ): RootJamesDspSnapshot {
        if (xml.isBlank() || !xml.contains("<map")) {
            return RootJamesDspSnapshot(profileKey = profileKey, installed = false, engineLoadedInFlinger = engineLoadedInFlinger)
        }
        val bools = extractXmlValues(xml, "boolean")
        val strings = extractXmlValues(xml, "string")

        val enabled = bools["dsp.masterswitch.enable"]?.toBooleanStrictOrNull() ?: false
        val postGain = strings["dsp.masterswitch.postgain"]?.toDoubleOrNull()
        val limThresh = strings["dsp.masterswitch.limthreshold"]?.toDoubleOrNull()
        val limRel = strings["dsp.masterswitch.limrelease"]?.toDoubleOrNull()
        val graphicEq = bools["dsp.streq.enable"]?.toBooleanStrictOrNull() ?: false
        val toneEq = bools["dsp.tone.enable"]?.toBooleanStrictOrNull() ?: false
        val tubeActive = bools["dsp.analogmodelling.enable"]?.toBooleanStrictOrNull() == true
        val tubeDrive = if (tubeActive) strings["dsp.analogmodelling.tubedrive"]?.toDoubleOrNull() else null
        val wideActive = bools["dsp.stereowide.enable"]?.toBooleanStrictOrNull() == true
        val wideMode = if (wideActive) strings["dsp.stereowide.mode"]?.toIntOrNull() else null
        val convolverActive = bools["dsp.convolver.enable"]?.toBooleanStrictOrNull() == true &&
            !strings["dsp.convolver.files"].isNullOrBlank()
        val ddcActive = bools["dsp.ddc.enable"]?.toBooleanStrictOrNull() == true &&
            !strings["dsp.ddc.files"].isNullOrBlank()

        return RootJamesDspSnapshot(
            profileKey = profileKey,
            installed = true,
            enabled = enabled,
            postGainDb = postGain,
            limiterThresholdDb = limThresh,
            limiterReleaseMs = limRel,
            graphicEqActive = graphicEq,
            toneEqActive = toneEq,
            tubeDrive = tubeDrive,
            stereoWideMode = wideMode,
            convolverActive = convolverActive,
            ddcActive = ddcActive,
            engineLoadedInFlinger = engineLoadedInFlinger
        )
    }

    internal fun parseSoundAliveXml(xml: String, k2hdRaw: Int? = null): RootSoundAliveSnapshot {
        if (xml.isBlank() || !xml.contains("<map")) {
            return RootSoundAliveSnapshot(present = false, k2hdEnabled = k2hdRaw?.let { it != 0 })
        }
        val flags = linkedMapOf<String, String>()
        flags.putAll(extractXmlValues(xml, "boolean"))
        flags.putAll(extractXmlValues(xml, "int"))
        return RootSoundAliveSnapshot(
            present = true,
            rawFlags = flags,
            k2hdEnabled = k2hdRaw?.let { it != 0 }
        )
    }

    fun formatDolbyProfile(profile: Int?): String = when (profile) {
        0 -> "Dynamic"
        1 -> "Movie"
        2 -> "Music"
        3 -> "Voice"
        4 -> "Auto"
        5 -> "Off/Game"
        null -> "Unknown"
        else -> "Profile $profile"
    }

    fun formatDiagnosticReport(
        snapshot: AudioOutputStatusSnapshot,
        verdict: AudioOutputVerdict
    ): String = buildString {
        appendLine("Rhythm Audio Status")
        appendLine("Status: ${verdict.healthLabel} | ${verdict.summaryHeader}")
        appendLine("Detail: ${verdict.summaryDetail}")
        verdict.btCodecLine?.let { appendLine("BT Codec: $it") }
        verdict.btCapabilitiesLine?.let { appendLine("BT Caps: $it") }
        appendLine("Offload: ${verdict.offloadTitle} — ${verdict.offloadDetail}")
        val t = snapshot.track
        appendLine(
            "Source: ${t.formatMime ?: "idle"} ${formatSampleRate(t.sampleRateHz)} ${t.channelCount}ch -> " +
                if (t.isActualOffload) "Offload" else (t.outputEncodingLabel ?: "PCM")
        )
        verdict.clippingLine?.let { appendLine("Level: $it") }
        appendLine(verdict.rhythmDspSummary)
        appendLine(verdict.externalDspSummary)
        val r = snapshot.rootStatus
        if (r.available) {
            appendLine("Root Policy: BtOffload=${r.policy.btOffloadEnabled}, profile=${r.policy.activeProfileName}, mixer=${r.policy.mixerFormat} ${formatSampleRate(r.policy.mixerSampleRateHz)}")
            appendLine("Root Dolby: enabled=${r.dolbyEnabled}, profile=${formatDolbyProfile(r.dolbyProfile)} (${r.dolbyProfile}), absVol=${r.absVolSupported}")
            if (r.jamesDsp.installed) {
                appendLine(
                    "Root JamesDSP (${r.jamesDsp.profileKey}): enabled=${r.jamesDsp.enabled}, postgain=${r.jamesDsp.postGainDb}, " +
                        "limiter=${r.jamesDsp.limiterThresholdDb}, graphicEq=${r.jamesDsp.graphicEqActive}, toneEq=${r.jamesDsp.toneEqActive}"
                )
            }
            if (r.soundAlive.present) {
                appendLine("Root SoundAlive: k2hd=${r.soundAlive.k2hdEnabled}, flags=${r.soundAlive.rawFlags}")
            }
        } else if (r.attempted) {
            appendLine("Root: unavailable (${r.error ?: "denied"})")
        }
        if (verdict.warnings.isNotEmpty()) {
            appendLine("Warnings:")
            verdict.warnings.forEach { appendLine("- $it") }
        }
    }.trim()

    private fun splitSections(dump: String): Map<String, String> {
        val markers = setOf(
            MARK_BT, MARK_POLICY, MARK_FLINGER, MARK_JDSP_BT, MARK_JDSP_HS, MARK_JDSP_SPK, MARK_SA, MARK_SYS
        )
        val map = mutableMapOf<String, StringBuilder>()
        var current: StringBuilder? = null
        for (line in dump.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed in markers) {
                current = map.getOrPut(trimmed) { StringBuilder() }
            } else {
                current?.appendLine(line)
            }
        }
        return map.mapValues { it.value.toString() }
    }

    private fun parseBraceMap(inner: String): Map<String, String> =
        inner.split(',')
            .mapNotNull { entry ->
                val idx = entry.indexOf(':')
                if (idx <= 0) null else entry.substring(0, idx).trim() to entry.substring(idx + 1).trim()
            }
            .toMap()

    private fun extractXmlValues(xml: String, tag: String): Map<String, String> {
        val regex = if (tag == "string") {
            Regex("""<string\s+name="([^"]+)"[^>]*>([^<]*)</string>""")
        } else {
            Regex("""<$tag\s+name="([^"]+)"\s+value="([^"]*)"\s*/>""")
        }
        return regex.findAll(xml).associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun simplifyAudioFormat(raw: String): String = when (raw) {
        "AUDIO_FORMAT_PCM_16_BIT" -> "16-bit PCM"
        "AUDIO_FORMAT_PCM_8_24_BIT", "AUDIO_FORMAT_PCM_24_BIT_PACKED" -> "24-bit PCM"
        "AUDIO_FORMAT_PCM_32_BIT" -> "32-bit PCM"
        "AUDIO_FORMAT_PCM_FLOAT" -> "32-bit Float"
        else -> raw.removePrefix("AUDIO_FORMAT_")
    }
}
