package top.lizhixing.cammerphone.recording

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile

/** .rec 文件头。字段顺序固定，方便崩溃恢复时快速校验。 */
data class RecordingHeader(
    val startWallMs: Long,
    val basePtsUs: Long,
    val width: Int,
    val height: Int,
    val fps: Int,
    val sps: ByteArray,
    val pps: ByteArray,
    val audioSampleRate: Int,
    val channels: Int,
    val asc: ByteArray?,
    val type: String,
) {
    val hasAudio: Boolean get() = asc != null && asc.isNotEmpty()
}

data class RecordingRecord(
    val type: Int,
    val flags: Int,
    val ptsUs: Long,
    val data: ByteArray,
    val offset: Long,
) {
    val isVideo: Boolean get() = type == RecordingFormat.RECORD_VIDEO
    val isAudio: Boolean get() = type == RecordingFormat.RECORD_AUDIO
    val isKeyFrame: Boolean get() = flags and RecordingFormat.FLAG_KEYFRAME != 0
}

data class RecordingKeyframe(
    val wallMs: Long,
    val ptsUs: Long,
    val offset: Long,
)

data class RecordingIndex(
    val endWallMs: Long,
    val keyframes: List<RecordingKeyframe>,
)

object RecordingFormat {
    val MAGIC: ByteArray = byteArrayOf('C'.code.toByte(), 'A'.code.toByte(), 'M'.code.toByte(), 'R'.code.toByte(), 'E'.code.toByte(), 'C'.code.toByte(), '1'.code.toByte(), 0)
    val INDEX_MAGIC: ByteArray = byteArrayOf('C'.code.toByte(), 'A'.code.toByte(), 'M'.code.toByte(), 'I'.code.toByte(), 'D'.code.toByte(), 'X'.code.toByte(), '1'.code.toByte(), 0)
    const val VERSION = 1
    const val RECORD_VIDEO = 1
    const val RECORD_AUDIO = 2
    const val FLAG_KEYFRAME = 1
    const val MAX_RECORD_SIZE = 64 * 1024 * 1024
    const val HEADER_MAGIC_SIZE = 8

