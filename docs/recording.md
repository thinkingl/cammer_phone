# 本地录像与 GB28181 回放设计

- 状态：**已实现**
- 日期：2026-12-15
- 目标版本：下一版

## 1. 目标

1. 预览页增加录像开关按钮，运行中可独立开始/停止录像，不重启推流、不重连 RTSP/GB28181。
2. 配置增加录像路径、最大占用空间；在空间上限内循环覆盖最旧录像。
3. 录像同时保存 H.264 视频和 AAC 音频。
4. 录像支持 GB28181 的录像查询（RecordInfo）、历史回放（Playback INVITE）和 VCR 控制。
5. 录像本身与 GB28181 解耦：它是 StreamHub 上的独立消费者，多个 GB28181 服务器、未来 ONVIF 等目标共用同一份录像目录。
6. 超出能力或存在冲突的 GB 指令明确拒绝，并返回可解释的结果。

## 2. 非目标（v1）

- 不做转码/二次编码；只保存编码器输出的原始帧。
- 不做云存储、加密、远程删除。
- 不做复杂录像计划（按天/按星期/移动侦测）；v1 只有手动开关，预留 `autoStart` 配置。
- 不做 ONVIF 协议实现，只保证录像层接口可被 ONVIF 适配器复用。
- 不支持 GB 回放的 TCP 媒体（与当前实时点播一致，TCP 媒体 INVITE 返回 488）。
- 不做多摄像头同时录像；v1 录当前编码管线的一路流。

## 3. 总体架构

```text
Camera2 → GL(旋转/OSD) → H.264 + AAC 编码
                              │
                          StreamHub
                    ┌─────────┼──────────────┐
                    │         │              │
              RTSP 推流   GB 实时点播     RecordingSession (FrameSink)
                                              │
                                      SegmentWriter (.rec + .idx)
                                              │
                                      RecordingManager
                                   ┌──────────┼───────────┐
                              RecordingCatalog  Reader   Storage/Ring
                                   │          │
                         Gb28181Client(目标A/B) ── 协议适配 ──→ GbPlaybackSession
                                                              │
                                                        PsMuxer → RTP/PS
```

核心原则：

- **RecordingManager 不知道 SIP/GB28181**，只提供查询、读取、写入、容量管理。
- 每个 `Gb28181Client` 只是适配器：把 SIP/XML/SDP 翻译成 RecordingManager 的调用。
- 多个 GB 目标各自有 `deviceId/channelId`，但共用同一份录像目录和索引。
- 未来 ONVIF 适配器同样只需要实现 `GetRecordings / Replay / Control` 到 RecordingManager 的映射。

## 4. 录像数据来源

`StreamHub` 已经向所有 `FrameSink` 分发编码帧：

```kotlin
data class EncodedFrame(
    val track: TrackType,   // VIDEO / AUDIO
    val data: ByteArray,    // H.264 Annex-B 或 AAC raw
    val ptsUs: Long,
    val isKeyFrame: Boolean,
)
```

- 视频：H.264 Baseline，Annex-B；关键帧带 SPS/PPS（当前 encoder 已保证）。
- 音频：AAC-LC raw；`AudioCodecConfig.audioSpecificConfig` 提供 ASC。
- 配置：`VideoCodecConfig(sps, pps, width, height, fps)`、`AudioCodecConfig(asc, sampleRate, channels)`。
- 时间轴：视频/音频都使用现有推流 PTS（`PtsClock` 共享基准），录像不改写帧内容。
- 录像启动：等到下一个视频关键帧开始写；音频从该关键帧附近开始对齐，避免首帧无法解码。
- 无音频时：`.rec` 只有视频；GB 回放需要 `PsMuxer` 支持仅视频 PSM，不能继续声明一个不存在的音频 PID。
- 分辨率/码率/帧率切换：检测 `hub.videoConfig` 变化，关闭当前片段，等下一个关键帧开新片段。回放时按片段顺序读取，片段边界携带新的 SPS/PPS。

## 5. 存储格式

### 5.1 方案对比

| 方案 | 优点 | 问题 |
|---|---|---|
| MP4（MediaMuxer） | 标准、本地播放器直接播、未来导出方便 | moov 在结束时才写；进程被杀当前片段不可读；实时查询/回放当前片段困难；写入要 AVCC 转换 |
| 直接存 PS | GB 回放可直接发 | 格式偏 GB，未来 ONVIF/本地播放需要解 PS；索引/seek 需额外实现 |
| **append-only .rec + .idx（推荐）** | 写入简单、抗崩溃、当前片段立即可读、帧内容协议无关；GB 适配器实时转 PS | 自定义格式，本地播放需要导出工具；需要维护索引 |

**推荐：append-only `.rec` 片段 + 可选 `.idx` 索引。**

### 5.2 .rec 文件结构

片段文件：`rec_yyyyMMdd_HHmmss_SSS.rec`

文件头：

```text
magic     8 bytes  "CAMREC1\0"
version   u16      1
flags     u16      bit0=hasAudio
headerLen u32
header    UTF-8 JSON:
{
  "segmentStartWallMs": 1790000000000,
  "basePtsUs": 123456789,
  "video": {"codec":"h264","width":1280,"height":720,"fps":30,"sps":"<base64>","pps":"<base64>"},
  "audio": {"codec":"aac","sampleRate":16000,"channels":1,"asc":"<base64>"}
}
```

记录格式（连续追加）：

```text
type       u8    1=video, 2=audio
flags      u8    bit0=keyframe
reserved   u16
size       u32   payload length
ptsUs      i64   媒体时间戳（与写头/帧原始 PTS 一致）
payload    bytes H.264 Annex-B / AAC raw
```

- 每个片段第一帧必须是视频关键帧；`basePtsUs` 是该关键帧的 PTS。
- 墙面时间映射：`wallMs = segmentStartWallMs + (ptsUs - basePtsUs) / 1000`。
- 音频若早于首视频关键帧，丢弃或延迟到关键帧后写入；保证播放时从关键帧开始。
- 索引 `.idx`（可选缓存）：
  ```text
  header: magic "CAMIDX1\0", version
  entries: {wallMs, ptsUs, fileOffset, keyframe, track}
  ```
  正常结束时原子写 `.idx`（.tmp + rename）。没有 `.idx` 时可直接扫描 `.rec` 重建。

### 5.3 崩溃恢复

启动或开始录像前扫描目录：

