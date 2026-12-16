# GB28181 GPS / 移动设备位置订阅与上报

- 状态：**已实现**
- 日期：2026-12-16
- 目标版本：下一版

## 1. 协议流程

设备作为 GB/T 28181 前端，响应平台对 `MobilePosition` 事件的 `SUBSCRIBE` 订阅，并通过 SIP `NOTIFY` 周期性上报 Android 定位结果。

### 1.1 订阅请求

平台发送（A.2.4.9，`Content-Type: application/MANSCDP+xml`）：

```xml
<?xml version="1.0"?>
<Query>
  <CmdType>MobilePosition</CmdType>
  <SN>4</SN>
  <DeviceID>32000000001120000046</DeviceID>
  <Interval>5</Interval>
</Query>
```

- `Interval`：上报间隔（秒），缺省/非法时为 5s，限制在 1~3600s。
- `Expires`：订阅有效期，缺省 3600s；`Expires: 0` 表示取消订阅。
- 订阅主题识别：
  - 正文存在 `<CmdType>` 时优先按正文判断；
  - 正文缺失/为空时再看 `Event` 头。
  - 这样兼容实测 KDM 平台的怪癖：它的 GPS 订阅 `Event` 头写成 `Catalog`，但正文 `CmdType=MobilePosition`。

### 1.2 订阅应答（200 OK）

设备回复 `SIP/2.0 200 OK`，回显 `Expires`，并携带 MANSCDP XML 正文：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<Response><CmdType>MobilePosition</CmdType><SN>4</SN>
<DeviceID>32000000001120000046</DeviceID><Interval>5</Interval>
<Result>OK</Result></Response>
```

同时保存本次订阅对话：`Call-ID`、本地 `To` tag（200 OK 中生成）、平台 `From`、平台 `Contact`、CSeq 基数、`Interval`、过期时间，以及订阅的 `Event` 头。

### 1.3 位置通知（NOTIFY）

正文按 GB/T 28181-2022 A.2.5.6 的批量格式（`Content-Type: application/MANSCDP+xml`）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<Notify><CmdType>MobilePosition</CmdType><SN>123</SN>
<DeviceID>32000000001120000046</DeviceID>
<Time>2026-12-16T18:43:04</Time>
<SumNum>1</SumNum>
<DeviceList Num="1"><Item>
  <DeviceID>32000000001120000046</DeviceID>
  <CaptureTime>2026-12-16T18:43:04</CaptureTime>
  <Longitude>121.389720</Longitude>
  <Latitude>31.172546</Latitude>
  <Speed>0.00</Speed>
  <Direction>0.00</Direction>
  <Altitude>0.00</Altitude>
</Item></DeviceList></Notify>
```

- 坐标 WGS-84，固定 6 位小数（`Locale.US`，不受系统 locale 逗号影响）；
- `Speed` 单位 km/h（Android `Location.speed` m/s × 3.6）；
- `Direction` 为 0~360° 方向角（来自 `Location.bearing`，无则 0）；
- `Altitude` 单位米（无则 0）；`Height` 可选未上报；
- `CaptureTime` 是定位采集时间，`Time` 是通知时间，本地时间格式 `yyyy-MM-dd'T'HH:mm:ss`；
- 过滤非法/未定位坐标（NaN、越界、`(0,0)`）。

SIP 对话头：

- `NOTIFY <订阅 Contact，缺省 sip:platformId@domain>`
- `From: <sip:deviceId@domain>;tag=<200 OK 的 To tag>`
- `To: <订阅 From>`（带平台 tag）
- `Call-ID` 与 `SUBSCRIBE` 相同，`CSeq` 为订阅 CSeq + 1 递增
- `Event` **回显订阅请求里的 Event 头**（KDM 为 `Catalog`；正常平台为 `MobilePosition`）
- `Subscription-State: active;expires=<剩余秒数>`
- 每次等待平台 `200 OK`（2s 超时），响应在 logcat 关联显示为 `[应答我方 MobilePosition NOTIFY]`

> 实测 KDM 平台的两处兼容点：
> 1. GPS 订阅 `Event` 头写成 `Catalog`；若 NOTIFY 用 `Event: MobilePosition`，平台 KDSIP 返回 `481 Call Leg/Transaction Does Not Exist`。回显订阅请求的 Event 名后返回 `200 OK`，平台日志解析出 `GB28181_MOBILEPOS_NOTIFY_REQ ... Task MobilePosition: {"GPS":{...}}`。
> 2. 订阅 200 OK 需要带上述 XML 正文；空 200 OK 平台虽回 `recv rsp OK`，但实际上报时对话/事件不完整。

## 2. Android 定位源

文件：`protocol/gb28181/AndroidGpsSource.kt`

- 仅在存在有效 `MobilePosition` 订阅时启动，订阅取消/过期/设备停止时停止监听。
- 同时监听 `gps`、`network`、`fused`（如系统启用）、`passive` 提供者，优先采用更新的定位；同一时间窗口内优先更小精度误差/GPS。
- 启动时读取系统最近一次定位作为快速首报，但超过 **10 分钟**的缓存坐标不算当前位置，避免上报数天前的旧坐标；等待本次监听的新定位。
- 没有定位权限或系统定位开关未开启时不崩溃，记录一次明确日志并每秒重试，权限/开关打开后自动开始上报。
- 暂停/取消订阅时移除定位监听，不常驻耗电。

