package com.sonicforge.app.daemon

/**
 * 纯 Kotlin 的输出路由与通话/录音避让解析器。
 *
 * 独立出来以便在 JVM 上直接做单元测试，不依赖 Android UI 类。
 * 判定顺序：AudioSystem 策略路由 → dumpsys audio (STREAM_MUSIC) → dumpsys media.audio_flinger。
 */
internal object RouteParser {

    internal data class FlingerOutputThread(
        val active: Boolean,
        val tokens: List<String>,
    )

    internal data class RouteDecision(
        /** 只有内置扬声器/听筒且不在通话/录音时才是 true。 */
        val speakerOnly: Boolean,
        /** 给人看的名字：「扬声器」「蓝牙耳机」「蓝牙音箱」「通话中」「录音中」等。 */
        val label: String,
        /** 是否真的读到了系统数据（读不到时保守放行）。 */
        val detected: Boolean,
        /** 暂停原因：NONE / HEADSET / CALL / RECORDING。 */
        val pauseReason: String = "NONE",
        /** 判定来源，用于诊断日志定位。 */
        val source: String = "NONE",
        /** 命中的原始设备令牌列表（逗号分隔）。 */
        val rawDevices: String = "",
    )

    private const val OUT_PREFIX = "AUDIO_DEVICE_OUT_"

    private val BuiltinTokens = setOf(
        "SPEAKER",
        "SPEAKER_SAFE",
        "EARPIECE",
    )

    private val IgnoredTokens = setOf(
        "",
        "NONE",
        "AUDIO_DEVICE_NONE",
        "DEFAULT",
        "NULL",
        "STUB",
        "UNKNOWN",
        "TELEPHONY_TX",
        "REMOTE_SUBMIX",
        "FM",
        "FM_TUNER",
        "FM_TRANSMITTER",
        "ECHO_CANCELLER",
    )

    /** AOSP system/audio-base.h 标准 AUDIO_DEVICE_OUT_* 内部类型码。 */
    private val InternalTypeMap = linkedMapOf(
        0x1 to "EARPIECE",
        0x2 to "SPEAKER",
        0x4 to "WIRED_HEADSET",
        0x8 to "WIRED_HEADPHONE",
        0x10 to "BLUETOOTH_SCO",
        0x20 to "BLUETOOTH_SCO_HEADSET",
        0x40 to "BLUETOOTH_SCO_CARKIT",
        0x80 to "BLUETOOTH_A2DP",
        0x100 to "BLUETOOTH_A2DP_HEADPHONES",
        0x200 to "BLUETOOTH_A2DP_SPEAKER",
        0x400 to "HDMI",
        0x800 to "ANLG_DOCK_HEADSET",
        0x1000 to "DGTL_DOCK_HEADSET",
        0x2000 to "USB_ACCESSORY",
        0x4000 to "USB_DEVICE",
        0x8000 to "REMOTE_SUBMIX",
        0x10000 to "TELEPHONY_TX",
        0x20000 to "LINE",
        0x40000 to "HDMI_ARC",
        0x40001 to "HDMI_EARC",
        0x80000 to "SPDIF",
        0x100000 to "FM",
        0x200000 to "AUX_LINE",
        0x400000 to "SPEAKER_SAFE",
        0x800000 to "IP",
        0x1000000 to "BUS",
        0x2000000 to "PROXY",
        0x4000000 to "USB_HEADSET",
        0x8000000 to "HEARING_AID",
        0x10000000 to "ECHO_CANCELLER",
        0x20000000 to "BLE_HEADSET",
        0x20000001 to "BLE_SPEAKER",
        0x20000002 to "BLE_BROADCAST",
        0x40000000 to "DEFAULT",
    )

    private val SingleBitInternalTypes = InternalTypeMap.entries.filter { (code, _) ->
        code > 0 && (code and (code - 1)) == 0
    }

    private val audioDeviceOutRegex = Regex("""AUDIO_DEVICE_OUT_[A-Z0-9_]+""", RegexOption.IGNORE_CASE)
    private val bracketBlockRegex = Regex("""\[[^\]]*]""")
    private val parenCodeRegex = Regex("""\(\s*(?:0x)?[0-9a-fA-F]+\s*\)""", RegexOption.IGNORE_CASE)
    private val tokenSplitRegex = Regex("""[\s,|;]+""")
    private val pureHexOrNumRegex = Regex("""^(?:0X[0-9A-F]+|\d+)$""")
    private val hexLiteralRegex = Regex("""0x([0-9a-fA-F]+)""", RegexOption.IGNORE_CASE)

