package top.lizhixing.cammerphone.protocol.gb28181

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SIP 信令传输：UDP 或 TCP。
 * 只负责收发 [SipMessage] 字节流，不关心 REGISTER/INVITE 语义。
 */
internal interface SipTransport {
    val localPort: Int
    val scheme: String
    val contactSuffix: String

    fun start(onMessage: (SipMessage, InetAddress, Int) -> Unit)
    fun send(msg: SipMessage)
    fun close()
    fun isAlive(): Boolean
}

internal class UdpSipTransport(
    private val remoteIp: String,
    private val remotePort: Int,
    preferredPort: Int = 0,
) : SipTransport {
    private val running = AtomicBoolean(true)
    private lateinit var socket: DatagramSocket

    init {
        // 不要复用 5060：多个 GB28181 目标必须各自绑定独立端口，
        // 否则平台的 MESSAGE/INVITE 可能被另一个目标的 socket 收走。
        val candidates = buildList {
            if (preferredPort > 0) add(preferredPort)
            add(5060)
            add(0)
        }.distinct()
        var selected: DatagramSocket? = null
        for (port in candidates) {
            val candidate = DatagramSocket(null)
            candidate.reuseAddress = false
            if (runCatching { candidate.bind(InetSocketAddress(port)) }.isSuccess) {
                selected = candidate
                break
            }
            runCatching { candidate.close() }
        }
        socket = selected ?: error("UDP SIP bind failed")
    }

    override val localPort: Int get() = socket.localPort
    override val scheme: String = "UDP"
    override val contactSuffix: String = ""

    override fun start(onMessage: (SipMessage, InetAddress, Int) -> Unit) {
        Thread({
            val buf = ByteArray(65535)
            while (running.get()) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    SipMessage.parse(packet.data.copyOf(packet.length))
                        ?.let { onMessage(it, packet.address, packet.port) }
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }, "gb28181-sip-udp").apply { isDaemon = true; start() }
    }

    override fun send(msg: SipMessage) {
        val data = msg.serialize()
        socket.send(
            DatagramPacket(
                data,
                data.size,
                InetAddress.getByName(remoteIp),
                remotePort,
            )
        )
    }

    override fun close() {
        running.set(false)
        runCatching { socket.close() }
    }

    override fun isAlive(): Boolean = running.get() && !socket.isClosed
}

internal class TcpSipTransport(
    private val remoteIp: String,
    private val remotePort: Int,
    preferredPort: Int = 0,
) : SipTransport {
    private val running = AtomicBoolean(true)
    private val socket = Socket()
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override var localPort: Int = 0
        private set

    override val scheme: String = "TCP"
    override val contactSuffix: String = ";transport=tcp"

    init {
        socket.tcpNoDelay = true
        val bindPort = if (preferredPort > 0) preferredPort else 5060
        if (bindPort > 0) {
            runCatching { socket.bind(InetSocketAddress(bindPort)) }
        }
        socket.connect(InetSocketAddress(remoteIp, remotePort), 5000)
        localPort = socket.localPort
        input = socket.getInputStream()
        output = socket.getOutputStream()
    }

    override fun start(onMessage: (SipMessage, InetAddress, Int) -> Unit) {
        Thread({
            val stream = input ?: return@Thread
            try {
                while (running.get()) {
                    val data = readFrame(stream) ?: break
                    SipMessage.parse(data)?.let { onMessage(it, socket.inetAddress, socket.port) }
                }
            } catch (_: Throwable) {
                // 连接断开由 isAlive() 暴露，生命周期线程负责重连
            } finally {
                running.set(false)
            }
        }, "gb28181-sip-tcp").apply { isDaemon = true; start() }
    }

    override fun send(msg: SipMessage) {
        val out = output ?: throw IllegalStateException("TCP 未连接")
        synchronized(this) {
            out.write(msg.serialize())
            out.flush()
        }
    }

    override fun close() {
        running.set(false)
        runCatching { socket.close() }
    }

    override fun isAlive(): Boolean = running.get() && socket.isConnected && !socket.isClosed

    /** SIP over TCP 按 Content-Length 分帧。 */
    private fun readFrame(input: InputStream): ByteArray? {
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            head.write(b)
            last4 = (last4 shl 8) or (b and 0xFF)
            if (last4 == 0x0D0A0D0A) break
            if (head.size() > 64 * 1024) return null
        }
        val headBytes = head.toByteArray()
        val text = String(headBytes, Charsets.UTF_8)
        val length = Regex("(?i)Content-Length:\\s*(\\d+)")
            .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val body = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(body, off, length - off)
            if (n < 0) return null
            off += n
        }
        val out = ByteArrayOutputStream(headBytes.size + body.size)
        out.write(headBytes)
        out.write(body)
        return out.toByteArray()
    }
}
