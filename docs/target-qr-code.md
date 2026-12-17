# 目标二维码规范与扫码添加

- 状态：**已实现**
- 版本：`cammerphone.target` v1
- 日期：2026-12-17

平台侧工具按本规范生成二维码；App 在「目标」页点「扫码添加」扫描后解析并添加目标。
当前支持 RTSP 推流（`rtsp_push`）和 GB28181（`gb28181`），后续可通过扩展 `protocol` 支持新协议。

## 1. 总体约定

- 二维码内容：**UTF-8 编码的 JSON 文本**（不是 URL、不是 Base64，也不做压缩/加密）。
- 建议二维码类型：标准 QR Code（非 Micro QR），纠错等级 M 或 Q。
- 建议生成**紧凑单行 JSON**（不要缩进换行），可显著降低二维码密度，更容易扫。
- 内容长度上限 8192 字符（App 解析保护）；正常 GB28181 目标约 600~900 字节。
- 二维码中包含 SIP 密码明文，请只对可信人员/设备展示，不要公开传播截图。
- `id` 为 App 本地目标 UUID，不写入二维码；导入时 App 自动生成新 UUID。

顶层结构：

```json
{
  "schema": "cammerphone.target",
  "version": 1,
  "target": {
    "name": "目标名称",
    "enabled": true,
    "protocol": "gb28181",
    "config": {}
  }
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `schema` | string | 是 | 固定为 `cammerphone.target` |
| `version` | integer | 是 | 当前固定为 `1` |
| `target` | object | 是 | 一个目标对象 |
| `target.name` | string | 否 | 目标显示名称；省略/空白按协议取默认值 |
| `target.enabled` | boolean | 否 | 是否启用，默认 `true` |
| `target.protocol` | string | 是 | 协议标识：`rtsp_push` 或 `gb28181`（不区分大小写） |
| `target.config` | object | 是 | 协议参数，结构由 `protocol` 决定 |

App 对未知的额外字段忽略，便于向前兼容；未知 `protocol`、未知 `version` 或类型/范围错误会拒绝导入并提示原因。

## 2. RTSP 推流（`rtsp_push`）

`target.config`：

| 字段 | 类型 | 必填 | 默认 | 约束 |
|---|---|---|---|---|
| `url` | string | 是 | - | 必须是 `rtsp://host[:port]/path`；不支持 `rtsps://` 或其他协议 |

示例：

```json
{"schema":"cammerphone.target","version":1,"target":{"name":"x-media 主推","enabled":true,"protocol":"rtsp_push","config":{"url":"rtsp://192.168.88.102:5544/cammer_phone"}}}
```

不写 `name` 时默认名称为 `RTSP 推流`。

## 3. GB28181（`gb28181`）

`target.config` 字段与 App 内 GB28181 目标配置一一对应：

| 字段 | 类型 | 必填 | 默认 | 说明/约束 |
|---|---|---|---|---|
| `platformIp` | string | 是 | - | 平台 IP/主机名，不能含空白 |
| `platformPort` | integer | 是 | - | 平台 SIP 端口，1~65535 |
| `platformId` | string | 是 | - | 平台国标 ID（通常 20 位数字），不能含空白 |
| `sipDomain` | string | 是 | - | SIP 域，例如 `3200000000`，不能含空白 |
| `deviceId` | string | 是 | - | 设备 SIP ID（通常 20 位数字），不能含空白 |
| `channelId` | string | 是 | - | 编码通道 SIP ID（通常 20 位数字），不能含空白 |
| `password` | string | 是 | - | SIP 认证密码，不能为空白；导入保留原值 |
| `alarmChannelId` | string | 否 | `""` | 报警输入通道 SIP ID；留空表示无 |
| `username` | string | 否 | `""` | SIP Digest 认证用户名；留空使用 `deviceId` |
| `transport` | string | 否 | `"UDP"` | `UDP` 或 `TCP`（不区分大小写） |
| `deviceName` | string | 否 | `""` | 设备/通道显示名称，也用于 OSD/目录 |
| `manufacturer` | string | 否 | `"CammerPhone"` | 厂商 |
| `model` | string | 否 | `"CammerPhone"` | 型号 |
| `firmware` | string | 否 | `"0.1.0"` | 固件版本 |
| `heartbeatSec` | integer | 否 | `60` | 心跳间隔，1~3600 秒 |
| `rtpMtu` | integer | 否 | `1200` | RTP 单包负载，400~1500 字节 |

说明：

- 为便于平台工具集成，整数也接受十进制数字字符串（如 `"33002"`），布尔值也接受 `"true"/"false"`；但推荐输出标准 JSON 类型。
- 不写 `name` 时：优先使用 `config.deviceName`，否则使用 `GB28181`。
- `password` 前后空白不会被自动裁剪；不要用密码字段传递额外说明。
- 未列出的字段会被忽略；可选的展示/元数据字段请放 `target` 或 `config` 的额外键（不要依赖旧 App 使用）。
- 未启用的目标可以写入 `"enabled": false`，导入后仍会出现在目标列表但不推流。

完整示例（当前测试平台）：