1. 校验 magic/version/header；
2. 顺序读取记录，遇到不完整尾部直接截断（丢弃最后半条）；
3. 重新生成/校验 `.idx`；
4. 没有有效视频关键帧的空文件删除；
5. 把有效片段加入 `RecordingCatalog`，按时间排序；
6. 如果发现上次崩溃留下的非空片段，将其视为已结束片段（EndTime=最后有效帧时间）。

这样最多丢失最后一个未落盘的小尾部，不会丢整个文件。

### 5.4 按时间快速定位录像文件和帧

目标：给定任意墙面时间 `T`，在 O(log N + log K) 内找到片段和关键帧，不需要从头扫描整个录像目录。

#### 两级索引

```text
第一级：内存 Catalog（目录级）
  segments: 按 startWallMs 排序
  [ {id, startWallMs, endWallMs, basePtsUs, sizeBytes, path, hasAudio, ...}, ... ]

第二级：每个片段的 .idx（片段级）
  header: segment metadata
  entries: [ {wallMs, ptsUs, fileOffset, keyframe}, ... ] 按 wallMs 排序
           keyframe=true 的视频关键帧；可选每 N 帧一个 sync 点
```

- **Catalog** 在启动恢复时扫描目录生成，运行中随片段创建/关闭/删除维护，常驻内存。
- **.idx** 在片段关闭时原子写（tmp+rename）；正在写的片段在内存中维护同样结构的 keyframe 索引，写入线程每遇到关键帧就追加一条。
- 没有 `.idx` 或索引损坏时，顺序扫描 `.rec` 重建；索引只是加速，不是唯一数据源。
- 片段 header 里的 `segmentStartWallMs` 和 `basePtsUs` 定义时间映射：
  `wallMs = segmentStartWallMs + (ptsUs - basePtsUs) / 1000`。

#### 查询区间

平台查询 `[start, end]`：

1. 在 Catalog 的 `segments` 上二分，找到第一个 `endWallMs >= start` 的片段；
2. 向后遍历，直到 `startWallMs > end`；
3. 返回这些片段（片段与查询区间有重叠即返回）。

复杂度 `O(log N + K)`，`K` 是命中片段数。

#### 回放起点 / Seek 定位

给定目标时间 `T`：

1. 二分 Catalog，找到 `startWallMs <= T <= endWallMs` 的片段；
2. 在该片段的 `.idx` 中二分，找到 `wallMs <= T` 的最后一个 **关键帧** 条目；
3. `file.seek(keyframe.fileOffset)`，从该关键帧开始顺序读记录；
4. 视频从该关键帧开始发送；音频从该关键帧时间附近开始（允许少量提前/延后）；
5. 如果 `T` 落在 GOP 内部，实际回放会比 `T` 提前最多一个 GOP（默认 3s），这是为了首帧可解码；平台播放器通常接受从关键帧开始。

伪代码：

```kotlin
fun openAt(timeMs: Long): Reader {
    // 第一个 endWallMs >= timeMs 的片段；timeMs 落在片段间隙时从下一段开始
    val seg = catalog.firstSegmentEndingAfter(timeMs) ?: return notFound()
    val clipStart = maxOf(timeMs, seg.startWallMs)
    val idx = seg.keyframeIndex()          // 内存或 .idx
    val key = idx.floorKeyframe(clipStart) // 二分：<= clipStart 的最后一个关键帧
    val f = RandomAccessFile(seg.path, "r")
    f.seek(key.fileOffset)
    return Reader(f, clipStart = clipStart, firstKeyframe = key)
}
```

- 跨片段回放：`SequenceRecordingReader` 在当前片段读到 EOF 后，用 Catalog 二分找下一片段，打开并继续；片段间不重新编码，SPS/PPS/ASC 从新片段 header/关键帧获取。
- 当前正在写的片段：writer 在内存中维护 keyframe 索引，reader 可以读到“最后一条完整记录”为止；如果读到写入中的尾部，返回当前可用尾并等待/结束，不读取半条记录。
- Seek 到录像范围外：返回 `Error`；不自动 clamp，避免平台误以为已到目标位置（可以在日志里给出允许范围）。
- 如果目标时间落在两个片段之间的空隙（例如中途停止过录像），从下一片段开头开始；如果后面没有片段，返回 `Error`。
- 删除竞争：如果 reader 打开前片段已被删除，Catalog 已无该段，返回 not found；如果已打开后被回收，见 6.2 的“录像优先”策略，回放会收到结束通知。

#### 长时间录像的目录规模

按 60s 片段、8GB 上限、4K 12Mbps 估算约 90 个片段；内存 Catalog 很小。  
即使后续把上限提高到 1TB，Catalog 也只是数万条元数据，仍可用二分；`.idx` 只保存关键帧，3s GOP 下每分钟约 20 条，不随帧率线性膨胀。

## 6. 配置与存储管理

### 6.1 配置结构

```kotlin
data class RecordingConfig(
    /** 空 = 默认目录：App 外部文件目录/recordings */
    val directory: String = "",
    /** 最大占用空间（MB），超过后循环覆盖最旧片段 */
    val maxSizeMb: Int = 8192,
    /** 单片段时长（秒），到时间或大小阈值后切下一个关键帧 */
    val segmentSeconds: Int = 60,
    /** 至少保留的设备可用空间（MB），避免写满存储 */
    val minFreeMb: Int = 256,
    /** 开始推流时自动开始录像（可选，默认关） */
    val autoStart: Boolean = false,
)
```

- 默认路径：`context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)/recordings`。
- 自定义路径：校验绝对路径、可创建目录、可写测试文件；Android 10+ 受 scoped storage 限制，不可写时在 UI 明确报错。SAF 目录选择器留作后续增强。
- 占用空间：同时受 `maxSizeMb` 和 `minFreeMb` 约束；实际写入前检查磁盘剩余空间。
- 预计可录时长：`maxSizeMb * 8 / 当前配置码率`，在 UI 显示估算值。

### 6.2 循环覆盖

- `RecordingManager` 维护按开始时间排序的片段列表和总字节数。
- 切新片段时，如果 `totalBytes + 预计新片段 > maxSizeMb`，从最旧的片段开始删除，直到满足上限。
- **录像优先原则（评审决定）**：播放永远让位于录像。空间不足时即使片段正在被回放，也删除它；不能为了保播放而停止录像。
- 删除正在播放的片段时：
  1. 通知所有读取该片段的 `GbPlaybackSession`/其它 reader；
  2. reader 立即关闭该片段的文件描述符（重点：Linux 上只 `unlink` 不关闭 FD 不会释放磁盘块）；
  3. 删除 `.idx` 和 `.rec`，空间立即释放；
  4. 受影响的回放会话结束（GB 侧发送 BYE/结束 RTP），日志记录“录像空间回收，回放被中断”；
  5. 其它没有读该片段的回放继续，不受影响。