    private val streamMusicHeader = Regex("""(?m)^-\s*STREAM_MUSIC\s*:""")
    private val nextStreamOrTopLevel = Regex("""(?m)^(?:-\s*STREAM_|\S)""")
    private val devicesLine = Regex("""(?im)^\s*Devices:\s*(.+)$""")

    private val threadHeader = Regex(
        """(?im)^(?:Output|Input|Direct output|Offload|Mmap(?:\s+playback|\s+capture)?|Duplicating|Spatializer)\s+thread\b""",
    )
    private val flingerOutputDeviceLine = Regex("""(?im)^\s*Output devices?:\s*(.+)$""")
    private val inputThreadHeader = Regex("""(?im)^Input\s+thread\b""")
    private val activeTrackCount = Regex("""Tracks of which\s+(\d+)\s+are active""")
    private val standbyNo = Regex("""Standby:\s*no\b""", RegexOption.IGNORE_CASE)
    private val audioModeLine = Regex("""(?m)^\s*(?:mMode\s*[:=]|Current\s+mode\s*[:=])\s*(MODE_[A-Z_]+)""")

    fun normalizeToken(raw: String): String {
        val cleaned = raw.trim().trim('(', ')', '[', ']', '{', '}').uppercase()
        return if (cleaned.startsWith(OUT_PREFIX)) {
            cleaned.removePrefix(OUT_PREFIX)
        } else {
            cleaned
        }
    }

    fun isBuiltinToken(token: String): Boolean = normalizeToken(token) in BuiltinTokens

    fun isIgnoredToken(token: String): Boolean = normalizeToken(token) in IgnoredTokens

    fun internalTypeToToken(code: Int): String {
        if (code == 0) return "NONE"
        InternalTypeMap[code]?.let { return it }
        return if (code > 0) {
            "EXTERNAL_0X${code.toUInt().toString(16).uppercase()}"
        } else {
            "NONE"
        }
    }

    fun deviceInfoTypeToToken(type: Int): String = when (type) {
        0 -> "UNKNOWN"
        1 -> "EARPIECE"
        2 -> "SPEAKER"
        3 -> "WIRED_HEADSET"
        4 -> "WIRED_HEADPHONES"
        5, 6 -> "LINE"
        7 -> "BLUETOOTH_SCO"
        8 -> "BLUETOOTH_A2DP"
        9 -> "HDMI"
        10 -> "HDMI_ARC"
        11 -> "USB_DEVICE"
        12 -> "USB_ACCESSORY"
        13, 31 -> "DOCK"
        14 -> "FM"
        16 -> "FM_TUNER"
        18 -> "TELEPHONY_TX"
        19 -> "AUX_LINE"
        20 -> "IP"
        21 -> "BUS"
        22 -> "USB_HEADSET"
        23 -> "HEARING_AID"
        24 -> "SPEAKER_SAFE"
        25 -> "REMOTE_SUBMIX"
        26 -> "BLE_HEADSET"
        27 -> "BLE_SPEAKER"
        29 -> "HDMI_EARC"
        30 -> "BLE_BROADCAST"
        32 -> "MULTICHANNEL_GROUP"
        else -> if (type > 0) "EXTERNAL_TYPE_$type" else "NONE"
    }

    fun decodeLegacyDeviceMask(mask: Int): List<String> {
        if (mask == 0) return emptyList()
        InternalTypeMap[mask]?.let { exact ->
            return if (isIgnoredToken(exact)) emptyList() else listOf(exact)
        }
        val result = ArrayList<String>()
        var remaining = mask
        for ((bit, token) in SingleBitInternalTypes) {
            if ((mask and bit) != 0) {
                remaining = remaining and bit.inv()
                if (!isIgnoredToken(token)) result.add(token)
            }
        }
        if (remaining > 0) {
            result.add("EXTERNAL_0X${remaining.toUInt().toString(16).uppercase()}")
        }
        return result.distinct()
    }