```json
{"schema":"cammerphone.target","version":1,"target":{"name":"camapp-test2","enabled":true,"protocol":"gb28181","config":{"platformIp":"172.16.240.76","platformPort":33002,"platformId":"32000000002000000000","sipDomain":"3200000000","deviceId":"32000000001120000046","channelId":"32000000001320000203","alarmChannelId":"32000000001340001381","username":"camapp-test2","password":"Camapp2026","transport":"UDP","deviceName":"camapp-test2","manufacturer":"CammerPhone","model":"CammerPhone","firmware":"0.1.0","heartbeatSec":60,"rtpMtu":1200}}}
```

## 4. 导入行为与去重

1. 扫码识别二维码文本。
2. 解析并按上述规则校验；失败时不添加，扫码框下方显示具体错误（如缺少字段、版本不支持、协议不支持），可继续扫下一张。
3. 成功且不重复：生成新本地 UUID，添加到目标列表末尾并自动选中；如果当前正在推流/录像，新目标按现有逻辑即时启动（启用时），其他目标不受影响。
4. 重复目标不重复添加，提示“已存在相同目标：xxx”：
   - RTSP：`url`（忽略首尾空白）相同；
   - GB28181：`platformIp` + `platformPort` + `deviceId` + `channelId` 相同。
5. 扫码期间：
   - **App 正在推流/录像**：按需向既有相机附加一条低分辨率 YUV 分析流，直接消费相机采集帧；不重开相机、不关闭编码器、不重建 GL/编码管线，不经过 OSD/性能面板，推流和录像会话保持运行。扫码关闭后移除分析流。
   - **App 未推流/录像**：打开后置相机 + ImageReader YUV 帧独立扫码。
   - 取景框由相机 Y 平面按屏幕方向旋转生成灰度预览；方向由控制器处理，不依赖 View 变换。解析和预览都直接使用同一份 YUV 采集帧，避免预览位图缩放/旋转导致漏检。

## 5. 平台侧生成工具参考

- 直接把目标参数组织成 JSON（推荐使用 `json.dumps(..., ensure_ascii=False, separators=(",", ":"))` 生成紧凑 UTF-8 字符串），再交给 QR 库（如 Python `qrcode`、JS `qrcode`、ZXing `QRCodeWriter`）生成标准 QR Code。
- 建议 QR 图像四周保留至少 4 个模块的静区，深色码点/浅色底；屏幕显示时尽量放大、避免反光。
- 生成后自检：`schema == "cammerphone.target"`、`version == 1`、必填字段非空、端口/心跳/MTU 范围正确。
- 生成前不要把密码记录到公开日志。

## 6. 扩展其它协议

当前 `version = 1` 的扩展规则：

1. **新增协议**：在 `target.protocol` 增加新标识（小写蛇形，如 `onvif`、`rtmp_push`），在 `target.config` 定义该协议字段；无需提升顶层 `version`。旧 App 会提示“当前版本不支持协议：xxx”，不会导入错误目标；支持该协议的 App 按新 `protocol` 分支解析。
   例如未来 ONVIF：

   ```json
   {"schema":"cammerphone.target","version":1,"target":{"name":"入口球机","protocol":"onvif","config":{"host":"192.168.88.50","port":80,"username":"admin","password":"..."}}}
   ```

2. **兼容地向现有协议追加可选字段**：可直接在 `target` 或对应 `config` 中增加新键；旧 App 忽略未知键，新 App 读取。不要给现有字段改变含义，或把原先可选字段改成必填。
3. **不兼容结构变更**：提升 `version`（如 `2`），旧 App 会提示版本不支持并拒绝导入，不会误解字段。
4. **非目标类二维码**：使用新的 `schema`（例如未来 `cammerphone.device-info`），与 `cammerphone.target` 隔离，避免串用。
5. 新协议接入时需要同步更新本文档、`TargetProtocol`、`TargetQrCodec` 的协议分支和单元测试。

## 7. 实现与测试

- 编解码：`android/app/src/main/java/top/lizhixing/cammerphone/config/TargetQrCodec.kt`
- 扫码界面：`android/app/src/main/java/top/lizhixing/cammerphone/ui/QrScanDialog.kt`
- 相机与二维码解码：`android/app/src/main/java/top/lizhixing/cammerphone/qr/QrScannerController.kt`、`QrImageDecoder.kt`
- 相机采集帧复用：`Camera2VideoSource.setAnalysisFrameListener`（按需附加 YUV_420_888 `ImageReader` 分析 target，仅重建 capture session，不关闭相机/编码器/推流）+ `StreamEngine.setQrScanFrameListener`
- 二维码解码：`QrImageDecoder.decodeLumaAutoRotate`（Y 平面直接解码，0/90/180/270° 兜底）；`QrScannerController` 处理 YUV 采集帧、预览灰度 Bitmap、权限与独立相机生命周期
- 单元测试：`TargetQrCodecTest`（全字段 GB/RTSP 编解码、默认值、KDM 风格数字字符串、字段/范围/协议/版本错误、重复判断）、`QrImageDecoderTest`（ZXing 生成 QR 解码、90° 旋转兜底、Y 平面解码与旋转兜底）。
- 实机验证（2026-12-17，MIX）：平板锁屏显示测试二维码，手机实扫并自动添加 RTSP / GB28181 目标（中文名称、TCP、密码、报警通道等全字段正确）；录像中扫码/重复扫码均提示正确，录像与推流保持运行；扫码取景框方向已修正。