- v1 选择**终止受影响的回放会话**，不做“跳过被删片段继续播”的复杂补偿；平台可重新发起回放。后续可选优化为跳到下一片段，但前提仍是不阻塞录像。
- 同时检查 `minFreeMb`；空间不足时停止录像、完成当前片段收尾并记录日志。
- 删除操作先删 `.idx` 再删 `.rec`，避免目录里出现孤立索引。

### 6.3 片段切换

触发条件（任一）：

- 片段时长达到 `segmentSeconds`；
- 当前片段大小达到单片段上限（默认 `max(maxSizeMb/8, 64MB)`）；
- `hub.videoConfig` 变化（分辨率/帧率/编码参数）；
- 用户停止录像；
- 应用/服务停止。

切片段时：

1. 当前片段等待下一个视频关键帧；
2. 写 `.idx`、关闭文件、加入 catalog；
3. 删除超限最旧片段；
4. 新片段从该关键帧开始，写新 header。

## 7. 录像会话与 UI

### 7.1 会话生命周期

```text
用户点“开始录像”（没有任何推流目标也可以）
  → StreamingService.startRecording()
  → StreamEngine.startRecording()
  → startInternal(startTargets=false, forceRecording=true)
      → 启动 Camera2 / 编码器 / AAC
      → RecordingManager.start()
      → 等下个关键帧，创建 .rec，注册 FrameSink
  → 状态 running + recording，pushActive=false
```

- 录像独立于协议接入：没有 RTSP/GB28181 目标时也可以启动完整媒体管线并录像。
- 停止推流只断开所有协议目标；录像继续，摄像头/编码器不重启。
- 录像中再点“开始推流”只附加目标，不重启录像管线。
- 停止录像时：如果还有推流目标，保持推流；如果没有目标，停止完整管线并退出前台服务。
- 拍摄/码流/OSD：录像直接保存编码帧，所以 OSD、旋转、当前分辨率都自然包含在录像里。
- 应用完整停止/通知栏“停止”：停止录像并完成当前片段，同时清除“录像意图”。
- 录像状态持久化：手动/自动开始录像后同步保存 `recording_wanted=true`，停止录像（界面/通知栏/失败）保存 `false`。
- App 被强杀/进程被杀/Service 被系统销毁后重新打开 App：`MainActivity.onResume` 检测到 `recording_wanted=true` 且当前未录像时，自动以**仅录像模式**恢复录像（不自动重连推流目标）；`StreamingService` 返回 `START_STICKY`，系统重建 Service 时在允许后台相机/麦克风前台服务的条件下也会恢复，失败则保留意图等用户回到前台再恢复。
- 强杀/崩溃恢复：已有 `.rec/.idx` 由 `RecordingManager.recover` 截断修复，恢复后的录像开启新片段，不丢之前已写入的数据。
- 用户主动停止录像/停止服务后不会自动恢复；`autoStart=true` 仍表示“开始推流时自动录像”，与重启恢复独立。
- 音频：`audio.enabled=true` 时录 H.264+AAC；音频关闭时录视频-only，UI 明确提示“音频未开启，仅录视频”。不因为录像擅自重启音频管线。

### 7.2 写入线程

- `RecordingSession` 作为 `FrameSink` 只负责把帧放入有界队列（如 256 帧），**不阻塞编码线程**。
- 独立 `recorder-writer` 线程消费队列、写 `.rec`、切片段、做索引。
- 如果磁盘异常/队列满：记录错误并停止录像；不允许拖慢实时推流。
- 建议每 1 秒 flush 一次，片段关闭时 fsync 文件与索引。

### 7.3 UI

- 预览页操作区增加按钮：
  - 未录音：红色圆点 + “开始录像”
  - 录像中：红色方块 + “停止录像”，下方显示“录像中 00:12:34 · 128MB”
- 参数页增加“录像”区域：
  - 录像目录（显示/编辑）
  - 最大占用空间（MB/GB）
  - 片段时长（30s/60s/120s/300s）
  - 当前占用 / 上限 / 剩余空间 / 片段数
  - 如果音频关闭显示提示
- `StreamState` 增加：
  ```kotlin
  recording: Boolean
  recordingSeconds: Long
  recordingBytes: Long
  recordingSegments: Int
  recordingError: String?
  ```

## 8. 协议无关接口

```kotlin
data class RecordingSegment(
    val id: String,              // 文件名（不含扩展名）
    val path: String,
    val startWallMs: Long,
    val endWallMs: Long,
    val sizeBytes: Long,
    val hasAudio: Boolean,
    val width: Int,
    val height: Int,
)

data class RecordedFrame(
    val track: TrackType,
    val data: ByteArray,
    val ptsUs: Long,
    val isKeyFrame: Boolean,
    val wallMs: Long,
)

interface RecordingCatalog {
    fun query(startWallMs: Long, endWallMs: Long): List<RecordingSegment>
}

interface RecordingReader : Closeable {
    /** 打开 [startWallMs, endWallMs] 范围；首帧从关键帧开始 */
    fun seekTo(wallMs: Long): Boolean
    fun setSpeed(scale: Double)
    fun readNext(): RecordedFrame?
}

class RecordingManager {
    fun start()
    fun stop()
    fun query(startWallMs: Long, endWallMs: Long): List<RecordingSegment>
    fun openReader(startWallMs: Long, endWallMs: Long): RecordingReader
}
```

播放跨片段时由 `SequenceRecordingReader` 串联；片段切换自动重开下一段，保留 SPS/PPS/音频配置。

## 9. GB28181 适配

所有 GB 适配都放在 `Gb28181Client`/新的 `GbPlaybackSession` 中，不进入 RecordingManager。

### 9.1 录像查询（RecordInfo）

按 GB/T 28181-2022 A.2.4.5（查询）/ A.2.6.7（应答）/ A.2.1.10（文件目录项类型）实现。平台 MESSAGE `CmdType=RecordInfo`：

