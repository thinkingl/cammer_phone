package top.lizhixing.cammerphone.protocol.gb28181

import top.lizhixing.cammerphone.recording.RecordingSegment
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 平台 RecordInfo 查询参数（GB/T 28181-2022 A.2.4.5）。 */
data class RecordInfoQuery(
    val sn: String,
    val deviceId: String,
    val startTimeText: String?,
    val endTimeText: String?,
    val type: String?,
    val filePath: String?,
    val address: String?,
    val secrecy: String?,
    val recorderId: String?,
    val indistinctQuery: String?,
    val streamNumber: String?,
    val alarmMethod: String?,
    val alarmType: String?,
)

data class RecordInfoPage(
    val xml: String,
    val itemCount: Int,
    val total: Int,
    val pageIndex: Int,
    val pageCount: Int,
)

/**
 * RecordInfo 查询解析、过滤与分页响应，纯逻辑实现，便于单元测试。
 * 规范响应按 MESSAGE 分页返回：同一 SN，SumNum 为总条数，RecordList/@Num 为本页条数；
 * 无结果时不携带 RecordList（GB/T 28181-2022 A.2.6.7 / 附录 M）。
 */
object RecordInfoProtocol {
    /** 单个 MESSAGE 的 Item 数上限（参考 x-media 与平台兼容实现）。 */
    const val PAGE_SIZE = 10

