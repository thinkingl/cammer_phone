package top.lizhixing.cammerphone.protocol.gb28181

import java.security.MessageDigest
import java.util.Locale

/**
 * 最小 SIP 消息实现（RFC 3261 子集），用于 GB28181 UAC。
 * 只保留 REGISTER / MESSAGE / INVITE / ACK / BYE / OPTIONS 所需字段。
 */
class SipMessage {
    var method: String? = null
    var status: Int = 0
    var requestUri: String = ""
    var body: String = ""
    val headers = LinkedHashMap<String, String>()

    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, true) }?.value

    fun setHeader(name: String, value: String) {
        val existing = headers.keys.firstOrNull { it.equals(name, true) }
        if (existing != null) headers[existing] = value else headers[name] = value
    }

    fun removeHeader(name: String) {
        headers.keys.firstOrNull { it.equals(name, true) }?.let { headers.remove(it) }
    }

    fun serialize(): ByteArray {
        val sb = StringBuilder()
        if (method != null) {
            sb.append(method).append(' ').append(requestUri).append(" SIP/2.0\r\n")
        } else {
            sb.append("SIP/2.0 ").append(status).append(' ').append(reason(status)).append("\r\n")
        }
        val order = listOf(
            "Via", "Max-Forwards", "From", "To", "Call-ID", "CSeq", "Contact",
            "Expires", "WWW-Authenticate", "Authorization", "User-Agent",
            "Content-Type", "Subject",
        )
        val used = HashSet<String>()
        for (name in order) {
            val entry = headers.entries.firstOrNull { it.key.equals(name, true) } ?: continue
            used.add(entry.key.lowercase(Locale.US))
            sb.append(entry.key).append(": ").append(entry.value).append("\r\n")
        }
        for ((k, v) in headers) {
            if (k.equals("Content-Length", true)) continue
            if (used.contains(k.lowercase(Locale.US))) continue
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n")
        sb.append("\r\n")
        if (body.isNotEmpty()) sb.append(body)
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    fun response(code: Int, reasonText: String = reason(code), bodyText: String = "", contentType: String? = null): SipMessage {
        val r = SipMessage()
        r.status = code
        r.setHeader("Via", header("Via") ?: "")
        r.setHeader("From", header("From") ?: "")
        var to = header("To") ?: ""
        if (!to.contains("tag=", true)) {
            // ;tag 是 SIP 头域参数，必须放在 <sip:...> 的尖括号外，否则对端无法匹配对话
            val tag = SipMessage.randomHex(8)
            val trimmed = to.trim()
            val close = trimmed.indexOf('>')
            to = if (close >= 0) {
                trimmed.substring(0, close + 1) + ";tag=" + tag + trimmed.substring(close + 1)
            } else {
                trimmed + ";tag=" + tag
            }
        }
        r.setHeader("To", to)
        r.setHeader("Call-ID", header("Call-ID") ?: "")
        r.setHeader("CSeq", header("CSeq") ?: "")
        r.setHeader("User-Agent", "CammerPhone/0.1")
        r.setHeader("Max-Forwards", "70")
        if (contentType != null) r.setHeader("Content-Type", contentType)
        r.body = bodyText
        return r
    }

    companion object {
        private val rand = java.util.Random()

        fun randomHex(len: Int): String {
            val sb = StringBuilder()
            repeat(len) { sb.append("0123456789abcdef"[rand.nextInt(16)]) }
            return sb.toString()
        }

        fun reason(code: Int): String = when (code) {
            100 -> "Trying"
            180 -> "Ringing"
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            408 -> "Request Timeout"
            481 -> "Call/Transaction Does Not Exist"
            488 -> "Not Acceptable Here"
            500 -> "Server Internal Error"
            else -> "Unknown"
        }

        fun parse(data: ByteArray): SipMessage? {
            val text = String(data, Charsets.UTF_8)
            val sep = text.indexOf("\r\n\r\n")
            val head = if (sep >= 0) text.substring(0, sep) else text
            val body = if (sep >= 0) text.substring(sep + 4) else ""
            val lines = head.split("\r\n")
            if (lines.isEmpty()) return null
            val msg = SipMessage()
            val start = lines[0].trim()
            if (start.startsWith("SIP/2.0")) {
                val parts = start.split(" ", limit = 3)
                msg.status = parts.getOrNull(1)?.toIntOrNull() ?: 0
            } else {
                val parts = start.split(" ", limit = 3)
                if (parts.size < 3 || parts[2] != "SIP/2.0") return null
                msg.method = parts[0]
                msg.requestUri = parts[1]
            }
            var last: String? = null
            for (i in 1 until lines.size) {
                val line = lines[i]
                if (line.isBlank()) continue
                if ((line.startsWith(" ") || line.startsWith("\t")) && last != null) {
                    msg.headers[last] = (msg.headers[last] ?: "") + " " + line.trim()
                } else {
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim()
                        val v = line.substring(idx + 1).trim()
                        msg.headers[k] = v
                        last = k
                    }
                }
            }
            msg.body = body
            return msg
        }
    }
}

object DigestAuth {
    fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    fun parseChallenge(value: String): Map<String, String> {
        val out = HashMap<String, String>()
        var s = value.trim()
        if (s.startsWith("Digest", true)) s = s.substring(6).trim()
        var i = 0
        while (i < s.length) {
            while (i < s.length && (s[i] == ',' || s[i].isWhitespace())) i++
            val eq = s.indexOf('=', i)
            if (eq < 0) break
            val key = s.substring(i, eq).trim()
            var j = eq + 1
            while (j < s.length && s[j].isWhitespace()) j++
            val v: String
            if (j < s.length && s[j] == '"') {
                val end = s.indexOf('"', j + 1)
                v = if (end > j) s.substring(j + 1, end) else ""
                i = if (end > j) end + 1 else s.length
            } else {
                var end = j
                while (end < s.length && s[end] != ',') end++
                v = s.substring(j, end).trim()
                i = end
            }
            out[key.lowercase(Locale.US)] = v
        }
        return out
    }

    fun buildAuthorization(
        username: String,
        password: String,
        method: String,
        uri: String,
        challenge: Map<String, String>,
        nc: String,
        cnonce: String,
    ): String {
        val realm = challenge["realm"] ?: ""
        val nonce = challenge["nonce"] ?: ""
        val qop = challenge["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it.equals("auth", true) }
        val ha1 = md5("$username:$realm:$password")
        val ha2 = md5("$method:$uri")
        val response = if (qop != null) {
            md5("$ha1:$nonce:$nc:$cnonce:$qop:$ha2")
        } else {
            md5("$ha1:$nonce:$ha2")
        }
        val sb = StringBuilder()
        sb.append("Digest username=\"").append(username).append("\"")
        sb.append(", realm=\"").append(realm).append("\"")
        sb.append(", nonce=\"").append(nonce).append("\"")
        sb.append(", uri=\"").append(uri).append("\"")
        sb.append(", response=\"").append(response).append("\"")
        sb.append(", algorithm=MD5")
        if (qop != null) {
            sb.append(", qop=").append(qop)
            sb.append(", nc=").append(nc)
            sb.append(", cnonce=\"").append(cnonce).append("\"")
        }
        return sb.toString()
    }
}