```xml
<Query>
  <CmdType>RecordInfo</CmdType>
  <SN>123</SN>
  <DeviceID>32000000001320000204</DeviceID>
  <StartTime>2026-12-15T00:00:00</StartTime>
  <EndTime>2026-12-15T23:59:59</EndTime>
  <Type>all</Type>
  <!-- 以下为可选条件 -->
  <FilePath>rec_20261215_120000</FilePath>
  <Address>192.168.88</Address>
  <Secrecy>0</Secrecy>
  <RecorderID>32000000001120000048</RecorderID>
  <IndistinctQuery>0</IndistinctQuery>
  <StreamNumber>0</StreamNumber>
</Query>
```

处理：

1. 校验 `DeviceID` 属于当前目标（`channelId`；兼容 `deviceId` 的查询）；未带时按本机通道处理；不匹配返回空结果并记日志。
2. 解析 `StartTime`/`EndTime`（`yyyy-MM-dd'T'HH:mm:ss` 本地时间）；缺失时兼容按 `0`/当前时间处理并记日志，非法或 `EndTime < StartTime` 返回空结果。
3. 可选查询条件过滤：
   - `Type`：`all/time/alarm/manual`，缺省 `all`；
   - `FilePath`：匹配逻辑录像 ID、完整路径或路径后缀；
   - `Address`：支持不完全查询（本机 IP 包含查询值）；
   - `Secrecy`：缺省/`0` 返回不涉密录像，`1` 返回空；
   - `RecorderID`：匹配本机设备 ID；
   - `StreamNumber`：本机只录主码流（`0`），查询非 `0` 返回空；
   - `IndistinctQuery`/`AlarmMethod`/`AlarmType`：解析并记录日志，当前录像无报警类型元数据。
4. 调 `RecordingManager.query(startMs, endMs)`，再按上述可选条件过滤。
5. 按规范字段顺序生成 `RecordInfo` 响应：

```xml
<Response>
  <CmdType>RecordInfo</CmdType>
  <SN>123</SN>
  <DeviceID>32000000001320000204</DeviceID>
  <Name>平板</Name>
  <SumNum>2</SumNum>
  <RecordList Num="2">
    <Item>
      <DeviceID>32000000001320000204</DeviceID>
      <Name>rec_20261215_120000</Name>
      <FilePath>rec_20261215_120000</FilePath>
      <Address>192.168.88.176</Address>
      <StartTime>2026-12-15T12:00:00</StartTime>
      <EndTime>2026-12-15T12:01:00</EndTime>
      <Secrecy>0</Secrecy>
      <Type>time</Type>
      <RecorderID>32000000001120000048</RecorderID>
      <FileSize>12345678</FileSize>
      <RecordLocation>32000000001120000048</RecordLocation>
      <StreamNumber>0</StreamNumber>
    </Item>
  </RecordList>
</Response>
```

- Item 字段顺序遵循 A.2.1.10：`DeviceID/Name/FilePath/Address/StartTime/EndTime/Secrecy/Type/RecorderID/FileSize/RecordLocation/StreamNumber`；不再输出非规范的 `RecordID`。
- `DeviceID` 回显查询的 `DeviceID`（未带时用通道 ID）；条目 `DeviceID` 用本目标 `channelId`；`RecorderID/RecordLocation` 用本目标 `deviceId`；`FileSize` 单位 Byte。
- `Type`：按钮手动开始/停止的录像标为 `manual`，`autoStart`/计划录像标为 `time`；平台查询 `all` 时都返回。
- **对外隐藏内部录像分片**：内部为崩溃恢复/循环覆盖仍按 `segmentSeconds` 切成多个 `.rec`，但 RecordInfo 返回前通过 `RecordingMerge` 合并连续且编码参数一致的内部片段：
  - 仅当相邻片段时间连续（间隔 ≤ `1500ms`，容纳关键帧切换/调度抖动）且编码参数一致（宽高、fps、SPS/PPS、音频有无及采样率/声道/ASC）时合并为一条逻辑录像；
  - 合并后 `StartTime` 取首片段开始、`EndTime` 取末片段结束、`FileSize` 为各内部片段大小之和，`Name/FilePath` 使用首片段 ID，`Type` 取首片段；
  - 时间不连续超过容差或编码参数变化时才拆分；逻辑录像按查询时间区间重叠过滤，即使查询区间落在一条长录像中间，也返回完整逻辑录像的起止时间。
- 当前正在写入的片段也会参与合并并出现在列表里，`EndTime` 用最后一条有效记录的时间；查询时只读内存索引，不阻塞写入。
- 时间区间与逻辑录像重叠即返回；按 `StartTime` 排序；0 时长片段不返回。外部按逻辑录像的 Start/End 时间发起回放即可，`RecordingSequenceReader` 会自动连续读取所有内部片段并保持时间戳连续，不需要平台感知分片。
- 空结果按 A.2.6.7 / 附录 M 返回 `SumNum=0` 且不携带 `RecordList`。
- 多页响应：每条 MESSAGE 最多 10 条且 XML 正文不超过 5000 字节（常见字段下 10 条/页）；同一 `SN`，`SumNum` 为总条数，`RecordList/@Num` 为本页条数。各页串行发送，每页等待平台 SIP 200 后再发下一页（超时 3s，失败记日志），不再一次性连发导致丢页。
- 实测平台 Web 查询（Task 35126 / SN 35126）命中 1088 条录像：10 条/页分 109 页，平台逐页 SIP 200 并最终 `recnum[1088], totalnum[1088]` 删除事务；此前 2 条/页需要 544 页、耗时约 28s，已调整为 10 条/页。

日志（App 日志页 + logcat tag `Gb28181`）：

- 收到 MESSAGE：`MESSAGE RECV cmd=RecordInfo sn=... from=... ct=...`；
- 查询原文与参数：`RecordInfo QUERY SN=... device=... start=... end=... type=...`（含 FilePath/Address/Secrecy/RecorderID/StreamNumber/IndistinctQuery 等可选字段）以及净值化后的 XML 原文；
- 匹配结果：`RecordInfo MATCH SN=... range=... type=... raw=... filtered=...` 与 App 日志“查询/命中/过滤后”；
- 分页发送/应答：`RecordInfo SEND SN=... page=x/y items=... sum=... bytes=... call=...`、`RecordInfo ACK SN=... page=x/y status=200 call=...`、`RecordInfo ACK timeout/failed ...`；
- 汇总：`RecordInfo DONE SN=... items=... pages=... ackOk=... ackFail=... elapsed=...ms send=...ms`，App 日志输出“应答：SN=... 共 N 条，分 P 页，SIP 应答 A/P...”；
- 非法时间、非本机通道、未启用录像、解析异常、发送异常均输出明确日志。
- 所有收到的 GB28181 SIP 信令（请求与响应、包括 `INFO`/`NOTIFY`/`UPDATE` 等未支持方法以及无法解析的 UDP/TCP 报文）都会记录：logcat tag `Gb28181` 输出方法/状态码、来源地址端口、Request-URI、全部头域和正文摘要；请求响应按 Call-ID 关联我方请求，例如 `[应答我方 RecordInfo 响应 SN=35126 page=109/109]`，不会只显示无名称的空 SIP 200。
- App 日志页记录所有平台请求、非 2xx/未匹配响应和 RecordInfo 查询/最终应答汇总；对我方请求的正常 2xx 传输应答不再逐条刷 App 日志页（完整记录仍保留在 logcat），避免大量分页/心跳应答淹没真正的平台查询内容。未支持的 SIP 方法会明确标记“未支持的信令”，MESSAGE 中未支持的 CmdType 会标记“忽略未支持的 MESSAGE”并附正文。