    /**
     * 单个 MESSAGE 的 XML 正文字节上限。按常见字段长度每页约 2 条，使整个 SIP UDP
     * 报文尽量不超过 MTU，避免列表过大时 IP 分片被网络丢弃；超大单条仍单独成页发送。
     */
    const val MAX_PAGE_BYTES = 1300

    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { isLenient = false }
    }

    private fun tag(xml: String, name: String): String? =
        Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.getOrNull(1)?.trim()

    fun parseQuery(body: String): RecordInfoQuery = RecordInfoQuery(
        sn = tag(body, "SN").orEmpty(),
        deviceId = tag(body, "DeviceID").orEmpty().substringBefore("@").trim(),
        startTimeText = tag(body, "StartTime"),
        endTimeText = tag(body, "EndTime"),
        type = tag(body, "Type"),
        filePath = tag(body, "FilePath"),
        address = tag(body, "Address"),
        secrecy = tag(body, "Secrecy"),
        recorderId = tag(body, "RecorderID"),
        indistinctQuery = tag(body, "IndistinctQuery"),
        streamNumber = tag(body, "StreamNumber"),
        alarmMethod = tag(body, "AlarmMethod"),
        alarmType = tag(body, "AlarmType"),
    )

    fun parseTime(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return runCatching { timeFormat.get()!!.parse(value.trim())?.time }.getOrNull()
    }

    fun formatTime(ms: Long): String = timeFormat.get()!!.format(Date(ms))

    fun xml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    /**
     * 按规范可选的查询条件过滤：Type/FilePath/Address/Secrecy/RecorderID/StreamNumber。
     * 查询未带的字段不参与过滤；本机只录像主码流（StreamNumber=0）。
     */
    fun filterRecords(
        segments: List<RecordingSegment>,
        query: RecordInfoQuery,
        type: String,
        localIp: String,
        recorderId: String,
    ): List<RecordingSegment> {
        val stream = query.streamNumber?.trim().orEmpty()
        if (stream.isNotBlank() && stream != "0") return emptyList()
        val normalizedType = type.trim().lowercase(Locale.US).ifBlank { "all" }
        val filePath = query.filePath?.trim().orEmpty()
        val address = query.address?.trim().orEmpty()
        val secrecy = query.secrecy?.trim()
        val queryRecorder = query.recorderId?.trim().orEmpty()
        return segments.filter { r ->
            val typeOk = normalizedType == "all" || r.type.equals(normalizedType, ignoreCase = true)
            val pathOk = filePath.isBlank() ||
                r.id == filePath || r.path == filePath || r.path.endsWith("/$filePath")
            // 规范：Address 支持不完全查询（查询值可为录像地址的一部分）
            val addressOk = address.isBlank() || localIp.contains(address, ignoreCase = true)
            val secrecyOk = secrecy.isNullOrBlank() || secrecy == "0"
            val recorderOk = queryRecorder.isBlank() || queryRecorder == recorderId
            typeOk && pathOk && addressOk && secrecyOk && recorderOk && r.endWallMs > r.startWallMs
        }
    }

    /**
     * 生成一页或多页 RecordInfo 响应 XML。
     * 空结果返回一页 SumNum=0、不携带 RecordList；多页时同一 SN、SumNum 为总条数。
     * [responseDeviceId] 回显查询的 DeviceID（未带时用通道 ID），
     * [itemDeviceId] 为记录条目的通道 ID，[recordLocation] 为存储录像的设备编码。
     */
    fun buildPages(
        records: List<RecordingSegment>,
        sn: String,
        responseDeviceId: String,
        itemDeviceId: String,
        deviceName: String,
        recorderId: String,
        localIp: String,
        pageSize: Int = PAGE_SIZE,
        maxPageBytes: Int = MAX_PAGE_BYTES,
        recordLocation: String = recorderId,
    ): List<RecordInfoPage> {
        val safePageSize = pageSize.coerceAtLeast(1)
        val safeMaxBytes = maxPageBytes.coerceAtLeast(256)
        val total = records.size
        // 字段顺序遵循 GB/T 28181-2022 A.2.1.10 itemFileType：
        // DeviceID, Name, FilePath, Address, StartTime, EndTime, Secrecy, Type,
        // RecorderID, FileSize, RecordLocation, StreamNumber。
        val itemXml = records.map { r ->
            val start = formatTime(r.startWallMs)
            val end = formatTime(r.endWallMs)
            "<Item><DeviceID>${xml(itemDeviceId)}</DeviceID>" +
                "<Name>${xml(r.id)}</Name>" +
                "<FilePath>${xml(r.id)}</FilePath>" +
                "<Address>${xml(localIp)}</Address>" +
                "<StartTime>$start</StartTime><EndTime>$end</EndTime>" +
                "<Secrecy>0</Secrecy>" +
                "<Type>${xml(r.type.ifBlank { "time" })}</Type>" +
                "<RecorderID>${xml(recorderId)}</RecorderID>" +
                "<FileSize>${r.sizeBytes}</FileSize>" +
                "<RecordLocation>${xml(recordLocation)}</RecordLocation>" +
                "<StreamNumber>0</StreamNumber></Item>"
        }
        fun makeXml(items: List<String>): String {
            val recordList = if (items.isEmpty()) {
                ""
            } else {
                "<RecordList Num=\"${items.size}\">${items.joinToString("")}</RecordList>"
            }
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
                "<Response><CmdType>RecordInfo</CmdType><SN>${xml(sn)}</SN>" +
                "<DeviceID>${xml(responseDeviceId)}</DeviceID><Name>${xml(deviceName)}</Name>" +
                "<SumNum>$total</SumNum>$recordList</Response>"
        }

        val chunks = ArrayList<List<String>>()
        if (itemXml.isEmpty()) {
            chunks.add(emptyList())
        } else {
            var current = ArrayList<String>()
            for (item in itemXml) {
                val candidate = current + item
                val tooMany = candidate.size > safePageSize
                val tooLarge = makeXml(candidate).toByteArray(Charsets.UTF_8).size > safeMaxBytes
                if (current.isNotEmpty() && (tooMany || tooLarge)) {
                    chunks.add(current)
                    current = arrayListOf(item)
                } else {
                    current.add(item)
                }
            }
            if (current.isNotEmpty()) chunks.add(current)
        }
        return chunks.mapIndexed { index, chunk ->
            RecordInfoPage(
                xml = makeXml(chunk),
                itemCount = chunk.size,
                total = total,
                pageIndex = index + 1,
                pageCount = chunks.size,
            )
        }
    }
}
