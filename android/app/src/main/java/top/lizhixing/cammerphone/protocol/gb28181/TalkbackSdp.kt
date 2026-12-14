package top.lizhixing.cammerphone.protocol.gb28181

import top.lizhixing.cammerphone.media.G711Law

/** 平台下发的 audio-only INVITE 中的对讲参数。 */
data class TalkbackOffer(
    val codec: G711Law?,
    val mediaPort: Int,
    val connIp: String?,
    val ssrc: Int,
    val tcp: Boolean,
    /** 平台只收：设备需要发麦克风。 */
    val recvOnly: Boolean,
    /** 平台只发：设备只需要播放。 */
    val sendOnly: Boolean,
)

/**
 * 解析 audio-only INVITE。带 m=video 的 offer 返回 null，继续走视频点播。
 * 兼容只给 payload type、不给 a=rtpmap 的平台（8=PCMA，0=PCMU）。
 */
fun parseTalkbackOffer(body: String): TalkbackOffer? {
    var hasVideo = false
    var hasAudio = false
    var mediaPort = 0
    var proto = ""
    val payloadTypes = mutableListOf<Int>()
    var connIp: String? = null
    var ssrc = 0
    var recvOnly = false
    var sendOnly = false
    val rtpmaps = mutableListOf<String>()

    for (raw in body.split('\n')) {
        val line = raw.trim()
        when {
            line.startsWith("m=video ") -> hasVideo = true
            line.startsWith("m=audio ") -> {
                hasAudio = true
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 3) {
                    mediaPort = parts[1].toIntOrNull() ?: 0
                    proto = parts[2]
                    for (p in parts.drop(3)) p.toIntOrNull()?.let { payloadTypes.add(it) }
                }
            }
            line.startsWith("c=IN IP4 ") && connIp == null -> {
                connIp = line.removePrefix("c=IN IP4 ").trim()
            }
            line == "a=recvonly" -> recvOnly = true
            line == "a=sendonly" -> sendOnly = true
            line.startsWith("a=rtpmap:") -> rtpmaps.add(line.removePrefix("a=rtpmap:"))
            line.startsWith("y=") -> ssrc = line.removePrefix("y=").trim().toLongOrNull()?.toInt() ?: 0
        }
    }
    if (hasVideo || !hasAudio) return null

    var codec: G711Law? = null
    for (pt in payloadTypes) {
        codec = G711Law.fromPayloadType(pt)
        if (codec != null) break
    }
    if (codec == null) {
        for (rm in rtpmaps) {
            codec = G711Law.fromRtpMap(rm)
            if (codec != null) break
        }
    }
    return TalkbackOffer(
        codec = codec,
        mediaPort = mediaPort,
        connIp = connIp,
        ssrc = ssrc,
        tcp = proto.contains("TCP", true),
        recvOnly = recvOnly,
        sendOnly = sendOnly,
    )
}

/** 构造 audio-only 对讲应答 SDP。 */
fun buildTalkbackAnswer(
    answerIp: String,
    deviceId: String,
    mediaPort: Int,
    ssrc: Int,
    codec: G711Law,
    direction: String,
): String = buildString {
    append("v=0\r\n")
    append("o=$deviceId 0 0 IN IP4 $answerIp\r\n")
    append("s=Play\r\n")
    append("c=IN IP4 $answerIp\r\n")
    append("t=0 0\r\n")
    append("m=audio $mediaPort RTP/AVP ${codec.payloadType}\r\n")
    append("a=rtpmap:${codec.payloadType} ${codec.sdpName}/8000\r\n")
    if (direction.isNotBlank()) append(direction)
    append("y=${ssrc.toUInt()}\r\n")
}
