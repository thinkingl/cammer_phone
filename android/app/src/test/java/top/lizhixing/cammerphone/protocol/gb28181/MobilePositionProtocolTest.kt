package top.lizhixing.cammerphone.protocol.gb28181

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class MobilePositionProtocolTest {

    @Test
    fun `detects MobilePosition by Event header or body CmdType`() {
        assertTrue(
            MobilePositionProtocol.isMobilePositionSubscribe("MobilePosition", ""),
        )
        assertTrue(
            MobilePositionProtocol.isMobilePositionSubscribe(
                "MobilePosition;id=1",
                "",
            ),
        )
        assertTrue(
            MobilePositionProtocol.isMobilePositionSubscribe(
                null,
                "<?xml version=\"1.0\"?><Query><CmdType>MobilePosition</CmdType></Query>",
            ),
        )
        assertFalse(
            MobilePositionProtocol.isMobilePositionSubscribe("Catalog", "<Query><CmdType>Catalog</CmdType></Query>"),
        )
        assertFalse(
            MobilePositionProtocol.isMobilePositionSubscribe(null, "<Query><CmdType>Alarm</CmdType></Query>"),
        )
        // 实测 KDM 平台 GPS 订阅的 Event 头写成 Catalog，正文 CmdType=MobilePosition
        assertTrue(
            MobilePositionProtocol.isMobilePositionSubscribe(
                "Catalog",
                "<Query><CmdType>MobilePosition</CmdType><SN>4</SN></Query>",
            ),
        )
        // 正文明确是 Catalog 时，即使 Event 头错误地写成 MobilePosition 也不按 GPS 处理
        assertFalse(
            MobilePositionProtocol.isMobilePositionSubscribe(
                "MobilePosition",
                "<Query><CmdType>Catalog</CmdType></Query>",
            ),
        )
    }

    @Test
    fun `parses subscribe interval device and expires defaults`() {
        val body = """
            <?xml version="1.0" encoding="GB2312"?>
            <Query>
              <CmdType>MobilePosition</CmdType>
              <SN>7</SN>
              <DeviceID>32000000001120000046</DeviceID>
              <Interval>10</Interval>
            </Query>
        """.trimIndent()
        val parsed = MobilePositionProtocol.parseSubscribe(body, "3600")
        assertEquals(7, parsed.sn)
        assertEquals("32000000001120000046", parsed.deviceId)
        assertEquals(10, parsed.intervalSec)
        assertEquals(3600, parsed.expiresSec)

        val defaults = MobilePositionProtocol.parseSubscribe("<Query><CmdType>MobilePosition</CmdType></Query>", null)
        assertNull(defaults.sn)
        assertNull(defaults.deviceId)
        assertEquals(5, defaults.intervalSec)
        assertEquals(3600, defaults.expiresSec)

        val invalid = MobilePositionProtocol.parseSubscribe(
            "<Query><CmdType>MobilePosition</CmdType><Interval>0</Interval></Query>",
            "0",
        )
        assertEquals(5, invalid.intervalSec)
        assertEquals(0, invalid.expiresSec)
    }

    @Test
    fun `builds subscribe response body`() {
        val xml = MobilePositionProtocol.buildSubscribeResponse(
            sn = 4,
            deviceId = "32000000001120000046",
            intervalSec = 5,
        )
        assertTrue(xml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"))
        assertTrue(xml.contains("<Response><CmdType>MobilePosition</CmdType><SN>4</SN>"))
        assertTrue(xml.contains("<DeviceID>32000000001120000046</DeviceID>"))
        assertTrue(xml.contains("<Interval>5</Interval><Result>OK</Result></Response>"))
    }

    @Test
    fun `builds 2022 notify xml with coordinates speed direction altitude`() {
        val fix = GpsFix(
            latitude = 31.1732146,
            longitude = 121.3893271,
            timeMs = 1797350400123L,
            speedKmh = 12.345,
            directionDeg = -15.0,
            altitudeMeters = 8.5,
            provider = "gps",
        )
        val xml = MobilePositionProtocol.buildNotify(
            sn = 42,
            deviceId = "32000000001120000046",
            reportTimeMs = 1797350402000L,
            fix = fix,
        )
        assertTrue(xml.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"))
        assertTrue(xml.contains("<CmdType>MobilePosition</CmdType>"))
        assertTrue(xml.contains("<SN>42</SN>"))
        assertTrue(xml.contains("<DeviceID>32000000001120000046</DeviceID>"))
        assertTrue(xml.contains("<Time>${MobilePositionProtocol.formatTime(1797350402000L)}</Time>"))
        assertTrue(xml.contains("<SumNum>1</SumNum><DeviceList Num=\"1\">"))
        assertTrue(xml.contains("<Item>"))
        assertTrue(xml.contains("<CaptureTime>${MobilePositionProtocol.formatTime(1797350400123L)}</CaptureTime>"))
        assertTrue(xml.contains("<Longitude>121.389327</Longitude>"))
        assertTrue(xml.contains("<Latitude>31.173215</Latitude>"))
        assertTrue(xml.contains("<Speed>12.35</Speed>"))
        assertTrue(xml.contains("<Direction>345.00</Direction>"))
        assertTrue(xml.contains("<Altitude>8.50</Altitude>"))
        assertTrue(xml.endsWith("</Item></DeviceList></Notify>"))
        // 无论默认 locale 如何，XML 坐标都不能带逗号
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val de = MobilePositionProtocol.buildNotify(1, "dev", 0L, fix)
            assertTrue(de.contains("<Longitude>121.389327</Longitude>"))
        } finally {
            Locale.setDefault(old)
        }
    }

    @Test
    fun `accepts valid coordinates and rejects invalid fixes`() {
        assertTrue(GpsFix(31.2, 121.4, 1L).valid)
        assertFalse(GpsFix(Double.NaN, 121.4, 1L).valid)
        assertFalse(GpsFix(91.0, 121.4, 1L).valid)
        assertFalse(GpsFix(-181.0, 0.0, 1L).valid)
        assertFalse(GpsFix(0.0, 0.0, 1L).valid)
    }
}
