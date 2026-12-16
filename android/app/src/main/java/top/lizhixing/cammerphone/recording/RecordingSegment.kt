package top.lizhixing.cammerphone.recording

import android.util.Log
import top.lizhixing.cammerphone.media.AudioCodecConfig
import top.lizhixing.cammerphone.media.EncodedFrame
import top.lizhixing.cammerphone.media.TrackType
import java.io.File
import java.io.RandomAccessFile

data class RecordingSegment(
    val id: String,
    val path: String,
    val startWallMs: Long,
    val endWallMs: Long,
    val sizeBytes: Long,
    val hasAudio: Boolean,
    val width: Int,
    val height: Int,
    val fps: Int = 0,
    val sps: ByteArray? = null,
    val pps: ByteArray? = null,
    val audioSampleRate: Int = 0,
    val audioChannels: Int = 0,
    val audioAsc: ByteArray? = null,
    val type: String,
    val keyframes: List<RecordingKeyframe> = emptyList(),
    @Volatile var deleted: Boolean = false,
)

data class RecordedFrame(
    val track: TrackType,
    val data: ByteArray,
    val ptsUs: Long,
    val isKeyFrame: Boolean,
    val wallMs: Long,
)

class RecordingAbortedException(message: String = "recording segment deleted") : Exception(message)

class SegmentWriter(
    private val file: File,
    val header: RecordingHeader,
    private val onKeyframe: (RecordingSegment) -> Unit,
) {
    private val raf = RandomAccessFile(file, "rw")
    private val keyframes = ArrayList<RecordingKeyframe>()
    private var lastPtsUs = header.basePtsUs
    private var closed = false
    val id: String = file.nameWithoutExtension
    val isClosed: Boolean get() = closed

    init {
        RecordingFormat.writeHeader(raf, header)
        raf.fd.sync()
    }

    val sizeBytes: Long get() = runCatching { raf.length() }.getOrDefault(0L)
    val durationMs: Long get() = ((lastPtsUs - header.basePtsUs).coerceAtLeast(0L)) / 1000L

    fun write(frame: EncodedFrame): Boolean {
        if (closed) {
            Log.e("Recording", "write after close id=$id kind=${frame.track} pts=${frame.ptsUs}")
            return false
        }
        if (frame.track == TrackType.AUDIO) {
            // 视频-only 片段或片段起点之前的音频直接忽略，不能当成写失败。
            // 低帧率/旋转时音视频到达顺序可能交错，迟到音频不应中断录像。
            if (!header.hasAudio) return true
            if (frame.ptsUs < header.basePtsUs) return true
        }
        val offset = try {
            RecordingFormat.writeRecord(
                raf,
                if (frame.track == TrackType.VIDEO) RecordingFormat.RECORD_VIDEO else RecordingFormat.RECORD_AUDIO,
                frame.ptsUs,
                frame.track == TrackType.VIDEO && frame.isKeyFrame,
                frame.data,
            )
        } catch (t: Throwable) {
            Log.e(
                "Recording",
                "writeRecord failed id=$id kind=${frame.track} pts=${frame.ptsUs} " +
                    "size=${frame.data.size} file=${file.absolutePath}",
                t,
            )
            return false
        }
        if (frame.ptsUs > lastPtsUs) lastPtsUs = frame.ptsUs
        if (frame.track == TrackType.VIDEO && frame.isKeyFrame) {
            keyframes.add(
                RecordingKeyframe(
                    wallMs = wallMs(frame.ptsUs),
                    ptsUs = frame.ptsUs,
                    offset = offset,
                )
            )
            onKeyframe(snapshot())
        }
        return true
    }

    fun snapshot(): RecordingSegment = RecordingSegment(
        id = id,
        path = file.absolutePath,
        startWallMs = header.startWallMs,
        endWallMs = wallMs(lastPtsUs),
        sizeBytes = sizeBytes,
        hasAudio = header.hasAudio,
        width = header.width,
        height = header.height,
        fps = header.fps,
        sps = header.sps.copyOf(),
        pps = header.pps.copyOf(),
        audioSampleRate = header.audioSampleRate,
        audioChannels = header.channels,
        audioAsc = header.asc?.copyOf(),
        type = header.type,
        keyframes = keyframes.toList(),
    )

    fun flush() {
        runCatching { raf.fd.sync() }
    }

    /** 返回关闭后的片段；没有视频关键帧时删除文件并返回 null。 */
    fun close(reason: String = "close"): RecordingSegment? {
        if (closed) return null
        Log.i("Recording", "close $id reason=$reason size=$sizeBytes keyframes=${keyframes.size}")
        closed = true
        runCatching { raf.fd.sync() }
        val result = if (keyframes.isEmpty()) null else snapshot()
        runCatching { raf.close() }
        if (result == null) {
            runCatching { file.delete() }
        } else {
            val idx = File(file.parentFile, file.nameWithoutExtension + ".idx")
            RecordingFormat.writeIndex(idx, header, result.endWallMs, keyframes)
        }
        return result
    }

    fun abortDelete() {
        closed = true
        runCatching { raf.close() }
        runCatching { file.delete() }
        runCatching { File(file.parentFile, file.nameWithoutExtension + ".idx").delete() }
    }

    private fun wallMs(ptsUs: Long): Long =
        header.startWallMs + (ptsUs - header.basePtsUs).coerceAtLeast(0L) / 1000L
}

