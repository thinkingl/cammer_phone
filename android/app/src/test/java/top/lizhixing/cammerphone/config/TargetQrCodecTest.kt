package top.lizhixing.cammerphone.config

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetQrCodecTest {

    private fun assertError(result: TargetQrResult, contains: String) {
        assertTrue("expected Error but was $result", result is TargetQrResult.Error)
        val message = (result as TargetQrResult.Error).message
        assertTrue("message '$message' should contain '$contains'", message.contains(contains))
    }

    private fun decodeOk(raw: String): PushTarget {
        val result = TargetQrCodec.decode(raw)
        assertTrue("expected Success but was $result", result is TargetQrResult.Success)
        return (result as TargetQrResult.Success).target
    }

    @Test
    fun `gb28181 full target round trips all config fields`() {
        val gb = GbConfig(
            platformIp = "172.16.240.76",
            platformPort = 33002,
            platformId = "32000000002000000000",
            sipDomain = "3200000000",
            deviceId = "32000000001120000046",
            channelId = "32000000001320000203",
            alarmChannelId = "32000000001340001381",
            password = "Camapp2026",
            username = "camapp-test2",
            transport = GbTransport.TCP,
            deviceName = "车间入口-手机",
            manufacturer = "Acme",
            model = "IPC-1",
            firmware = "1.2.3",
            heartbeatSec = 30,
            rtpMtu = 1100,
        )
        val target = PushTarget(
            id = "local-id",
            name = "车间入口",
            protocol = TargetProtocol.GB28181,
            gb = gb,
            enabled = false,
        )
        val payload = TargetQrCodec.encode(target)
        val root = JSONObject(payload)
        assertEquals(TargetQrCodec.SCHEMA, root.getString("schema"))
        assertEquals(1, root.getInt("version"))
        assertEquals("gb28181", root.getJSONObject("target").getString("protocol"))
        // 本地 id 不写进二维码
        assertFalse(root.getJSONObject("target").has("id"))

        val decoded = decodeOk(payload)
        assertFalse(decoded.enabled)
        assertEquals("车间入口", decoded.name)
        assertEquals(TargetProtocol.GB28181, decoded.protocol)
        assertEquals(gb, decoded.gb)
        assertNotNull(decoded.id)
        assertTrue(decoded.id != "local-id")
    }

    @Test
    fun `rtsp target encodes and decodes`() {
        val target = PushTarget(
            name = "x-media 主推",
            protocol = TargetProtocol.RTSP_PUSH,
            url = "rtsp://192.168.88.102:5544/cammer_phone",
            enabled = true,
        )
        val payload = TargetQrCodec.encode(target)
        assertEquals(
            "rtsp_push",
            JSONObject(payload).getJSONObject("target").getString("protocol"),
        )
        val decoded = decodeOk(payload)
        assertEquals(target.name, decoded.name)
        assertEquals(TargetProtocol.RTSP_PUSH, decoded.protocol)
        assertEquals(target.url, decoded.url)
        assertTrue(decoded.enabled)
    }

    @Test
    fun `minimal configs use documented defaults`() {
        val gbPayload = """
            {
              "schema": "cammerphone.target",
              "version": 1,
              "target": {
                "protocol": "gb28181",
                "config": {
                  "platformIp": "10.0.0.1",
                  "platformPort": 5060,
                  "platformId": "32000000002000000000",
                  "sipDomain": "3200000000",
                  "deviceId": "32000000001120000046",
                  "channelId": "32000000001320000203",
                  "password": "secret"
                }
              }
            }
        """.trimIndent()
        val gb = decodeOk(gbPayload)
        assertEquals("GB28181", gb.name)
        assertTrue(gb.enabled)
        assertEquals("", gb.gb.alarmChannelId)
        assertEquals("", gb.gb.username)
        assertEquals("", gb.gb.deviceName)
        assertEquals(GbTransport.UDP, gb.gb.transport)
        assertEquals(GbConfig().manufacturer, gb.gb.manufacturer)
        assertEquals(GbConfig().model, gb.gb.model)
        assertEquals(GbConfig().firmware, gb.gb.firmware)
        assertEquals(60, gb.gb.heartbeatSec)
        assertEquals(1200, gb.gb.rtpMtu)

        val rtsp = decodeOk(
            """{"schema":"cammerphone.target","version":1,"target":{"protocol":"rtsp_push","config":{"url":"rtsp://10.0.0.2/live"}}}""",
        )
        assertEquals("RTSP 推流", rtsp.name)
        assertTrue(rtsp.enabled)
        assertEquals("rtsp://10.0.0.2/live", rtsp.url)
    }

    @Test
    fun `accepts kdm style payload with numeric strings and lowercase transport`() {
        val payload = """
            {
              "schema": "cammerphone.target",
              "version": 1,
              "target": {
                "name": "camapp-test2",
                "protocol": "GB28181",
                "config": {
                  "platformIp": "172.16.240.76",
                  "platformPort": "33002",
                  "platformId": "32000000002000000000",
                  "sipDomain": "3200000000",
                  "deviceId": "32000000001120000046",
                  "channelId": "32000000001320000203",
                  "alarmChannelId": "32000000001340001381",
                  "username": "camapp-test2",
                  "password": "Camapp2026",
                  "transport": "udp",
                  "deviceName": "camapp-test2",
                  "heartbeatSec": "30",
                  "rtpMtu": "1100"
                }
              }
            }
        """.trimIndent()
        val decoded = decodeOk(payload)
        assertEquals(TargetProtocol.GB28181, decoded.protocol)
        assertEquals(33002, decoded.gb.platformPort)
        assertEquals(GbTransport.UDP, decoded.gb.transport)
        assertEquals(30, decoded.gb.heartbeatSec)
        assertEquals(1100, decoded.gb.rtpMtu)
    }

    @Test
    fun `rejects malformed or unsupported payloads`() {
        assertError(TargetQrCodec.decode(""), "为空")
        assertError(TargetQrCodec.decode("not json"), "JSON")
        assertError(
            TargetQrCodec.decode("""{"schema":"other","version":1,"target":{}}"""),
            "类型",
        )
        assertError(
            TargetQrCodec.decode("""{"schema":"cammerphone.target","version":2,"target":{}}"""),
            "版本",
        )
        assertError(
            TargetQrCodec.decode("""{"schema":"cammerphone.target","version":1,"target":{"protocol":"onvif","config":{}}}"""),
            "不支持协议",
        )
        assertError(
            TargetQrCodec.decode("""{"schema":"cammerphone.target","version":1,"target":{"protocol":"rtsp_push","config":{"url":"http://x/y"}}}"""),
            "rtsp://",
        )
        assertError(
            TargetQrCodec.decode("""{"schema":"cammerphone.target","version":1,"target":{"protocol":"rtsp_push","config":{}}}"""),
            "target.config.url",
        )
        val gbBase = mutableMapOf(
            "platformIp" to "10.0.0.1",
            "platformPort" to 5060,
            "platformId" to "32000000002000000000",
            "sipDomain" to "3200000000",
            "deviceId" to "32000000001120000046",
            "channelId" to "32000000001320000203",
            "password" to "secret",
        )
        fun gbJson(overrides: Map<String, Any?>, remove: String? = null): String {
            val config = JSONObject()
            gbBase.forEach { (k, v) -> config.put(k, v) }
            overrides.forEach { (k, v) -> if (v == null) config.remove(k) else config.put(k, v) }
            if (remove != null) config.remove(remove)
            return JSONObject().apply {
                put("schema", "cammerphone.target")
                put("version", 1)
                put("target", JSONObject().apply {
                    put("protocol", "gb28181")
                    put("config", config)
                })
            }.toString()
        }
        assertError(TargetQrCodec.decode(gbJson(emptyMap(), remove = "platformIp")), "platformIp")
        assertError(TargetQrCodec.decode(gbJson(emptyMap(), remove = "password")), "password")
        assertError(TargetQrCodec.decode(gbJson(mapOf("platformPort" to 70000))), "范围")
        assertError(TargetQrCodec.decode(gbJson(mapOf("transport" to "SCTP"))), "UDP 或 TCP")
        assertError(TargetQrCodec.decode(gbJson(mapOf("heartbeatSec" to 0))), "范围")
        assertError(TargetQrCodec.decode(gbJson(mapOf("rtpMtu" to 100))), "范围")
        assertError(TargetQrCodec.decode(gbJson(mapOf("platformPort" to 50.5))), "整数")
        assertError(TargetQrCodec.decode(gbJson(mapOf("platformIp" to "10.0.0.1 evil"))), "空白")
    }

    @Test
    fun `detects duplicates by protocol identity`() {
        val gbA = PushTarget(
            name = "A",
            protocol = TargetProtocol.GB28181,
            gb = GbConfig(platformIp = "10.0.0.1", platformPort = 5060, deviceId = "dev1", channelId = "ch1"),
        )
        val gbB = gbA.copy(
            id = "other",
            name = "B",
            gb = gbA.gb.copy(deviceName = "another", password = "x"),
        )
        val gbC = gbA.copy(
            id = "other2",
            gb = gbA.gb.copy(platformPort = 5061),
        )
        assertTrue(TargetQrCodec.isDuplicate(gbA, gbB))
        assertFalse(TargetQrCodec.isDuplicate(gbA, gbC))
        assertEquals(gbA, TargetQrCodec.findDuplicate(listOf(gbA, gbC), gbB))

        val rtspA = PushTarget(protocol = TargetProtocol.RTSP_PUSH, url = "rtsp://10.0.0.2/live")
        val rtspB = PushTarget(protocol = TargetProtocol.RTSP_PUSH, url = "rtsp://10.0.0.2/live")
        val rtspC = PushTarget(protocol = TargetProtocol.RTSP_PUSH, url = "rtsp://10.0.0.2/other")
        assertTrue(TargetQrCodec.isDuplicate(rtspA, rtspB))
        assertFalse(TargetQrCodec.isDuplicate(rtspA, rtspC))
        assertFalse(TargetQrCodec.isDuplicate(gbA, rtspB))
    }
}
