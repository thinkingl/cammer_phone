package top.lizhixing.cammerphone.recording

import android.content.Context
import android.os.Environment
import android.util.Log
import top.lizhixing.cammerphone.config.RecordingConfig
import top.lizhixing.cammerphone.media.AudioCodecConfig
import top.lizhixing.cammerphone.media.EncodedFrame
import top.lizhixing.cammerphone.media.FrameSink
import top.lizhixing.cammerphone.media.StreamHub
import top.lizhixing.cammerphone.media.TrackType
import top.lizhixing.cammerphone.media.VideoCodecConfig
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

data class RecordingStatus(
    val running: Boolean = false,
    val startedAtMs: Long = 0L,
    val bytes: Long = 0L,
    val segments: Int = 0,
    val currentFile: String? = null,
    val error: String? = null,
)

class RecordingManager(
    private val context: Context,
    private val onLog: (String) -> Unit,
) {
    companion object {
        private const val MB = 1024L * 1024L
    }

    private val lock = Any()
    private var config = RecordingConfig()
    private var loadedDir: String? = null
    private val segments = ArrayList<RecordingSegment>()
    private var activeMeta: RecordingSegment? = null
    private var session: RecordingSession? = null
    private var startedAtMs = 0L
    private var lastError: String? = null
    private val readers = CopyOnWriteArrayList<RecordingSequenceReader>()

    val isRunning: Boolean
        get() = synchronized(lock) { session != null }

    /** 即使未开始录像，也加载已有录像目录，供 GB RecordInfo / 回放使用。 */
    fun initialize() {
        synchronized(lock) {
            val dir = dirFor(config.directory)
            loadedDir = null
            if (dir.isDirectory) {
                recover(dir)
            } else {
                segments.clear()
                activeMeta = null
            }
        }
    }

    fun currentConfig(): RecordingConfig = synchronized(lock) { config }

    /** 返回目录是否变化；路径变化时由 StreamEngine 决定停止/重启录像。 */
    fun configure(newConfig: RecordingConfig): Boolean = synchronized(lock) {
        val changed = newConfig.directory != config.directory
        config = newConfig
        if (changed) loadedDir = null
        changed
    }

    fun start(hub: StreamHub, newConfig: RecordingConfig, type: String): Boolean {
        synchronized(lock) {
            if (session != null) return true
            config = newConfig
            val dir = prepareDirectory(newConfig.directory)
            if (dir == null) {
                lastError = "录像目录不可写或空间不足: ${newConfig.directory.ifBlank { defaultDir().absolutePath }}"
                onLog(lastError!!)
                return false
            }
            recover(dir)
            lastError = null
            startedAtMs = System.currentTimeMillis()
            cleanupLocked(dir)
            val s = RecordingSession(this, hub, dir, newConfig, type)
            session = s
            s.start()
            onLog("开始录像：${dir.absolutePath}，上限 ${newConfig.maxSizeMb}MB，片段 ${newConfig.segmentSeconds}s")
            return true
        }
    }

    fun stop() {
        val s = synchronized(lock) {
            val current = session
            session = null
            current
        }
        s?.stop()
        synchronized(lock) {
            activeMeta = null
            startedAtMs = 0L
        }
    }

    fun status(): RecordingStatus = synchronized(lock) {
        val active = activeMeta
        val bytes = segments.sumOf { it.sizeBytes } + (active?.sizeBytes ?: 0L)
        RecordingStatus(
            running = session != null,
            startedAtMs = startedAtMs,
            bytes = bytes,
            segments = segments.size + if (active != null) 1 else 0,
            currentFile = active?.path,
            error = lastError,
        )
    }

    fun query(startWallMs: Long, endWallMs: Long): List<RecordingSegment> = synchronized(lock) {
        val result = ArrayList<RecordingSegment>()
        for (s in segments) {
            if (s.endWallMs > s.startWallMs &&
                s.endWallMs >= startWallMs && s.startWallMs <= endWallMs
            ) {
                result.add(s)
            }
        }
        val active = activeMeta
        if (active != null && active.endWallMs > active.startWallMs &&
            active.endWallMs >= startWallMs && active.startWallMs <= endWallMs &&
            result.none { it.id == active.id }
        ) {
            result.add(active)
        }
        result.sortBy { it.startWallMs }
        result
    }

    /**
     * 对外暴露的逻辑录像：在全部内部片段上合并连续且编码参数一致的片段后再按时间区间过滤。
     * 查询区间落在长录像中间时，仍返回整条逻辑录像的起止时间。
     */
    fun queryLogical(startWallMs: Long, endWallMs: Long): List<RecordingSegment> = synchronized(lock) {
        val all = ArrayList<RecordingSegment>(segments.size + 1)
        all.addAll(segments)
        val active = activeMeta
        if (active != null && all.none { it.id == active.id }) all.add(active)
        all.sortBy { it.startWallMs }
        RecordingMerge.merge(all).filter {
            it.endWallMs >= startWallMs && it.startWallMs <= endWallMs
        }
    }

    fun openReader(startWallMs: Long, endWallMs: Long): RecordingSequenceReader? {
        val list = query(startWallMs, endWallMs)
        if (list.isEmpty()) return null
        val reader = RecordingSequenceReader(list, startWallMs, endWallMs) { readers.remove(it) }
        readers.add(reader)
        return reader
    }

    fun closeReader(reader: RecordingSequenceReader) {
        readers.remove(reader)
    }

    internal fun onActiveMeta(meta: RecordingSegment) {
        synchronized(lock) {
            activeMeta = meta
        }
    }

    internal fun addSegment(segment: RecordingSegment) {
        synchronized(lock) {
            segments.add(segment)
            segments.sortBy { it.startWallMs }
            activeMeta = null
            cleanupLocked(segmentFileDir(segment))
        }
    }

    internal fun onSessionFinished(error: String?) {
        synchronized(lock) {
            session = null
            activeMeta = null
            startedAtMs = 0L
            if (error != null) {
                lastError = error
                onLog("录像停止：$error")
            } else {
                onLog("录像已停止")
            }
        }
    }

    internal fun segmentFileDir(segment: RecordingSegment): File =
        File(segment.path).parentFile ?: defaultDir()

    internal fun dataDir(): File = synchronized(lock) {
        dirFor(config.directory)
    }

    private fun prepareDirectory(path: String): File? {
        val dir = dirFor(path)
        if (!dir.exists() && !dir.mkdirs()) return null
        if (!dir.isDirectory || !dir.canWrite()) return null
        val ok = runCatching {
            val probe = File(dir, ".write_test")
            probe.writeText("ok")
            probe.delete()
        }.getOrDefault(false)
        if (!ok) return null
        val minFree = config.minFreeMb.coerceAtLeast(0) * MB
        if (dir.usableSpace < minFree) return null
        return dir
    }

    private fun dirFor(path: String): File =
        if (path.isBlank()) defaultDir() else File(path)

    private fun defaultDir(): File {
        val ext = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
        val base = ext ?: File(context.filesDir, "movies")
        return File(base, "recordings")
    }

    private fun recover(dir: File) {
        val key = dir.absolutePath
        if (loadedDir == key) return
        segments.clear()
        activeMeta = null
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".rec") } ?: emptyArray()
        for (file in files) {
            val header = runCatching {
                RandomAccessFile(file, "rw").use { RecordingFormat.readHeader(it) }
            }.getOrNull()
            if (header == null) {
                runCatching { file.delete() }
                continue
            }
            val idxFile = File(dir, file.nameWithoutExtension + ".idx")
            var index = RecordingFormat.readIndex(idxFile, header)
            if (index == null || index.keyframes.isEmpty()) {
                val scan = scanAndTruncate(file, header)
                if (scan == null || scan.keyframes.isEmpty()) {
                    runCatching { file.delete() }
                    runCatching { idxFile.delete() }
                    continue
                }
                RecordingFormat.writeIndex(idxFile, header, scan.endWallMs, scan.keyframes)
                index = scan
            }
            val segment = RecordingSegment(
                id = file.nameWithoutExtension,
                path = file.absolutePath,
                startWallMs = header.startWallMs,
                endWallMs = index.endWallMs,
                sizeBytes = file.length(),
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
                keyframes = index.keyframes,
            )
            segments.add(segment)
        }
        segments.sortBy { it.startWallMs }
        // 清理没有 .rec 的孤立索引
        dir.listFiles { f -> f.isFile && f.name.endsWith(".idx") }?.forEach { idx ->
            val rec = File(dir, idx.nameWithoutExtension + ".rec")
            if (!rec.exists()) runCatching { idx.delete() }
        }
        loadedDir = key
    }

    private fun scanAndTruncate(file: File, header: RecordingHeader): RecordingIndex? = runCatching {
        RandomAccessFile(file, "rw").use { raf ->
            val headerEnd = RecordingFormat.headerSize(raf)
            raf.seek(headerEnd)
            var lastGood = headerEnd
            var lastPts = header.basePtsUs
            val keyframes = ArrayList<RecordingKeyframe>()
            while (true) {
                val record = RecordingFormat.readRecord(raf, raf.length()) ?: break
                if (record.isVideo && record.isKeyFrame) {
                    keyframes.add(
                        RecordingKeyframe(
                            wallMs = header.startWallMs + (record.ptsUs - header.basePtsUs).coerceAtLeast(0L) / 1000L,
                            ptsUs = record.ptsUs,
                            offset = record.offset,
                        )
                    )
                }
                if (record.ptsUs > lastPts) lastPts = record.ptsUs
                lastGood = raf.filePointer
            }
            if (raf.length() > lastGood) raf.setLength(lastGood)
            if (keyframes.isEmpty()) return@runCatching null
            RecordingIndex(
                endWallMs = header.startWallMs + (lastPts - header.basePtsUs).coerceAtLeast(0L) / 1000L,
                keyframes = keyframes,
            )
        }
    }.getOrNull()

    private fun cleanupLocked(dir: File) {
        val maxBytes = config.maxSizeMb.coerceAtLeast(1) * MB
        val minFree = config.minFreeMb.coerceAtLeast(0) * MB
        var total = segments.sumOf { it.sizeBytes } + (activeMeta?.sizeBytes ?: 0L)
        while (segments.isNotEmpty() && (total > maxBytes || dir.usableSpace < minFree)) {
            val oldest = segments.first()
            abortReaders(oldest)
            deleteSegmentFiles(oldest)
            segments.removeAt(0)
            total -= oldest.sizeBytes
            Log.i("Recording", "evict ${oldest.id} size=${oldest.sizeBytes}")
            onLog("录像空间回收：删除 ${oldest.id}（${oldest.sizeBytes / MB}MB）")
        }
        val activeSize = activeMeta?.sizeBytes ?: 0L
        if ((total > maxBytes || dir.usableSpace < minFree) && activeSize > 0) {
            lastError = "录像空间不足，无法继续录像"
            session?.requestStop()
        }
    }

    private fun abortReaders(segment: RecordingSegment) {
        for (reader in readers) {
            runCatching { reader.onSegmentDeleted(segment) }
        }
    }

    private fun deleteSegmentFiles(segment: RecordingSegment) {
        segment.deleted = true
        val file = File(segment.path)
        runCatching { File(file.parentFile, file.nameWithoutExtension + ".idx").delete() }
        runCatching { file.delete() }
    }

    /** 写入线程每秒调用，及时按容量/剩余空间回收，避免写到磁盘满才失败。 */
    internal fun enforceLimits() {
        synchronized(lock) {
            cleanupLocked(dataDirInternal())
        }
    }

    private fun dataDirInternal(): File = synchronized(lock) { dirFor(config.directory) }

    internal fun stopSelfForError(error: String) {
        synchronized(lock) {
            lastError = error
            session?.requestStop()
        }
    }
}

