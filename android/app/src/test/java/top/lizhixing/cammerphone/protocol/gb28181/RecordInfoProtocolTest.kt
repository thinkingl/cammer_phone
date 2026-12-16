package top.lizhixing.cammerphone.protocol.gb28181

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.lizhixing.cammerphone.recording.RecordingSegment

class RecordInfoProtocolTest {

    private val base = 1_790_000_000_000L

    private fun segment(
        id: String,
        offsetMs: Long,
        durationMs: Long = 60_000L,
        type: String = "manual",
        path: String = "/data/recordings/$id.rec",
    ) = RecordingSegment(
        id = id,
        path = path,
        startWallMs = base + offsetMs,
        endWallMs = base + offsetMs + durationMs,
        sizeBytes = 1024L,
        hasAudio = true,
        width = 1280,
        height = 720,
        type = type,
    )

    @Test
    fun `parses full RecordInfo query including optional filters`() {
        val body = """
            <Query>
              <CmdType>RecordInfo</CmdType>
              <SN>123</SN>
              <DeviceID>32000000001320000204</DeviceID>
              <StartTime>2026-12-15T00:00:00</StartTime>
              <EndTime>2026-12-15T23:59:59</EndTime>
              <FilePath>rec_20261215_120000_000</FilePath>
              <Address>192.168.88.103</Address>
              <Secrecy>0</Secrecy>
              <Type>time</Type>
              <RecorderID>32000000001120000048</RecorderID>
              <IndistinctQuery>1</IndistinctQuery>
              <StreamNumber>0</StreamNumber>
              <AlarmMethod>2</AlarmMethod>
              <AlarmType>1</AlarmType>
            </Query>
        """.trimIndent()
        val q = RecordInfoProtocol.parseQuery(body)
        assertEquals("123", q.sn)
        assertEquals("32000000001320000204", q.deviceId)
        assertEquals("2026-12-15T00:00:00", q.startTimeText)
        assertEquals("2026-12-15T23:59:59", q.endTimeText)
        assertEquals("time", q.type)
        assertEquals("rec_20261215_120000_000", q.filePath)
        assertEquals("192.168.88.103", q.address)
        assertEquals("0", q.secrecy)
        assertEquals("32000000001120000048", q.recorderId)
        assertEquals("1", q.indistinctQuery)
        assertEquals("0", q.streamNumber)
        assertEquals("2", q.alarmMethod)
        assertEquals("1", q.alarmType)
    }

    @Test
    fun `parses DeviceID with at suffix and trims values`() {
        val q = RecordInfoProtocol.parseQuery(
            "<Query><SN> 9 </SN><DeviceID> 32000000001320000204@3200000000 </DeviceID></Query>"
        )
        assertEquals("9", q.sn)
        assertEquals("32000000001320000204", q.deviceId)
        assertNull(q.startTimeText)
    }

    @Test
    fun `parseTime accepts standard time and rejects invalid`() {
        val ms = RecordInfoProtocol.parseTime("2026-12-15T12:00:00")
        assertEquals("2026-12-15T12:00:00", RecordInfoProtocol.formatTime(ms!!))
        assertNull(RecordInfoProtocol.parseTime("not-a-time"))
        assertNull(RecordInfoProtocol.parseTime("2026-12-15 12:00:00"))
        assertNull(RecordInfoProtocol.parseTime(""))
        assertNull(RecordInfoProtocol.parseTime(null))
    }

    @Test
    fun `filters by type`() {
        val list = listOf(
            segment("a", 0, type = "manual"),
            segment("b", 60_000, type = "time"),
            segment("c", 120_000, type = "manual"),
        )
        val q = RecordInfoProtocol.parseQuery("<Query><SN>1</SN></Query>")
        val all = RecordInfoProtocol.filterRecords(list, q, "all", "192.168.88.103", "32000000001120000048")
        assertEquals(list, all)
        val manual = RecordInfoProtocol.filterRecords(list, q, "manual", "192.168.88.103", "32000000001120000048")
        assertEquals(listOf("a", "c"), manual.map { it.id })
        val time = RecordInfoProtocol.filterRecords(list, q, "time", "192.168.88.103", "32000000001120000048")
        assertEquals(listOf("b"), time.map { it.id })
        val alarm = RecordInfoProtocol.filterRecords(list, q, "alarm", "192.168.88.103", "32000000001120000048")
        assertTrue(alarm.isEmpty())
        // 0 时长片段不返回
        val zero = listOf(segment("z", 0, durationMs = 0))
        assertTrue(RecordInfoProtocol.filterRecords(zero, q, "all", "192.168.88.103", "32000000001120000048").isEmpty())
    }