抓日志示例：

```bash
adb -s <serial> logcat -c
adb -s <serial> logcat -s Gb28181:I | grep -E "MESSAGE RECV|RecordInfo"
```

### 9.2 历史回放（Playback INVITE）

平台发 INVITE，SDP 含 `s=Playback`。支持两种时间格式：

- **GB/T 28181-2022（当前平台实际使用）**：`u=<channelId>:<回放类型>`（0=all,1=manual,2=alarm,3=time），`t=<开始Unix秒> <结束Unix秒>`；
- **兼容旧版**：`u=<channelId>:<开始ISO>:<结束ISO>`，`t=0 0`。

2022 示例（平台实际下发）：

```text
v=0
o=32000000002000000000 0 0 IN IP4 172.16.240.76
s=Playback
u=32000000001320000203:0
c=IN IP4 172.16.240.76
t=1797350400 1797386245
m=video 31674 RTP/AVP 96 98 97
a=recvonly
a=rtpmap:96 PS/90000
y=1000008880
```

处理：

1. 识别 `s=Playback`（区别于实时 `s=Play`）。
2. 解析 `u=`/`t=`：2022 格式用 `t=` 的 Unix 秒转毫秒；`t=0 0` 视为全部时间；旧版 `u=` ISO 时间继续兼容；TCP 媒体、时间格式错误、无录像 → 488/400/404。
3. 同一 GB 目标已有活跃回放会话 → `486 Busy Here`，避免 VCR 控制无法定位会话。
4. 新建 `GbPlaybackSession`：
   - 打开 `RecordingManager.openReader(start, end)`，内部自动跨所有 `.rec` 分片连续读取；
   - 分配本地 UDP RTP 端口、SSRC；
   - 返回 200 SDP（2022 请求回显 `u=<channel>:<type>` 与 `t=<startSec> <endSec>`；旧版回显 ISO u 与 `t=0 0`）：
     ```text
     s=Playback
     u=<channel>:<type>
     c=IN IP4 <localIp>
     t=<startSec> <endSec>
     m=video <port> RTP/AVP 96
     a=sendonly
     a=rtpmap:96 PS/90000
     y=<ssrc>
     ```
   - 启动发送线程，按媒体 PTS 实时节奏读取录像帧 → `PsMuxer` → RTP/PS 发送到平台。
- 音频：录像里有 AAC 时，读取 raw AAC 用 ASC 构造成 ADTS 后写入同一个 PS 的音频 PES；无音频时只发视频，PSM 也使用仅视频模式。
- 每个片段/seek 后首个关键帧都带 SPS/PPS + system header/PSM（复用 `PsMuxer.writeVideo(isIdr=true)`）。
- 发送节奏：1x 按媒体时间 sleep；暂停等待条件变量；seek/stop 立即唤醒。`Scale=2/4` 按倍速缩短等待；`0.5` 放慢。
- 回放结束：到达 end 后停止发送，释放 reader；等待平台 BYE；平台 BYE 时停止并释放。
- 回放与实时推流互不影响；live 媒体和 playback 会话使用独立 RTP/SSRC/线程。

### 9.3 VCR 控制

#### 9.3.1 SIP INFO + MANSRTSP（平台实际回放控制方式）

平台在回放会话内通过 `INFO`（`Content-Type: application/MANSRTSP`）发送控制命令，当前实现支持：

```text
PLAY RTSP/1.0
CSeq: 2
Scale: 2.00
```

```text
PLAY RTSP/1.0
CSeq: 1
Scale: 0.50
```

```text
PAUSE RTSP/1.0
CSeq: 1
PauseTime: now
```

```text
PLAY RTSP/1.0
CSeq: 4
Range: npt=100-
```

```text
TEARDOWN RTSP/1.0
CSeq: 3
```

处理规则：

- `PLAY`：支持 `Scale`（0.25/0.5/1/2/4，范围 0.25~4.0）调整发送节奏；`Range: npt=now-` 从暂停位置恢复；`Range: npt=<秒>-` 相对本回放起点跳转；变速/恢复后重新锚定发送时钟，不突发补帧。
- `PAUSE`：暂停发送，保留回放会话与读取位置；恢复后从暂停位置继续。
- `TEARDOWN`：停止回放并释放资源。
- 其他/非法 MANSRTSP 命令记录日志，SIP 仍回 200（平台不会因此挂断正在播放的会话）。
- 支持暂停/继续、变速、Seek；倒放 `Scale < 0` 仍不支持（记录未接受）。

#### 9.3.2 MESSAGE DeviceControl VCR（兼容）

平台 MESSAGE `CmdType=DeviceControl` 带 `<VCR>`：

```xml
<Control>
  <CmdType>DeviceControl</CmdType>
  <SN>124</SN>
  <DeviceID>32000000001320000204</DeviceID>
  <VCR>
    <Cmd>Seek</Cmd>
    <RecordID>rec_20261215_120000</RecordID>
    <SeekTime>2026-12-15T12:02:00</SeekTime>
    <Scale>1</Scale>
  </VCR>
</Control>
```

支持的命令：

