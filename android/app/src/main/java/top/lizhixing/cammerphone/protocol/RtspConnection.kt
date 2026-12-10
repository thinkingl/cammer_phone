package top.lizhixing.cammerphone.protocol

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Locale

class RtspConnection(private val socket: Socket) {
    data class Response(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? = headers[name.lowercase(Locale.US)]
    }

    private val input: InputStream = BufferedInputStream(socket.getInputStream())
    private val output: OutputStream = BufferedOutputStream(socket.getOutputStream())
    private var cseq = 0

    @Volatile
    var closed = false
        private set

    @Synchronized
    fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): Response {
        cseq++
        val sb = StringBuilder()
        sb.append("$method $url RTSP/1.0\r\n")
        sb.append("CSeq: $cseq\r\n")
        sb.append("User-Agent: CammerPhone/0.1\r\n")
        headers.forEach { (k, v) ->
            if (!k.equals("CSeq", true) && !k.equals("User-Agent", true) && !k.equals("Content-Length", true)) {
                sb.append("$k: $v\r\n")
            }
        }
        if (body != null) sb.append("Content-Length: ${body.size}\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body != null) output.write(body)
        output.flush()
        return readResponse()
    }

    @Synchronized
    fun sendInterleaved(channel: Int, data: ByteArray) {
        if (closed) throw EOFException("rtsp closed")
        output.write('$'.code)
        output.write(channel and 0xFF)
        output.write((data.size ushr 8) and 0xFF)
        output.write(data.size and 0xFF)
        output.write(data)
    }

    @Synchronized
    fun flush() {
        if (!closed) runCatching { output.flush() }
    }

    private fun readResponse(): Response {
        while (true) {
            val b = input.read()
            if (b < 0) {
                closed = true
                throw EOFException("rtsp closed")
            }
            if (b == '$'.code) {
                readInterleaved()
                continue
            }
            val header = StringBuilder()
            header.append(b.toChar())
            var state = 0
            while (state < 4) {
                val c = input.read()
                if (c < 0) {
                    closed = true
                    throw EOFException("rtsp closed")
                }
                header.append(c.toChar())
                state = when {
                    state == 0 && c == '\r'.code -> 1
                    state == 1 && c == '\n'.code -> 2
                    state == 2 && c == '\r'.code -> 3
                    state == 3 && c == '\n'.code -> 4
                    c == '\r'.code -> 1
                    else -> 0
                }
            }
            val text = header.toString()
            val lines = text.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val status = lines[0].split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase(Locale.US)] =
                        lines[i].substring(idx + 1).trim()
                }
            }
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            val body = ByteArray(len)
            var read = 0
            while (read < len) {
                val n = input.read(body, read, len - read)
                if (n < 0) throw EOFException("rtsp body closed")
                read += n
            }
            return Response(status, headers, body)
        }
    }

    private fun readInterleaved() {
        val channel = input.read()
        val len = (input.read() shl 8) or input.read()
        if (channel < 0 || len < 0) throw EOFException("bad interleaved")
        val payload = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(payload, read, len - read)
            if (n < 0) throw EOFException("interleaved closed")
            read += n
        }
    }

    /** 持续排空服务端发来的 RTCP / 请求，避免 TCP 接收缓冲被填满。 */
    fun readLoop() {
        try {
            while (!closed) {
                val b = input.read()
                if (b < 0) break
                if (b == '$'.code) {
                    readInterleaved()
                } else {
                    // 服务端请求（少见）：读掉 header 和 body
                    val rest = StringBuilder().append(b.toChar())
                    var state = 0
                    while (state < 4) {
                        val c = input.read()
                        if (c < 0) return
                        rest.append(c.toChar())
                        state = when {
                            state == 0 && c == '\r'.code -> 1
                            state == 1 && c == '\n'.code -> 2
                            state == 2 && c == '\r'.code -> 3
                            state == 3 && c == '\n'.code -> 4
                            c == '\r'.code -> 1
                            else -> 0
                        }
                    }
                    val text = rest.toString()
                    val len = Regex("(?i)content-length:\\s*(\\d+)")
                        .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    var left = len
                    val tmp = ByteArray(4096)
                    while (left > 0) {
                        val n = input.read(tmp, 0, minOf(tmp.size, left))
                        if (n < 0) return
                        left -= n
                    }
                }
            }
        } catch (_: Throwable) {
            // normal close
        } finally {
            closed = true
        }
    }

    fun close() {
        closed = true
        runCatching { socket.close() }
    }
}