    @Test
    fun `optional filters filePath address secrecy and recorderId`() {
        val list = listOf(
            segment("rec_1", 0),
            segment("rec_2", 60_000),
        )
        val baseQuery = "<Query><SN>1</SN>%s</Query>"
        fun filter(extra: String) =
            RecordInfoProtocol.filterRecords(
                list,
                RecordInfoProtocol.parseQuery(baseQuery.format(extra)),
                "all",
                "192.168.88.103",
                "32000000001120000048",
            ).map { it.id }

        assertEquals(listOf("rec_1"), filter("<FilePath>rec_1</FilePath>"))
        assertEquals(listOf("rec_2"), filter("<FilePath>/data/recordings/rec_2.rec</FilePath>"))
        assertTrue(filter("<FilePath>missing</FilePath>").isEmpty())
        assertEquals(listOf("rec_1", "rec_2"), filter("<Address>192.168.88.103</Address>"))
        assertTrue(filter("<Address>10.0.0.1</Address>").isEmpty())
        // Address 支持不完全查询
        assertEquals(listOf("rec_1", "rec_2"), filter("<Address>192.168.88</Address>"))
        assertEquals(listOf("rec_1", "rec_2"), filter("<Secrecy>0</Secrecy>"))
        assertTrue(filter("<Secrecy>1</Secrecy>").isEmpty())
        assertEquals(listOf("rec_1", "rec_2"), filter("<RecorderID>32000000001120000048</RecorderID>"))
        assertTrue(filter("<RecorderID>999</RecorderID>").isEmpty())
        assertEquals(listOf("rec_1", "rec_2"), filter("<StreamNumber>0</StreamNumber>"))
        // 本机只录主码流，子码流查询返回空
        assertTrue(filter("<StreamNumber>1</StreamNumber>").isEmpty())
    }

    @Test
    fun `empty result is one valid empty page`() {
        val pages = RecordInfoProtocol.buildPages(
            records = emptyList(),
            sn = "77",
            responseDeviceId = "32000000001320000204",
            itemDeviceId = "32000000001320000204",
            deviceName = "平板",
            recorderId = "32000000001120000048",
            localIp = "192.168.88.176",
        )
        assertEquals(1, pages.size)
        val page = pages[0]
        assertEquals(0, page.itemCount)
        assertEquals(0, page.total)
        assertEquals(1, page.pageIndex)
        assertEquals(1, page.pageCount)
        assertTrue(page.xml.contains("<SN>77</SN>"))
        assertTrue(page.xml.contains("<DeviceID>32000000001320000204</DeviceID>"))
        assertTrue(page.xml.contains("<SumNum>0</SumNum>"))
        // 规范：无结果时不携带 RecordList
        assertFalse(page.xml.contains("<RecordList"))
        assertFalse(page.xml.contains("<Item>"))
        assertTrue(page.xml.endsWith("</Response>"))
    }

    @Test
    fun `pages large record list with same SN and total SumNum`() {
        val list = (0 until 25).map { segment("rec_%02d".format(it), it * 60_000L) }
        val pages = RecordInfoProtocol.buildPages(
            records = list,
            sn = "88",
            responseDeviceId = "channel-1",
            itemDeviceId = "channel-1",
            deviceName = "Cammer & <Test>",
            recorderId = "device-1",
            localIp = "192.168.88.176",
            pageSize = 10,
        )
        assertEquals(25, pages.sumOf { it.itemCount })
        assertEquals((1..pages.size).toList(), pages.map { it.pageIndex })
        assertEquals(List(pages.size) { pages.size }, pages.map { it.pageCount })
        assertTrue(pages.all { it.total == 25 })
        assertTrue(pages.all { it.itemCount <= 10 })
        assertTrue(pages.all { it.xml.toByteArray(Charsets.UTF_8).size <= RecordInfoProtocol.MAX_PAGE_BYTES })
        pages.forEachIndexed { idx, page ->
            assertTrue(page.xml.contains("<SN>88</SN>"))
            assertTrue(page.xml.contains("<SumNum>25</SumNum>"))
            assertTrue(page.xml.contains("<RecordList Num=\"${page.itemCount}\">"))
            assertTrue(page.xml.contains("<DeviceID>channel-1</DeviceID>"))
            assertTrue(page.xml.contains("<Name>Cammer &amp; &lt;Test&gt;</Name>"))
            assertTrue(page.xml.contains("<Secrecy>0</Secrecy>"))
            assertTrue(page.xml.contains("<Type>manual</Type>"))
            assertTrue(page.xml.contains("<RecorderID>device-1</RecorderID>"))
            assertTrue(page.xml.contains("<FileSize>1024</FileSize>"))
            assertTrue(page.xml.contains("<FilePath>rec_"))
            if (idx == 0) {
                assertTrue(page.xml.contains("<FilePath>rec_00</FilePath>"))
            }
        }
    }