    fun writeHeader(file: RandomAccessFile, header: RecordingHeader) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(MAGIC)
            out.writeShort(VERSION)
            out.writeShort(if (header.hasAudio) 1 else 0)
            out.writeLong(header.startWallMs)
            out.writeLong(header.basePtsUs)
            out.writeInt(header.width)
            out.writeInt(header.height)
            out.writeInt(header.fps)
            writeBytes(out, header.sps)
            writeBytes(out, header.pps)
            out.writeInt(header.audioSampleRate)
            out.writeInt(header.channels)
            writeBytes(out, header.asc ?: ByteArray(0))
            writeBytes(out, header.type.toByteArray(Charsets.UTF_8))
        }
        file.seek(0)
        file.write(bytes.toByteArray())
    }

    fun readHeader(file: RandomAccessFile): RecordingHeader? = runCatching {
        file.seek(0)
        val magic = ByteArray(HEADER_MAGIC_SIZE)
        file.readFully(magic)
        if (!magic.contentEquals(MAGIC)) return null
        val version = file.readUnsignedShort()
        if (version != VERSION) return null
        val flags = file.readUnsignedShort()
        val startWallMs = file.readLong()
        val basePtsUs = file.readLong()
        val width = file.readInt()
        val height = file.readInt()
        val fps = file.readInt()
        val sps = readBytes(file) ?: return null
        val pps = readBytes(file) ?: return null
        val sampleRate = file.readInt()
        val channels = file.readInt()
        val asc = readBytes(file) ?: ByteArray(0)
        val type = String(readBytes(file) ?: ByteArray(0), Charsets.UTF_8)
        RecordingHeader(
            startWallMs = startWallMs,
            basePtsUs = basePtsUs,
            width = width,
            height = height,
            fps = fps,
            sps = sps,
            pps = pps,
            audioSampleRate = sampleRate,
            channels = channels,
            asc = asc.takeIf { asc.isNotEmpty() && flags and 1 != 0 },
            type = type.ifBlank { "manual" },
        )
    }.getOrNull()

    /** @return 写入后的文件偏移，失败返回 -1。 */
    fun writeRecord(
        file: RandomAccessFile,
        type: Int,
        ptsUs: Long,
        isKeyFrame: Boolean,
        data: ByteArray,
    ): Long = runCatching {
        val offset = file.filePointer
        file.writeByte(type)
        file.writeByte(if (isKeyFrame) FLAG_KEYFRAME else 0)
        file.writeShort(0)
        file.writeInt(data.size)
        file.writeLong(ptsUs)
        file.write(data)
        offset
    }.getOrElse { -1L }

    fun headerSize(file: RandomAccessFile): Long {
        // 用于跳过头；readHeader 已经读过的 filePointer 也可以直接用。
        file.seek(0)
        return runCatching {
            val magic = ByteArray(HEADER_MAGIC_SIZE)
            file.readFully(magic)
            if (!magic.contentEquals(MAGIC)) return 0L
            file.readUnsignedShort(); file.readUnsignedShort()
            file.readLong(); file.readLong()
            file.readInt(); file.readInt(); file.readInt()
            skipBytes(file); skipBytes(file)
            file.readInt(); file.readInt(); skipBytes(file)
            val typeLen = file.readInt()
            if (typeLen < 0) return@runCatching 0L
            file.seek(file.filePointer + typeLen)
            file.filePointer
        }.getOrDefault(0L)
    }

    fun readRecord(file: RandomAccessFile, limit: Long = Long.MAX_VALUE): RecordingRecord? {
        val offset = file.filePointer
        if (offset + 16 > limit || offset + 16 > file.length()) return null
        return runCatching {
            val type = file.readUnsignedByte()
            val flags = file.readUnsignedByte()
            file.readUnsignedShort() // reserved
            val size = file.readInt()
            val ptsUs = file.readLong()
            if (size < 0 || size > MAX_RECORD_SIZE) return null
            if (file.filePointer + size > limit || file.filePointer + size > file.length()) {
                file.seek(offset)
                return null
            }
            val data = ByteArray(size)
            file.readFully(data)
            RecordingRecord(type, flags, ptsUs, data, offset)
        }.getOrNull()
    }

    fun writeIndex(
        file: File,
        header: RecordingHeader,
        endWallMs: Long,
        keyframes: List<RecordingKeyframe>,
    ) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.write(INDEX_MAGIC)
                out.writeShort(VERSION)
                out.writeLong(header.startWallMs)
                out.writeLong(header.basePtsUs)
                out.writeLong(endWallMs)
                out.writeInt(keyframes.size)
                keyframes.forEach {
                    out.writeLong(it.wallMs)
                    out.writeLong(it.ptsUs)
                    out.writeLong(it.offset)
                }
            }
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }.onFailure { tmp.delete() }
    }

    fun readIndex(file: File, header: RecordingHeader): RecordingIndex? = runCatching {
        if (!file.exists()) return null
        DataInputStream(file.inputStream().buffered()).use { input ->
            val magic = ByteArray(INDEX_MAGIC.size)
            input.readFully(magic)
            if (!magic.contentEquals(INDEX_MAGIC)) return null
            if (input.readUnsignedShort() != VERSION) return null
            if (input.readLong() != header.startWallMs) return null
            if (input.readLong() != header.basePtsUs) return null
            val endWallMs = input.readLong()
            val count = input.readInt()
            if (count < 0 || count > 1_000_000) return null
            val keyframes = buildList(count) {
                repeat(count) {
                    add(
                        RecordingKeyframe(
                            wallMs = input.readLong(),
                            ptsUs = input.readLong(),
                            offset = input.readLong(),
                        )
                    )
                }
            }
            RecordingIndex(endWallMs, keyframes)
        }
    }.getOrNull()

    private fun writeBytes(out: DataOutputStream, bytes: ByteArray) {
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readBytes(file: RandomAccessFile): ByteArray? = runCatching {
        val len = file.readInt()
        if (len < 0 || len > MAX_RECORD_SIZE) return null
        val bytes = ByteArray(len)
        file.readFully(bytes)
        bytes
    }.getOrNull()

    private fun skipBytes(file: RandomAccessFile) {
        val len = file.readInt()
        if (len < 0 || len > MAX_RECORD_SIZE) error("bad length")
        file.seek(file.filePointer + len)
    }
}