    fun parseDeviceExpression(rhs: String): List<String> {
        val trimmed = rhs.trim()
        if (trimmed.isEmpty()) return emptyList()

        val explicit = audioDeviceOutRegex.findAll(trimmed)
            .map { normalizeToken(it.value) }
            .filterNot(::isIgnoredToken)
            .distinct()
            .toList()
        if (explicit.isNotEmpty()) return explicit

        val stripped = trimmed
            .replace(bracketBlockRegex, " ")
            .replace(parenCodeRegex, " ")
        val parsed = stripped.split(tokenSplitRegex)
            .mapNotNull { part ->
                val cleaned = part.trim().trim('(', ')', '[', ']', '{', '}')
                if (cleaned.isEmpty()) return@mapNotNull null
                if (cleaned.contains(':') || cleaned.startsWith("@")) return@mapNotNull null
                val upper = cleaned.uppercase()
                if (pureHexOrNumRegex.matches(upper)) return@mapNotNull null
                val normalized = normalizeToken(upper)
                if (isIgnoredToken(normalized)) null else normalized
            }
            .distinct()
        if (parsed.isNotEmpty()) return parsed

        return hexLiteralRegex.findAll(trimmed)
            .mapNotNull { m -> m.groupValues[1].toLongOrNull(16)?.toInt() }
            .map(::internalTypeToToken)
            .filterNot(::isIgnoredToken)
            .distinct()
            .toList()
    }

    fun parseDumpsysAudioMusicDevices(audioDump: String): List<String> {
        val header = streamMusicHeader.find(audioDump) ?: return emptyList()
        val bodyStart = header.range.last + 1
        val next = nextStreamOrTopLevel.find(audioDump, bodyStart)
        val block = if (next != null) {
            audioDump.substring(bodyStart, next.range.first)
        } else {
            audioDump.substring(bodyStart)
        }
        val devMatch = devicesLine.find(block) ?: return emptyList()
        return parseDeviceExpression(devMatch.groupValues[1])
    }

    fun parseFlingerOutputThreads(flingerDump: String): List<FlingerOutputThread> {
        val headers = threadHeader.findAll(flingerDump).toList()
        if (headers.isEmpty()) return emptyList()
        val result = ArrayList<FlingerOutputThread>(headers.size)
        for (i in headers.indices) {
            val start = headers[i].range.first
            val end = if (i + 1 < headers.size) headers[i + 1].range.first else flingerDump.length
            val block = flingerDump.substring(start, end)
            if (block.startsWith("Input", ignoreCase = true)) continue

            val devMatch = flingerOutputDeviceLine.find(block) ?: continue
            val tokens = parseDeviceExpression(devMatch.groupValues[1])
            if (tokens.isEmpty()) continue

            val trackCount = activeTrackCount.find(block)?.groupValues?.get(1)?.toIntOrNull()
            val active = standbyNo.containsMatchIn(block) || (trackCount != null && trackCount > 0)
            result.add(FlingerOutputThread(active = active, tokens = tokens))
        }
        return result
    }

    fun detectActiveCall(audioDump: String): Boolean {
        val match = audioModeLine.find(audioDump) ?: return false
        val mode = match.groupValues[1]
        return mode == "MODE_IN_CALL" || mode == "MODE_IN_COMMUNICATION"
    }

    fun detectActiveRecording(flingerDump: String): Boolean {
        val matches = inputThreadHeader.findAll(flingerDump).toList()
        for (m in matches) {
            val start = m.range.first
            val next = threadHeader.find(flingerDump, m.range.last + 1)
            val block = if (next != null) {
                flingerDump.substring(start, next.range.first)
            } else {
                flingerDump.substring(start)
            }

            if (block.contains("HOTWORD") || block.contains("SOUND_TRIGGER") ||
                block.contains("ECHO_REFERENCE") || block.contains("TELEPHONY_RX") ||
                block.contains("FM_TUNER") || block.contains("REMOTE_SUBMIX")
            ) {
                continue
            }

            val trackCount = activeTrackCount.find(block)?.groupValues?.get(1)?.toIntOrNull()
            if (trackCount != null) {
                if (trackCount > 0) return true
                continue
            }

            if (standbyNo.containsMatchIn(block) && block.contains("ACTIVE")) {
                return true
            }
        }
        return false
    }