    @Test
    fun `pages by item count when byte limit is high`() {
        val list = (0 until 25).map { segment("rec_%02d".format(it), it * 60_000L) }
        val pages = RecordInfoProtocol.buildPages(
            records = list,
            sn = "99",
            responseDeviceId = "ch",
            itemDeviceId = "ch",
            deviceName = "cam",
            recorderId = "dev",
            localIp = "192.168.88.176",
            pageSize = 10,
            maxPageBytes = 1_000_000,
        )
        assertEquals(listOf(10, 10, 5), pages.map { it.itemCount })
        assertEquals(listOf(3, 3, 3), pages.map { it.pageCount })
    }

    @Test
    fun `limits page xml bytes and sends single oversized item alone`() {
        val list = (0 until 15).map { segment("rec_%02d".format(it), it * 60_000L) }
        val pages = RecordInfoProtocol.buildPages(
            records = list,
            sn = "100",
            responseDeviceId = "ch",
            itemDeviceId = "ch",
            deviceName = "cam",
            recorderId = "dev",
            localIp = "192.168.88.176",
        )
        assertTrue(pages.size > 1)
        assertTrue(pages.all { it.itemCount <= RecordInfoProtocol.PAGE_SIZE })
        assertTrue(pages.all { it.xml.toByteArray(Charsets.UTF_8).size <= RecordInfoProtocol.MAX_PAGE_BYTES })
        assertEquals(15, pages.sumOf { it.itemCount })
        // 单条超大项仍单独成页
        val one = RecordInfoProtocol.buildPages(
            records = list.take(1),
            sn = "101",
            responseDeviceId = "ch",
            itemDeviceId = "ch",
            deviceName = "cam",
            recorderId = "dev",
            localIp = "192.168.88.176",
            maxPageBytes = 256,
        )
        assertEquals(1, one.size)
        assertEquals(1, one[0].itemCount)
    }

    @Test
    fun `item fields contain required RecordInfo values and escape xml`() {
        val list = listOf(
            segment("rec_&<\"'", 0, durationMs = 30_000L, type = "time"),
        )
        val body = RecordInfoProtocol.buildPages(
            records = list,
            sn = "1",
            responseDeviceId = "ch",
            itemDeviceId = "ch",
            deviceName = "cam",
            recorderId = "dev",
            localIp = "192.168.88.176",
        ).single().xml
        assertTrue(body.contains("<Name>rec_&amp;&lt;&quot;&apos;</Name>"))
        assertTrue(body.contains("<FilePath>rec_&amp;&lt;&quot;&apos;</FilePath>"))
        assertFalse(body.contains("<RecordID>"))
        assertTrue(body.contains("<Address>192.168.88.176</Address>"))
        assertTrue(body.contains("<StartTime>${RecordInfoProtocol.formatTime(base)}</StartTime>"))
        assertTrue(body.contains("<EndTime>${RecordInfoProtocol.formatTime(base + 30_000L)}</EndTime>"))
        assertTrue(body.contains("<Type>time</Type>"))
        assertTrue(body.contains("<RecorderID>dev</RecorderID>"))
        assertTrue(body.contains("<FileSize>1024</FileSize>"))
        assertTrue(body.contains("<RecordLocation>dev</RecordLocation>"))
        assertTrue(body.contains("<StreamNumber>0</StreamNumber>"))
        assertTrue(body.contains("<DeviceID>ch</DeviceID>"))
        assertTrue(body.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"))
    }

    @Test
    fun `item fields follow GB28181 itemFileType order`() {
        val body = RecordInfoProtocol.buildPages(
            records = listOf(segment("rec_order", 0, type = "time")),
            sn = "2",
            responseDeviceId = "ch",
            itemDeviceId = "ch",
            deviceName = "cam",
            recorderId = "dev",
            localIp = "192.168.88.176",
        ).single().xml
        val order = listOf(
            "DeviceID", "Name", "FilePath", "Address", "StartTime", "EndTime",
            "Secrecy", "Type", "RecorderID", "FileSize", "RecordLocation", "StreamNumber",
        )
        val positions = order.map { body.indexOf("<$it>") }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
    }
}