| Cmd | 行为 | 说明 |
|---|---|---|
| `Play` | 开始/继续 | 无会话或已停止时拒绝 |
| `Pause` | 暂停发送、保留位置 | 重复 Pause 幂等 |
| `Resume` | 从暂停位置继续 | 非暂停时幂等或 OK |
| `Stop` | 停止回放并释放 reader | 之后 VCR 返回错误 |
| `Seek` | 跳到 `SeekTime` 最近的关键帧 | 超出录像范围/无录像 → 拒绝 |
| `Scale` | 0.25 / 0.5 / 1 / 2 / 4 倍速 | 范围 0.25~4.0，其他值 → 拒绝 |
| `Fast` | 正向 2x/4x（按参数或默认 2x） | 不支持的值 → 拒绝 |
| `Bwd` | 倒放 | **v1 拒绝**（PS/RTP 反向时间戳和 seek 复杂度高） |

拒绝与冲突：

- 无活跃 playback 会话、未知 Cmd、Bwd、非法 Scale、Seek 超出范围、RecordID 不匹配 → SIP 200 OK + XML：
  ```xml
  <Response>
    <CmdType>DeviceControl</CmdType>
    <SN>124</SN>
    <DeviceID>32000000001320000204</DeviceID>
    <Result>Error</Result>
  </Response>
  ```
  具体原因写日志；平台按 Result 判断失败。
- 同一 GB 目标重复 Playback INVITE → SIP 486。
- 不同 GB 目标之间互不冲突：每个目标有自己的 playback 会话；全局并发上限（建议 4）超出返回 503/486。
- 平台来源校验：VCR 和 playback INVITE 只接受当前目标的平台地址，否则拒绝。

#### 9.3.1 回放节奏与倍速实现

回放会话独立线程，按录像帧的媒体 PTS 控制发送节奏：

```kotlin
class PlaybackClock {
    private var baseWallNs = System.nanoTime()
    private var basePtsUs = 0L
    private var speed = 1.0
    private var paused = false

    fun retarget(ptsUs: Long, newSpeed: Double) {
        baseWallNs = System.nanoTime()
        basePtsUs = ptsUs
        speed = newSpeed.coerceIn(0.5, 4.0)
    }

    fun dueNs(ptsUs: Long): Long =
        baseWallNs + ((ptsUs - basePtsUs) * 1_000L / speed).toLong()  // us -> ns
}
```

发送线程：

```text
while (session.running) {
    if (paused) { await(resumeSignal); continue }
    frame = reader.readNext() ?: break
    if (frame.generation != currentGeneration) continue   // Seek 后丢弃旧读
    sleepUntil(clock.dueNs(frame.ptsUs))
    if (video)  ps = psMuxer.writeVideo(frame.data, pts90, isIdr)
    if (audio)  ps = psMuxer.appendAudioPes(ps, adts(frame.data), pts90)
    gbRtp.send(ps, pts90)                                // 复用 GbMediaSession 的 PS/RTP 分包
}
```

倍速：

- `Scale=1`：按 PTS 实时发送；
- `Scale=2/4`：目标发送时间 = 基准 + (PTS 差)/2 或 /4，读文件和 RTP 发送都加快；
- `Scale=0.5`：等待时间 ×2；
- 倍速变化时调用 `clock.retarget(当前帧 PTS, 新倍速)`，不做时间轴回跳；
- 音频同样按倍速发送（不重采样、不变调）；平台是否播放倍速音频由平台决定；
- 4K 4x 时实际码率约为 4×12Mbps=48Mbps，UDP 可能丢包；VCR 仍按请求执行，日志记录发送压力；
- 如果磁盘/网络导致落后，发送线程立即追赶，不丢帧；落后超过 2s 时记录警告（可选策略：跳到最近关键帧，v1 默认不跳）。

暂停/继续：

- `Pause`：设置 `paused=true`，发送线程停在条件变量上，不再读新帧；
- `Resume`：设置 `paused=false`，`clock.retarget(下一帧 PTS, speed)`，暂停时间不计入播放时间；
- 暂停期间平台可能继续等待 RTP；不发送数据，平台按超时/缓冲处理；VCR 返回 OK。

停止：

- `Stop`：设置 `running=false`，`generation++`，关闭 reader，唤醒线程；
- 可选：设备向平台发 BYE；平台 BYE 同样触发停止；
- 停止后释放 RTP 端口、SSRC、reader 和片段引用。

#### 9.3.2 Seek 实现

```text
VCR Seek(T):
  1. 校验 T 在录像范围内，否则 Result=Error
  2. generation++
  3. reader.seekTo(T)  // 5.4：Catalog 二分 + .idx 二分 + 关键帧 seek
  4. 清空待发送帧/PS 缓冲
  5. clock.retarget(新关键帧 PTS, 当前 speed)
  6. 下一帧关键帧强制写 system header + PSM，RTP 序列号继续
  7. 返回 Result=OK
```

- Seek 到关键帧，实际起点可能比 `T` 提前 ≤1 个 GOP（默认 3s）；
- PS PTS 使用录像原始 PTS（按回放起点归一化），Seek 后时间戳会跳变；RTP 序列号连续，SSRC 不变；平台应把 Seek 视为时间轴跳变；
- 正在发送的旧帧通过 `generation` 丢弃，不会和新位置混流；
- Seek 后如果还没有关键帧，等待/读取到第一个关键帧再开始发送；
- Seek 到录像尾之后：Error，不自动 clamp。

#### 9.3.3 VCR 状态机

```text
IDLE
  └─ Playback INVITE → PLAYING
PLAYING
  ├─ Pause → PAUSED
  ├─ Seek  → PLAYING（generation++）
  ├─ Scale/Fast → PLAYING（改 speed）
  └─ Stop/BYE/EOF → STOPPED
PAUSED
  ├─ Resume/Play → PLAYING
  ├─ Seek → PAUSED（定位后仍暂停）
  └─ Stop/BYE → STOPPED
STOPPED
  └─ 任何 VCR → Error（需重新 INVITE）
```

- VCR 命令由 SIP 线程解析后，只修改会话状态/发条件变量，**不阻塞 SIP 线程**；
- 命令先做参数/范围/状态校验，能立即判定的错误直接返回 `Result=Error`；
- 已被接受的命令返回 `Result=OK`，播放线程在下一个循环应用；
- 同一 GB 目标只有一个 playback 会话，VCR 不需要歧义路由。

#### 9.3.4 倍速/Seek 与音视频同步

- 视频帧和音频帧都按原始 PTS 排序读取；倍速只改变“发送墙钟时间”，不改 PTS 差值，因此 A/V 相对同步保持不变；
- Seek 后从关键帧开始，音频从同一时间点附近开始；如果音频帧早于关键帧，丢弃到关键帧之后，避免声音提前；
- 音频 ADTS 头按 `AudioCodecConfig` 构造，不重新编码；
- 4x 播放时音频 PES 也按 4x 发送；如果平台不支持倍速音频，可在后续加“倍速静音”策略，v1 不默认静音。

