package top.lizhixing.cammerphone.protocol.gb28181

import android.content.Context

/**
 * GB28181 SIP 注册状态快照。进程被杀后从这里快速恢复：
 * 复用本地端口/Call-ID/CSeq，先用心跳探活；服务端资源已拆则自动重新 REGISTER。
 */
data class SipState(
    val fingerprint: String,
    val localIp: String,
    val localPort: Int,
    val registered: Boolean,
    val callId: String?,
    val cseq: Int,
    val sn: Int,
    val publicIp: String?,
    val lastRegisterAt: Long,
    val lastKeepaliveAt: Long,
    val expiresAt: Long,
    val mediaDestIp: String? = null,
    val mediaDestPort: Int = 0,
    val mediaSsrc: Int = 0,
)

class SipStateStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("gb_sip_state", Context.MODE_PRIVATE)

    fun load(key: String): SipState? =
        SipStateCodec.decode(prefs.getString(key, null))

    fun save(key: String, state: SipState) {
        prefs.edit().putString(key, SipStateCodec.encode(state)).commit()
    }

    fun clear(key: String) {
        prefs.edit().remove(key).apply()
    }
}
