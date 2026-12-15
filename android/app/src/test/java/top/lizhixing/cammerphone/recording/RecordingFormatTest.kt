package top.lizhixing.cammerphone.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.lizhixing.cammerphone.media.EncodedFrame
import top.lizhixing.cammerphone.media.TrackType
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

class RecordingFormatTest {
    private val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0x00, 0x1F)
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte())
    private val asc = byteArrayOf(0x12, 0x08)

    private fun header(start: Long, base: Long) = RecordingHeader(
        startWallMs = start,
        basePtsUs = base,
        width = 1280,
        height = 720,
        fps = 30,
        sps = sps,
        pps = pps,
        audioSampleRate = 16000,
        channels = 1,
        asc = asc,
        type = "manual",
    )

    private fun video(pts: Long, key: Boolean = false) =
        EncodedFrame(TrackType.VIDEO, byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41), pts, key)

    private fun audio(pts: Long) =
        EncodedFrame(TrackType.AUDIO, byteArrayOf(0x21, 0x10, 0x05), pts, true)

    @Test
    fun `segment roundtrip keeps header audio and keyframe index`() {
        val dir = Files.createTempDirectory("camrec").toFile()
        val file = File(dir, "rec_test.rec")
        val start = 1_790_000_000_000L
        val base = 10_000_000L
        val writer = SegmentWriter(file, header(start, base)) { }
        writer.write(video(base, key = true))
        writer.write(audio(base + 20_000))
        writer.write(video(base + 40_000, key = true))
        val segment = writer.close()
        assertNotNull(segment)
        segment!!
        assertEquals(2, segment.keyframes.size)
        assertTrue(segment.hasAudio)
        assertTrue(segment.sizeBytes > 0)
        assertTrue(File(dir, "rec_test.idx").exists())

        val index = RecordingFormat.readIndex(File(dir, "rec_test.idx"), header(start, base))
        assertNotNull(index)
        assertEquals(2, index!!.keyframes.size)

        SegmentReader(file, segment, index.keyframes).use { reader ->
            val frames = generateSequence { reader.readNext() }.toList()
            assertEquals(3, frames.size)
            assertEquals(TrackType.VIDEO, frames[0].track)
            assertTrue(frames[0].isKeyFrame)
            assertEquals(TrackType.AUDIO, frames[1].track)
        }
        dir.deleteRecursively()
    }

    @Test
    fun `seek finds keyframe at or before requested wall time`() {
        val dir = Files.createTempDirectory("camrec").toFile()
        val start = 1_790_000_000_000L
        val base = 0L
        val file = File(dir, "rec_seek.rec")
        val writer = SegmentWriter(file, header(start, base)) { }
        writer.write(video(0, key = true))
        writer.write(video(1_000_000))
        writer.write(video(2_000_000, key = true))
        writer.write(video(3_000_000))
        val segment = writer.close()!!
        // 2.5s -> keyframe at 2s
        SegmentReader(file, segment, segment.keyframes).use { reader ->
            assertTrue(reader.seekTo(start + 2500))
            val first = reader.readNext()!!
            assertEquals(TrackType.VIDEO, first.track)
            assertEquals(start + 2000, first.wallMs)
        }
        dir.deleteRecursively()
    }

    @Test
    fun `sequence reader crosses segment boundaries`() {
        val dir = Files.createTempDirectory("camrec").toFile()
        val start = 1_790_000_000_000L
        val s1File = File(dir, "rec_a.rec")
        val s1Writer = SegmentWriter(s1File, header(start, 0)) { }
        s1Writer.write(video(0, key = true))
        s1Writer.write(video(1_000_000))
        val s1 = s1Writer.close()!!
        val s2File = File(dir, "rec_b.rec")
        val s2Writer = SegmentWriter(s2File, header(start + 2000, 2_000_000)) { }
        s2Writer.write(video(2_000_000, key = true))
        s2Writer.write(video(3_000_000))
        val s2 = s2Writer.close()!!

        RecordingSequenceReader(listOf(s1, s2), start, start + 4000).use { reader ->
            val frames = generateSequence { reader.readNext() }.toList()
            assertEquals(4, frames.size)
            assertEquals(start, frames[0].wallMs)
            assertEquals(start + 3000, frames[3].wallMs)
        }
        dir.deleteRecursively()
    }

    @Test
    fun `audio before segment base or in video-only segment is ignored`() {
        val dir = Files.createTempDirectory("camrec").toFile()
        val file = File(dir, "rec_audio.rec")
        val start = 1_790_000_000_000L
        val base = 10_000_000L
        val header = RecordingHeader(
            startWallMs = start, basePtsUs = base,
            width = 1280, height = 720, fps = 30,
            sps = sps, pps = pps,
            audioSampleRate = 0, channels = 0, asc = null, type = "manual",
        )
        val writer = SegmentWriter(file, header) { }
        writer.write(video(base, key = true))
        // video-only 片段收到音频：忽略但继续
        assertTrue(writer.write(audio(base + 20_000)))
        // 有音频头的片段，早于 base 的音频也忽略
        val withAudio = SegmentWriter(File(dir, "rec_audio2.rec"), header.copy(
            audioSampleRate = 16000, channels = 1, asc = asc,
        )) { }
        withAudio.write(video(base, key = true))
        assertTrue(withAudio.write(audio(base - 20_000)))
        withAudio.write(audio(base + 20_000))
        val seg = withAudio.close()!!
        assertTrue(seg.hasAudio)
        dir.deleteRecursively()
    }

    @Test
    fun `truncated record tail is ignored`() {
        val dir = Files.createTempDirectory("camrec").toFile()
        val file = File(dir, "rec_cut.rec")
        val writer = SegmentWriter(file, header(0, 0)) { }
        writer.write(video(0, key = true))
        writer.write(video(1_000_000))
        writer.close()!!
        // 截掉最后 4 字节，模拟崩溃
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 4) }
        val seg = RecordingSegment(
            "rec_cut", file.absolutePath, 0, 0, file.length(), true, 1280, 720,
            type = "manual", keyframes = listOf(RecordingKeyframe(0, 0, 0))
        )
        SegmentReader(file, seg, seg.keyframes).use { reader ->
            val frames = generateSequence { reader.readNext() }.toList()
            assertEquals(1, frames.size)
        }
        dir.deleteRecursively()
    }
}