private class RecordingSession(
    private val manager: RecordingManager,
    private val hub: StreamHub,
    private val dir: File,
    private val config: RecordingConfig,
    private val type: String,
) : FrameSink {
    private val queue = ArrayBlockingQueue<EncodedFrame>(256)
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var writer: SegmentWriter? = null
    private var rotatePending = false
    private var error: String? = null
    private var lastFlushAt = 0L
    private var lastMetaAt = 0L
    private var lastVideoConfig: VideoCodecConfig? = null
    private var lastAudioConfig: AudioCodecConfig? = null
    private val maxSegmentBytes: Long = max(64L * 1024 * 1024, config.maxSizeMb.coerceAtLeast(1) * 1024L * 1024L / 8)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        hub.addSink(this)
        hub.requestKeyFrame()
        thread = Thread(::loop, "cammer-recorder").apply { isDaemon = true; start() }
    }

    fun requestStop() {
        if (!running.getAndSet(false)) return
        runCatching { hub.removeSink(this) }
        thread?.interrupt()
    }

    fun stop() {
        if (!running.getAndSet(false)) {
            runCatching { thread?.join(3000) }
            return
        }
        runCatching { hub.removeSink(this) }
        thread?.interrupt()
        runCatching { thread?.join(3000) }
        thread = null
    }

    override fun onFrame(frame: EncodedFrame) {
        if (!running.get()) return
        if (!queue.offer(frame)) {
            error = "录像写入队列已满"
            requestStop()
        }
    }

    private fun loop() {
        try {
            while (running.get()) {
                val frame = try {
                    queue.poll(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue
                handle(frame)
            }
        } catch (t: Throwable) {
            error = "录像失败: ${t.message ?: t.javaClass.simpleName}"
        } finally {
            finish()
            runCatching { hub.removeSink(this) }
            manager.onSessionFinished(error)
        }
    }

    private fun handle(frame: EncodedFrame) {
        if (frame.track == TrackType.VIDEO) {
            if (!frame.isKeyFrame) {
                if (writer == null) return
            } else {
                if (writer == null) {
                    startWriter(frame)
                } else if (rotatePending || videoChanged() || audioChanged()) {
                    rotate(frame)
                }
            }
        }
        val w = writer ?: return
        if (frame.track == TrackType.AUDIO && !w.header.hasAudio) return
        if (!w.write(frame)) {
            Log.e("Recording", "session write false closed=${w.isClosed} kind=${frame.track} pts=${frame.ptsUs}")
            error = "录像写入失败"
            requestStop()
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastFlushAt >= 1000) {
            lastFlushAt = now
            w.flush()
            manager.enforceLimits()
        }
        if (now - lastMetaAt >= 1000) {
            lastMetaAt = now
            manager.onActiveMeta(w.snapshot())
        }
        if (!rotatePending &&
            (w.durationMs >= config.segmentSeconds.coerceAtLeast(10) * 1000L ||
                w.sizeBytes >= maxSegmentBytes)
        ) {
            Log.i("Recording", "rotate pending duration=${w.durationMs} size=${w.sizeBytes}")
            rotatePending = true
        }
    }

    private fun startWriter(keyframe: EncodedFrame) {
        val video = hub.videoConfig ?: return
        val audio = hub.audioConfig
        lastVideoConfig = video
        lastAudioConfig = audio
        val header = RecordingHeader(
            startWallMs = System.currentTimeMillis(),
            basePtsUs = keyframe.ptsUs,
            width = video.width,
            height = video.height,
            fps = video.fps,
            sps = video.sps.copyOf(),
            pps = video.pps.copyOf(),
            audioSampleRate = audio?.sampleRate ?: 0,
            channels = audio?.channels ?: 0,
            asc = audio?.audioSpecificConfig?.copyOf(),
            type = type,
        )
        val name = "rec_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".rec"
        val f = uniqueFile(name)
        writer = SegmentWriter(f, header) { meta -> manager.onActiveMeta(meta) }
    }

    private fun rotate(nextKeyframe: EncodedFrame) {
        Log.i(
            "Recording",
            "rotate videoChanged=${videoChanged()} audioChanged=${audioChanged()} " +
                "pending=$rotatePending",
        )
        val old = writer
        writer = null
        if (old != null) {
            val segment = old.close("rotate")
            if (segment != null) manager.addSegment(segment)
        }
        rotatePending = false
        lastVideoConfig = null
        lastAudioConfig = null
        startWriter(nextKeyframe)
    }

    private fun videoChanged(): Boolean {
        val current = hub.videoConfig ?: return false
        val old = lastVideoConfig ?: return true
        return current.width != old.width || current.height != old.height ||
            !current.sps.contentEquals(old.sps) || !current.pps.contentEquals(old.pps)
    }

    private fun audioChanged(): Boolean {
        val current = hub.audioConfig
        val old = lastAudioConfig
        if (current == null && old == null) return false
        if (current == null || old == null) return true
        return current.sampleRate != old.sampleRate || current.channels != old.channels ||
            !current.audioSpecificConfig.contentEquals(old.audioSpecificConfig)
    }

    private fun uniqueFile(name: String): File {
        var f = File(dir, name)
        var n = 1
        while (f.exists()) {
            f = File(dir, name.removeSuffix(".rec") + "_$n.rec")
            n++
        }
        return f
    }

    private fun finish() {
        val old = writer
        writer = null
        if (old != null) {
            val segment = old.close("rotate")
            if (segment != null) manager.addSegment(segment)
        }
    }
}
