package top.lizhixing.cammerphone.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingMergeTest {

    private val base = 1_790_000_000_000L
    private val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x64)
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xEE.toByte())
    private val asc = byteArrayOf(0x12, 0x08)

    private fun segment(
        id: String,
        offsetMs: Long,
        durationMs: Long = 60_000L,
        sizeBytes: Long = 1_000L,
        width: Int = 1280,
        height: Int = 720,
        fps: Int = 30,
        spsBytes: ByteArray = sps,
        ppsBytes: ByteArray = pps,
        hasAudio: Boolean = true,
        sampleRate: Int = 16_000,
        channels: Int = 1,
        ascBytes: ByteArray? = asc,
        type: String = "manual",
    ) = RecordingSegment(
        id = id,
        path = "/data/recordings/$id.rec",
        startWallMs = base + offsetMs,
        endWallMs = base + offsetMs + durationMs,
        sizeBytes = sizeBytes,
        hasAudio = hasAudio,
        width = width,
        height = height,
        fps = fps,
        sps = spsBytes,
        pps = ppsBytes,
        audioSampleRate = sampleRate,
        audioChannels = channels,
        audioAsc = ascBytes,
        type = type,
    )

    @Test
    fun `contiguous segments with same encoding merge into one logical recording`() {
        val merged = RecordingMerge.merge(
            listOf(
                segment("rec_a", 0, durationMs = 60_000L, sizeBytes = 1_000L),
                segment("rec_b", 60_000, durationMs = 60_000L, sizeBytes = 2_000L),
                segment("rec_c", 120_010, durationMs = 30_000L, sizeBytes = 500L),
            )
        )
        assertEquals(1, merged.size)
        val r = merged.single()
        assertEquals("rec_a", r.id)
        assertEquals(base, r.startWallMs)
        assertEquals(base + 150_010L, r.endWallMs)
        assertEquals(3_500L, r.sizeBytes)
        assertEquals("manual", r.type)
        assertTrue(r.keyframes.isEmpty())
    }

    @Test
    fun `gap larger than tolerance splits recording`() {
        val limit = RecordingMerge.MAX_MERGE_GAP_MS
        val merged = RecordingMerge.merge(
            listOf(
                segment("a", 0, durationMs = 60_000L),
                segment("b", 60_000 + limit + 1, durationMs = 10_000L),
            )
        )
        assertEquals(2, merged.size)
        assertEquals(listOf("a", "b"), merged.map { it.id })
        assertEquals(base + 60_000L, merged[0].endWallMs)
        assertEquals(base + 60_000L + limit + 1, merged[1].startWallMs)
        assertEquals(base + 60_000L + limit + 1 + 10_000L, merged[1].endWallMs)
    }

    @Test
    fun `encoding differences split recording`() {
        val variants = mapOf(
            "resolution" to segment("b", 60_000, width = 1920, height = 1080),
            "fps" to segment("b", 60_000, fps = 25),
            "sps" to segment("b", 60_000, spsBytes = sps + 0x01.toByte()),
            "pps" to segment("b", 60_000, ppsBytes = pps + 0x01.toByte()),
            "audio" to segment("b", 60_000, hasAudio = false, sampleRate = 0, channels = 0, ascBytes = null),
            "audio rate" to segment("b", 60_000, sampleRate = 48_000),
            "audio channels" to segment("b", 60_000, channels = 2),
            "audio asc" to segment("b", 60_000, ascBytes = byteArrayOf(0x11, 0x90.toByte())),
        )
        variants.forEach { (name, second) ->
            val merged = RecordingMerge.merge(listOf(segment("a", 0), second))
            assertEquals("$name should split", 2, merged.size)
            assertEquals(listOf("a", "b"), merged.map { it.id })
        }
    }

    @Test
    fun `contiguous segments with only type different still merge`() {
        val merged = RecordingMerge.merge(
            listOf(
                segment("a", 0, type = "manual"),
                segment("b", 60_000, type = "time"),
            )
        )
        assertEquals(1, merged.size)
        assertEquals("manual", merged.single().type)
    }

    @Test
    fun `unsorted input is sorted and invalid zero duration ignored`() {
        val merged = RecordingMerge.merge(
            listOf(
                segment("c", 120_000, durationMs = 20_000L),
                segment("bad", 10_000, durationMs = 0L),
                segment("b", 60_000),
                segment("a", 0),
            )
        )
        assertEquals(1, merged.size)
        assertEquals("a", merged.single().id)
        assertEquals(base, merged.single().startWallMs)
        assertEquals(base + 140_000L, merged.single().endWallMs)
    }
}