### 9.4 多 GB 服务器与未来 ONVIF

- `RecordingManager` 单例（由 StreamEngine 持有），所有目标共享录像文件和容量。
- 每个 `Gb28181Client` 独立注册、独立处理 RecordInfo/Playback/VCR；响应里的 DeviceID/ChannelID 取该目标自己的配置。
- 两个平台同时回放时：各自独立 `GbPlaybackSession`、独立 RTP/SSRC；读取同一个 `.rec` 时通过 `refCount` 防止文件被覆盖删除。
- 未来 ONVIF 适配器：

```text
GetRecordings  → RecordingManager.query()
Replay/RTSP    → RecordingManager.openReader() → RTP packetizer
Control        → PlaybackSession.pause/resume/seek/scale
```

录像层不依赖 GB 的 SIP/XML/PS，PS 封装只存在于 GB 适配层。

## 10. 线程、性能与资源

- 写入：独立线程 + 有界帧队列；录像开关/起停不阻塞编码线程。
- 回放：每个回放会话一条读取/发送线程；解码不需要，只读帧 + PS 封装 + RTP 打包。
- CPU：录像只是顺序写盘，几乎无额外编码；回放 1x 时主要是 PS 封装和 RTP 拷贝。
- 4K30 写入：码率约 12Mbps，写盘压力约 1.5MB/s；同时保存音频和索引可忽略。
- 内存：队列上限 256 帧（约数秒/几 MB），不缓存整个片段。
- 存储：片段默认 60s；4K 12Mbps 约 90MB/片段；8GB 约 90 分钟。
- 锁：片段目录用单把锁；reader 只读取已关闭片段或受保护的当前片段，不长时间阻塞 writer。

## 11. 测试计划

### 单元测试

- `RecordingFormatTest`：header/record 读写、损坏尾部截断、索引重建。
- `RecordingStorageTest`：循环覆盖、最旧片段删除、播放中 refCount 保护、minFree 停止。
- `RecordingCatalogTest`：时间范围重叠查询、跨片段、当前片段。
- `PlaybackSessionTest`：Play/Pause/Resume/Seek/Scale/Stop、结束、非法命令状态机。
- `PlaybackSdpTest` / `PlaybackControlTest`：2022/旧版回放 SDP 解析应答，MANSRTSP PLAY Scale/Range、PAUSE、TEARDOWN 解析。
- `RecordInfoProtocolTest`：RecordInfo 查询参数解析、可选条件过滤、规范字段顺序/XML 转义、空结果格式、分页与字节上限、VCR 响应。
- `RecordingMergeTest`：内部连续同编码片段合并、时间间隔拆分、分辨率/fps/SPS/PPS/音频参数变化拆分、乱序/零时长处理。
- `PsPlaybackTest`：录像帧 → PS → RTP 解析回 H.264/AAC，A/V PTS 连续。

### 集成测试

- 平板/手机本地录像 3 分钟，确认多个片段和音视频可读。
- 本地 GB mock 平台：RecordInfo 查询 → Playback INVITE → 收 PS/RTP → 解析视频/音频 → VCR。
- 真实平台：申请/使用现有 GB 设备，验证查询列表、按时间回放、暂停/继续/Seek/倍速/停止、拒绝 Bwd/非法 Scale。
- 多 GB 目标：两个目标同时查询/回放；录像继续写、回放不中断。
- 覆盖测试：设置小容量（如 200MB），持续录像触发覆盖；播放最旧片段时确认不被删。
- 异常测试：录像中拔掉/写满存储、强杀 App 重启恢复、切片时切换分辨率。
- 回归：录像开关、播放中实时推流 fps/GB 注册不受影响。

## 12. 开发里程碑

1. **存储核心**：`.rec/.idx` 读写、恢复、循环覆盖、单元测试。
2. **录像会话/配置/UI**：开关按钮、参数页路径/容量、状态显示；先不接 GB。
3. **GB 查询**：RecordInfo 请求解析与响应。
4. **GB 回放**：Playback INVITE、PS/RTP 发送、音频。
5. **VCR**：控制状态机、拒绝/冲突、真实平台验收。
6. **多目标/性能/文档**。

## 13. 评审结论与待确认

已确认：

- **录像优先于回放**：空间不足时可以终止受影响的回放会话、关闭 reader 并删除片段；不能为了保播放而停止录像。
- 按时间定位采用 Catalog + per-segment `.idx` 两级索引。
- VCR 倍速按播放时钟缩放 PTS 等待时间实现，支持 0.5/1/2/4x；Bwd 继续拒绝。

待确认：

1. 存储格式：确认采用 **自定义 `.rec` + `.idx`**（推荐），还是 MP4 分段（本地播放更通用，但抗崩溃/当前片段查询差）。
2. 录像开关在未推流时：**已实现为直接启动仅录像管线**（不连接任何协议目标）。
3. 配置路径：v1 用 **App 外部目录默认 + 可写绝对路径校验**（推荐），还是直接做 SAF 目录选择器？
4. VCR v1 支持范围：`Play/Pause/Resume/Stop/Seek/Scale/Fast`，`Bwd` 拒绝；是否满足平台要求？
5. 默认容量/片段：`8192MB / 60s / 保留 256MB` 是否合适？
6. 音频关闭时：视频-only 并提示（推荐），还是录像时强制开启音频（需要重启音频管线）？
7. RecordInfo 是否包含**正在写入的当前片段**（推荐包含，EndTime=最后有效帧时间）？
8. 多 GB 服务器并发回放上限（建议 4）和同一目标单回放（推荐）？


## 14. 实现与自测记录（2026-12-15）

### 14.1 代码落点

- `recording/RecordingFormat.kt`：`.rec` header/record、`.idx` 读写
- `recording/RecordingSegment.kt`：`SegmentWriter`、`SegmentReader`、`RecordingSequenceReader`
- `recording/RecordingManager.kt`：录像会话、循环覆盖、Catalog、崩溃恢复、播放 reader 管理
- `protocol/gb28181/GbPlaybackSession.kt`：回放时钟、PS/RTP、Seek/Pause/Resume/Scale/Stop
- `protocol/gb28181/Gb28181Client.kt`：RecordInfo 查询、Playback INVITE、VCR DeviceControl
- `protocol/gb28181/AdtsUtil.kt`：AAC raw → ADTS
- `StreamEngine` / `StreamState` / `MainScreen` / `MainActivity`：录像开关、配置、状态和进度
- `Camera...` 不再涉及；录像通过 `StreamHub` 的 `FrameSink` 消费编码帧