class SegmentReader(
    private val file: File,
    val segment: RecordingSegment,
    private val keyframes: List<RecordingKeyframe>,
) : AutoCloseable {
    private val raf = RandomAccessFile(file, "r")
    private val header: RecordingHeader? = RecordingFormat.readHeader(raf)
    private var minPtsUs = Long.MIN_VALUE
    @Volatile
    private var aborted = false

    init {
        raf.seek(RecordingFormat.headerSize(raf))
    }

    val startWallMs: Long get() = segment.startWallMs
    val endWallMs: Long get() = segment.endWallMs

    fun seekTo(wallMs: Long): Boolean {
        if (aborted) throw RecordingAbortedException()
        if (header == null) return false
        val key = floorKeyframe(wallMs) ?: keyframes.firstOrNull() ?: return false
        raf.seek(key.offset)
        minPtsUs = key.ptsUs
        return true
    }

    private fun floorKeyframe(wallMs: Long): RecordingKeyframe? {
        var lo = 0
        var hi = keyframes.size - 1
        var result: RecordingKeyframe? = null
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val k = keyframes[mid]
            if (k.wallMs <= wallMs) {
                result = k
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return result
    }

    fun readNext(): RecordedFrame? {
        if (aborted || segment.deleted) throw RecordingAbortedException()
        val h = header ?: return null
        while (true) {
            val record = RecordingFormat.readRecord(raf, raf.length()) ?: return null
            if (record.ptsUs < minPtsUs) continue
            if (!record.isVideo && !record.isAudio) continue
            return RecordedFrame(
                track = if (record.isVideo) TrackType.VIDEO else TrackType.AUDIO,
                data = record.data,
                ptsUs = record.ptsUs,
                isKeyFrame = record.isKeyFrame,
                wallMs = h.startWallMs + (record.ptsUs - h.basePtsUs).coerceAtLeast(0L) / 1000L,
            )
        }
    }

    fun abort() {
        aborted = true
        runCatching { raf.close() }
    }

    override fun close() {
        aborted = true
        runCatching { raf.close() }
    }
}

class RecordingSequenceReader(
    private val segments: List<RecordingSegment>,
    private val startWallMs: Long,
    private val endWallMs: Long,
    private val onClosed: ((RecordingSequenceReader) -> Unit)? = null,
) : AutoCloseable {
    private var closed = false
    private var index = -1
    private var reader: SegmentReader? = null
    private var currentSegment: RecordingSegment? = null
    @Volatile
    private var aborted = false
    private var nextWallMs = startWallMs

    init {
        seekTo(startWallMs)
    }

    fun seekTo(wallMs: Long): Boolean {
        if (aborted) throw RecordingAbortedException()
        closeCurrent()
        nextWallMs = wallMs.coerceAtLeast(startWallMs)
        index = segments.indexOfFirst { it.endWallMs >= nextWallMs && it.startWallMs <= endWallMs }
        if (index < 0) return false
        while (index < segments.size) {
            if (openCurrent()) return true
            index++
        }
        return false
    }

    fun readNext(): RecordedFrame? {
        while (true) {
            if (aborted) throw RecordingAbortedException()
            val r = reader
            if (r == null) {
                if (!openNext()) return null
                continue
            }
            val frame = try {
                r.readNext()
            } catch (t: Throwable) {
                if (aborted || currentSegment?.deleted == true) throw RecordingAbortedException()
                throw t
            }
            if (frame != null) {
                if (frame.wallMs > endWallMs) return null
                return frame
            }
            closeCurrent()
        }
    }

    fun currentAudioConfig(): AudioCodecConfig? {
        val seg = currentSegment ?: return null
        if (!seg.hasAudio) return null
        val asc = seg.audioAsc ?: return null
        return AudioCodecConfig(asc, seg.audioSampleRate, seg.audioChannels)
    }

    fun onSegmentDeleted(segment: RecordingSegment) {
        if (currentSegment?.id == segment.id) {
            aborted = true
            runCatching { reader?.abort() }
        }
    }

    private fun openNext(): Boolean {
        while (true) {
            index++
            val seg = segments.getOrNull(index) ?: return false
            if (seg.startWallMs > endWallMs) return false
            if (openCurrent()) return true
        }
    }

    private fun openCurrent(): Boolean {
        val seg = segments.getOrNull(index) ?: return false
        if (seg.deleted) return false
        val file = File(seg.path)
        if (!file.exists()) return false
        val keyframes = seg.keyframes.ifEmpty {
            val header = runCatching {
                RandomAccessFile(file, "r").use { RecordingFormat.readHeader(it) }
            }.getOrNull() ?: return false
            RecordingFormat.readIndex(
                File(file.parentFile, file.nameWithoutExtension + ".idx"),
                header,
            )?.keyframes ?: emptyList()
        }
        val r = runCatching { SegmentReader(file, seg, keyframes) }.getOrElse { return false }
        val target = maxOf(nextWallMs, seg.startWallMs)
        if (!r.seekTo(target)) {
            r.close()
            return false
        }
        reader = r
        currentSegment = seg
        return true
    }

    private fun closeCurrent() {
        runCatching { reader?.close() }
        reader = null
        currentSegment = null
    }

    override fun close() {
        if (closed) return
        closed = true
        aborted = true
        closeCurrent()
        onClosed?.invoke(this)
    }
}