    fun classifyExternalLabel(nonBuiltinTokens: List<String>): String {
        val normalized = nonBuiltinTokens.map(::normalizeToken)
        return when {
            normalized.any {
                it == "BLUETOOTH_A2DP_SPEAKER" || it == "BT_A2DP_SPK" || it == "BLE_SPEAKER"
            } -> "蓝牙音箱"

            normalized.any {
                it == "BLUETOOTH_SCO_CARKIT" || it == "BT_SCO_CARKIT"
            } -> "蓝牙车载"

            normalized.any { it == "BLE_BROADCAST" } -> "蓝牙广播"

            normalized.any {
                it == "BLUETOOTH_A2DP_HEADPHONES" || it == "BT_A2DP_HP" ||
                    it == "BLE_HEADSET" || it == "BLUETOOTH_SCO" || it == "BT_SCO" ||
                    it == "BLUETOOTH_SCO_HEADSET" || it == "BT_SCO_HS"
            } -> "蓝牙耳机"

            normalized.any { it == "BLUETOOTH_A2DP" || it == "BT_A2DP" } -> "蓝牙音频"

            normalized.any { it == "USB_HEADSET" } -> "USB 耳机"

            normalized.any { it == "USB_DEVICE" || it == "USB_ACCESSORY" } -> "USB 音频"

            normalized.any {
                it == "WIRED_HEADSET" || it == "WIRED_HEADPHONE" || it == "WIRED_HEADPHONES" ||
                    it == "HEADSET" || it == "HEADPHONE"
            } -> "有线耳机"

            normalized.any { it == "HEARING_AID" || it == "HEARING_AID_OUT" } -> "助听器"

            else -> "外接设备"
        }
    }

    fun evaluate(
        policyTokens: List<String>,
        audioDump: String?,
        flingerDump: String?,
    ): RouteDecision {
        val cleanPolicy = policyTokens.map(::normalizeToken).filterNot(::isIgnoredToken).distinct()
        val policyExternal = cleanPolicy.filterNot(::isBuiltinToken)
        if (policyExternal.isNotEmpty()) {
            return RouteDecision(
                speakerOnly = false,
                label = classifyExternalLabel(policyExternal),
                detected = true,
                pauseReason = "HEADSET",
                source = "AudioSystem",
                rawDevices = cleanPolicy.joinToString(","),
            )
        }

        val audioMusicTokens = audioDump?.let(::parseDumpsysAudioMusicDevices).orEmpty()
        val audioExternal = audioMusicTokens.filterNot(::isBuiltinToken)
        if (audioExternal.isNotEmpty()) {
            return RouteDecision(
                speakerOnly = false,
                label = classifyExternalLabel(audioExternal),
                detected = true,
                pauseReason = "HEADSET",
                source = "dumpsys_audio",
                rawDevices = audioMusicTokens.joinToString(","),
            )
        }

        val flingerThreads = flingerDump?.let(::parseFlingerOutputThreads).orEmpty()
        val hasPolicySpeaker = cleanPolicy.isNotEmpty() || audioMusicTokens.isNotEmpty()
        val inspectedThreads = if (hasPolicySpeaker) {
            flingerThreads.filter { it.active }
        } else {
            flingerThreads
        }
        val flingerTokens = inspectedThreads.flatMap { it.tokens }.distinct()
        val flingerExternal = flingerTokens.filterNot(::isBuiltinToken)
        if (flingerExternal.isNotEmpty()) {
            return RouteDecision(
                speakerOnly = false,
                label = classifyExternalLabel(flingerExternal),
                detected = true,
                pauseReason = "HEADSET",
                source = if (hasPolicySpeaker) "audio_flinger_active" else "audio_flinger",
                rawDevices = flingerTokens.joinToString(","),
            )
        }

        if (audioDump != null && detectActiveCall(audioDump)) {
            return RouteDecision(
                speakerOnly = false,
                label = "通话中",
                detected = true,
                pauseReason = "CALL",
                source = "dumpsys_audio",
                rawDevices = "MODE_IN_CALL/COMM",
            )
        }

        if (flingerDump != null && detectActiveRecording(flingerDump)) {
            return RouteDecision(
                speakerOnly = false,
                label = "录音中",
                detected = true,
                pauseReason = "RECORDING",
                source = "audio_flinger",
                rawDevices = "INPUT_ACTIVE",
            )
        }

        val source = when {
            cleanPolicy.isNotEmpty() -> "AudioSystem"
            audioMusicTokens.isNotEmpty() -> "dumpsys_audio"
            flingerThreads.isNotEmpty() -> "audio_flinger"
            else -> "fallback"
        }
        val raw = when {
            cleanPolicy.isNotEmpty() -> cleanPolicy.joinToString(",")
            audioMusicTokens.isNotEmpty() -> audioMusicTokens.joinToString(",")
            flingerTokens.isNotEmpty() -> flingerTokens.joinToString(",")
            else -> ""
        }
        return RouteDecision(
            speakerOnly = true,
            label = "扬声器",
            detected = hasPolicySpeaker || flingerThreads.isNotEmpty(),
            pauseReason = "NONE",
            source = source,
            rawDevices = raw,
        )
    }
}