实现时对设计的落地调整：

- `.rec` header 使用固定二进制布局而不是 JSON（不依赖 org.json，便于单测和崩溃恢复）；
  `.idx` 额外保存 `endWallMs`，启动恢复无需扫描整个文件。
- GB 目标多路时，UDP SIP 不再复用 5060，各自绑定独立端口，避免 MESSAGE/INVITE 被其它目标抢收。
- 未开启自动录像时，StreamEngine 启动也会加载录像目录，保证 GB RecordInfo/回放能查到历史录像。
- 录像写入线程每秒检查容量/磁盘剩余空间，空间不足时执行录像优先回收或停止录像。
- 回放时钟修正：PTS 单位是微秒，转换为纳秒使用 `* 1000`，避免第二帧后等待约 23 天。

### 14.2 本地录像自测

平板 720p Auto / 30fps，音频 16kHz 单声道，10s 片段：

- 生成 4 个 `.rec` + `.idx`；
- 每个 `.rec` header：`flags=1`（audio）、`1280x720@30`、`audio=16000Hz/1ch`、ASC 2 字节；
- 一个 10s 片段解析出 video 270 帧、audio 141 帧、9 个关键帧索引；
- 循环覆盖测试：上限 3MB、10s 片段，持续录像后只剩下最新 2 个片段，日志出现
  `录像空间回收：删除 rec_...`。

#### 14.2.1 “录像写入失败”问题定位与修复

低帧率/热降频时，音频帧可能晚于新的视频关键帧到达。片段旋转时新片段
`basePtsUs` 已经推进，旧队列里的音频 PTS 可能小于新片段基准；旧实现把
“音频早于片段基准”当成写失败，导致刚旋转就报 `录像写入失败`。

日志证据：

```text
rotate ... pending=true
close rec_... reason=rotate size=14466168 keyframes=6
session write false closed=false kind=AUDIO pts=66816000
close rec_... reason=rotate size=40055 keyframes=1
```

新片段只写入 1 个关键帧，下一条迟到音频被拒绝，整个录像停止。

修复：

- 视频-only 片段收到音频 → 忽略，不视为失败；
- 音频 PTS 小于当前片段 `basePtsUs` → 忽略，不视为失败；
- 只有真正的视频/IO 写入异常才停止录像；
- 片段旋转只打一次 pending 日志。

复测：手机 10s 片段连续录 39s，跨 3 次旋转，88MB，无错误。

### 14.3 GB28181 自测（本地 mock 平台）

使用独立 mock SIP/RTP 平台 + 第二个 GB 目标：

- RecordInfo 查询返回历史片段列表（过滤了 0 时长片段）；
- Playback INVITE（`s=Playback`、`u=channel:start:end`）返回 200 SDP；
- 收到 PS/RTP 共约 995KB，`ffprobe` 同时识别：
  - H.264 1280×720
  - AAC 16000Hz 单声道
- VCR 命令均返回 `Result=OK`：
  - Pause 后 RTP 增量约为 0
  - Resume 恢复发送
  - Seek 后 RTP 继续
  - Scale=2 时发送速率明显加快
  - Stop 结束回放
- 录像优先回收触发时，回放日志为 `录像片段已被覆盖`，录像继续。
- 多个 GB 目标各自绑定独立 SIP 端口，mock 平台和真实平台同时在线。

### 14.4 单元测试

- `RecordingFormatTest`：分段 roundtrip、音视频/关键帧索引、Seek 关键帧定位、跨片段串联、损坏尾部忽略；
- `PtsClockTest`、`VideoRotationTest`、`PerfTextTest`、`OsdGeometryTest`、`VideoConfigTest` 等现有测试全部通过；
- `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug` 通过。

### 14.5 录像与推流独立性自测

手机（真实平台 + x-media 目标）验证：

- 完全停止状态下点“开始录像”：管线启动，30fps，发送 0kbps，录像约 44MB，证明无需任何协议目标；
- 录像中点“开始推流”：目标连接，录像继续，时长/文件连续；
- 推流中点“停止推流”：目标断开，发送 0kbps，录像继续；
- 推流中停止录像：推流继续，录像正常收尾；
- 仅录像状态下停止录像：完整管线/前台服务退出，UI 回到“已停止”。

平板后续已完成实测（B/D 布局、推流/录像开关、强杀恢复）。

### 14.6 已知限制

- Bwd 倒放拒绝；Seek 从关键帧开始，实际起点最多提前一个 GOP。
- 音频关闭时录像只有视频；`PsMuxer` 目前 PSM 仍声明音频 PID（无音频 PES），待后续加纯视频 PSM。
- 同一 GB 目标同时只允许一个回放会话；不同目标可并行，全局上限逻辑预留。


### 14.7 录像状态持久化与强杀/后台恢复

实现：

- `ConfigStore` 新增同步写入的 `recording_wanted`（与 `config` 分开保存）；
- `StreamEngine`：开始录像成功写入 `true`；主动停止/停止服务/录像失败写入 `false`；`stop(preserveRecordingDesired=true)` 供 Service 销毁时保留意图；
- `StreamingService`：正常启动返回 `START_STICKY`；系统以空 Intent 重建时仅在 `recording_wanted=true` 时恢复仅录像；Android 14+ 后台禁止相机/麦克风前台服务时保持意图，等待前台恢复；`onDestroy` 不再清除录像意图；
- `MainActivity.onResume`：`recording_wanted=true` 且未录像、权限满足时调用 `StreamingService.startRecording()` 自动恢复录像；
- 设置页“本地录像”提示开关状态会自动保存/恢复。

平板（23046RP50C）实测：

- 推流+录像中强杀（`am force-stop`）：进程被杀死，`recording_wanted=true` 保留；重新打开 App 后自动恢复为仅录像模式（发送 0kbps），生成新片段，旧片段被恢复；
- 从界面开始录像 → 强杀 → 重新打开：同样自动恢复录像；
- 录像中按 Home 退到后台：前台服务继续录像，同一片段文件持续增长；回到 App 不重复开会话；
- 从界面“停止录像” → 强杀 → 重新打开：`recording_wanted=false`，保持停止，不生成新文件；
- 平板最终恢复为横屏、2 个目标推流中、录像关闭。
