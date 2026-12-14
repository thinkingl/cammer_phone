package top.lizhixing.cammerphone.protocol.gb28181

/**
 * SipState 的纯 Kotlin 文本编码，便于 JVM 单元测试，不依赖 Android JSON。
 * 格式：
 *   v=1
 *   fingerprint=...
 *   localPort=...
 */
object SipStateCodec {
    private const val VERSION = "1"
    private const val HEADER = "v=$VERSION"

    fun encode(state: SipState): String = buildString {
        appendLine(HEADER)
        appendLine("fingerprint=${state.fingerprint}")
        appendLine("localIp=${state.localIp}")
        appendLine("localPort=${state.localPort}")
        appendLine("registered=${if (state.registered) 1 else 0}")
        appendLine("callId=${state.callId ?: ""}")
        appendLine("cseq=${state.cseq}")
        appendLine("sn=${state.sn}")
        appendLine("publicIp=${state.publicIp ?: ""}")
        appendLine("lastRegisterAt=${state.lastRegisterAt}")
        appendLine("lastKeepaliveAt=${state.lastKeepaliveAt}")
        appendLine("expiresAt=${state.expiresAt}")
        appendLine("mediaDestIp=${state.mediaDestIp ?: ""}")
        appendLine("mediaDestPort=${state.mediaDestPort}")
        appendLine("mediaSsrc=${state.mediaSsrc}")
    }

    fun decode(raw: String?): SipState? {
        if (raw.isNullOrBlank()) return null
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        val lines = text.split('\n').filter { it.isNotBlank() }
        if (lines.firstOrNull() != HEADER) return null
        val map = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            map[line.substring(0, idx)] = line.substring(idx + 1)
        }
        val fingerprint = map["fingerprint"]?.takeIf { it.isNotBlank() } ?: return null
        return SipState(
            fingerprint = fingerprint,
            localIp = map["localIp"] ?: "",
            localPort = map["localPort"]?.toIntOrNull() ?: 0,
            registered = map["registered"] == "1" || map["registered"] == "true",
            callId = map["callId"]?.takeIf { it.isNotBlank() },
            cseq = map["cseq"]?.toIntOrNull() ?: 0,
            sn = map["sn"]?.toIntOrNull() ?: 0,
            publicIp = map["publicIp"]?.takeIf { it.isNotBlank() },
            lastRegisterAt = map["lastRegisterAt"]?.toLongOrNull() ?: 0L,
            lastKeepaliveAt = map["lastKeepaliveAt"]?.toLongOrNull() ?: 0L,
            expiresAt = map["expiresAt"]?.toLongOrNull() ?: 0L,
            mediaDestIp = map["mediaDestIp"]?.takeIf { it.isNotBlank() },
            mediaDestPort = map["mediaDestPort"]?.toIntOrNull() ?: 0,
            mediaSsrc = map["mediaSsrc"]?.toIntOrNull() ?: 0,
        )
    }
}