## 3. 上报节奏与生命周期

`Gb28181Client.handleSubscribe` + `mobilePositionLoop`：

1. 收到 `SUBSCRIBE` → 立即回 200 OK（带 XML 正文）。
2. 启动定位；拿到首个有效定位后立即上报一次，不等待一个 `Interval`。
3. 之后按 `Interval` 周期上报（默认 5s）；日志同时打印每轮坐标与平台 ACK。
4. 平台刷新订阅（同 Call-ID 新 SUBSCRIBE）会替换对话状态与周期，旧上报线程退出但不停止共用的定位源。
5. 到达 `Expires` 或收到 `Expires: 0`、设备停止时结束上报并移除定位监听。
6. 上报 `SN` 与心跳共享线程安全的递增序号。

## 4. 权限与前台服务

- `AndroidManifest.xml`：
  - `ACCESS_FINE_LOCATION`、`ACCESS_COARSE_LOCATION`
  - `FOREGROUND_SERVICE_LOCATION`
  - `StreamingService` 声明 `foregroundServiceType="camera|microphone|location"`
- 启动推流时若配置了启用的 GB28181 目标且没有定位权限，`MainActivity` 一并申请精确定位/粗略定位权限；用户拒绝定位**不会阻塞**推流/录像，App 日志会提示缺少权限。
- Android 10+ 推流前台服务在已授权且非仅录像模式时附带 `location` 类型。
- 手机系统需打开“位置信息”开关；测试用 MIX（Android 8）已通过系统设置开启 GPS/网络定位并授予 App 定位权限。

## 5. 日志与排查

logcat tag `Gb28181` / `GbGps`：

- `SUBSCRIBE` 原文由全量 SIP 日志记录；
- `MobilePosition SUBSCRIBE accepted ... event=... notifyEvent=... requestUri=...`；
- `MobilePosition waiting for GPS fix call=...`；
- `GbGps: location started providers=gps,network,passive last=...`；
- 每次上报：`MobilePosition SEND cseq=... sn=... lon=... lat=... provider=... body=...`；
- 平台应答：`MobilePosition ACK status=200 ...`（失败/超时均有 WARN）。

App 日志页（避免每 5 秒刷屏）：

- `收到 GPS 订阅：间隔=5s 有效期=3600s ...`
- `GPS 上报已开启（间隔 5s，Event=Catalog）`
- `GPS 首次上报：经度=... 纬度=... 速度=... 定位时间=...`
- 每 12 次上报汇总一条 `GPS 持续上报：第 N 次 ...`
- 权限/定位开关/取消/过期/SIP 拒绝均输出说明。

## 6. 测试与实测

单元测试：

- `MobilePositionProtocolTest`：Event/CmdType 识别（含 KDM `Event: Catalog + CmdType=MobilePosition`）、Interval 缺省与国际化数字格式、2022 通知 XML、订阅应答 XML、非法坐标过滤。
- `SipMessageTest`：响应 `To` 的 `;tag=` 必须位于 `<sip:...>` 尖括号外（修复 KDM/标准 SIP 对话匹配，避免 NOTIFY 481）；已有 tag 保持；`Event`/`Subscription-State` 序列化。

手机实测（2026-12-16，MIX Android 8.0，设备 `32000000001120000046`，平台 KDM）：

- 平台注册后下发 `SUBSCRIBE`（`Event: Catalog`，正文 `CmdType=MobilePosition`、`SN=10`、`Interval=5`）；App 回 200 OK + XML 正文。
- 约 0.5s 后首个定位上报：`Longitude=121.389720 Latitude=31.172546`（network），平台返回 `200 OK`。
- 之后每 5s 上报一次，坐标随定位更新；平台日志：
  - `recv gb28181 message[GB28181_MOBILEPOS_SUBSCRIBE_RSP-27249]`
  - `recv gb28181 message[GB28181_MOBILEPOS_NOTIFY_REQ-27250]`
  - `Task[10] MobilePosition: {"GPS":{"DeviceID":"32000000001120000046","Time":"2026-12-16T18:43:04","Longitude":"121.389720","Latitude":"31.172546",...}}`
- 构建校验：`./gradlew --no-daemon :app:assembleDebug :app:testDebugUnitTest :app:lintDebug` 通过。

## 7. 已知限制

- 不使用 `ACCESS_BACKGROUND_LOCATION`；系统位置总开关关闭或无定位权限时无法取得新位置，只在日志提示。
- 平台未启用 `MOBILEPOSITION_SUBSCRIBE` 配置时不会下发订阅，设备不会主动上报（符合 GB28181 订阅模型）。
- 定位以 WGS-84 输出；部分国产 ROM 的网络定位可能为 GCJ-02，如平台需要严格 WGS-84 应在室外 GPS 定位或后续接入坐标纠偏。
- 当前 Android 定位源使用系统 `LocationManager`，不集成第三方地图 SDK。
