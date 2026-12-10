package top.lizhixing.cammerphone.protocol

import top.lizhixing.cammerphone.media.AudioCodecConfig
import top.lizhixing.cammerphone.media.NalUtil
import top.lizhixing.cammerphone.media.VideoCodecConfig

object SdpBuilder {
    fun build(video: VideoCodecConfig, audio: AudioCodecConfig?): String {
        val sb = StringBuilder()
        sb.append("v=0\r\n")
        sb.append("o=- 0 0 IN IP4 0.0.0.0\r\n")
        sb.append("s=CammerPhone\r\n")
        sb.append("c=IN IP4 0.0.0.0\r\n")
        sb.append("t=0 0\r\n")
        sb.append("a=control:*\r\n")
        sb.append("a=range:npt=0-\r\n")

        sb.append("m=video 0 RTP/AVP 96\r\n")
        sb.append("a=rtpmap:96 H264/90000\r\n")
        sb.append("a=fmtp:96 packetization-mode=1;profile-level-id=${video.profileLevelId};")
        sb.append("sprop-parameter-sets=${NalUtil.base64(video.sps)},${NalUtil.base64(video.pps)}\r\n")
        sb.append("a=control:trackID=0\r\n")
        sb.append("a=sendonly\r\n")

        if (audio != null) {
            sb.append("m=audio 0 RTP/AVP 97\r\n")
            sb.append("a=rtpmap:97 MPEG4-GENERIC/${audio.sampleRate}/${audio.channels}\r\n")
            sb.append("a=fmtp:97 profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;")
            sb.append("indexdeltalength=3;config=${NalUtil.hex(audio.audioSpecificConfig)}\r\n")
            sb.append("a=control:trackID=1\r\n")
            sb.append("a=sendonly\r\n")
        }
        return sb.toString()
    }
}
