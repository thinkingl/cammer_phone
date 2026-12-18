# CammerPhone

把 Android 手机变成网络摄像机 / 执法记录仪：采集前后摄像头画面和麦克风声音，硬件编码 H.264 + AAC，实时推送到监控平台和 x-media。

一期（当前）只做 Android + 实时 RTSP 推流，已在本机 x-media 上跑通端到端链路。

## 仓库结构

```
cammer_phone/
├── android/        # Android App（Kotlin + Compose，minSdk 26）
├── docs/           # 设计与协议说明
└── README.md
```

后续 iOS / macOS / Windows / Linux 等平台与 `android/` 平行建目录。协议层目前放在 Android 工程内，代码不依赖 Android API，后续可抽成 Kotlin Multiplatform 的 `commonMain`。

## 当前能力

- 前置 / 后置摄像头切换，720p / 1080p / 4K / 540p / 480p / 自定义分辨率可选
- H.264 硬件编码（MediaCodec Surface 输入），帧率支持 Auto（默认，取摄像头最高采集帧率）/ 15 / 20 / 24 / 25 / 30，关键帧默认 3s
- 运行中修改分辨率/帧率/GOP 只重建编码器和 GL 输出，相机与 RTSP/GB28181 会话保持，不重新推流/注册；只改码率直接运行时生效
- 麦克风采集 + AAC-LC 编码（16k / 32k / 44.1k，单/双声道），随 RTSP/GB28181 上行
- GB28181 语音对讲：G.711 PCMA/PCMU 播放平台音频，麦克风 G.711 上行
- 支持平台 direct audio-only INVITE 和 Broadcast 通知 + 设备 INVITE 两种对讲流程
- GB28181 SIP 注册/媒体状态持久化：进程重启复用端口/Call-ID/媒体并立即刷新 REGISTER；心跳只作探活，服务端资源被拆则自动重注册
- 画面方向：按设备 profile 使用物理方向（手机）或 display rotation（平板）+ 每摄像头校准偏移；监听物理/display 旋转，手机横竖屏和平板 pivot 都能实时更新
- 旋转手机 / 改填充模式 / 改校准角度只更新 GL 变换，不重启编码器，也不断开 RTSP / GB28181 推流
- 运行中切换前后摄像头只重开相机，复用编码器和推流会话，不会重新注册 GB28181
- 输出分辨率严格保持配置值（如 1280x720 始终输出 1280x720，不会自动变 720x1280）
- 画面填充：裁切（默认，按目标比例居中裁切）/ 适应（完整可见 + 黑边）/ 拉伸，可随时切换
- 两行 OSD 字幕：第一行设备名/自定义文字，第二行本地时间（毫秒）；运行中修改不重启推流
- 可选右上角性能面板：分辨率/帧率/码率/App CPU/主频/温度/电量/运行时长/在线目标，每秒刷新，可实时开关
- 预览策略：裁切模式显示完整画面并用蓝框标出推流区域；适应/拉伸模式直接显示最终画面
- 预览页提供「拍照」和「画面校准」弹窗（旋转 / 镜像 / 填充模式 / 重置）
- 拍照保存到 App 外部目录 `Android/data/top.lizhixing.cammerphone/files/Pictures/`
- RTSP 推流客户端：OPTIONS / ANNOUNCE / SETUP / RECORD，RTP over TCP interleaved
- 多推流目标：统一在「目标」页管理 RTSP 推流 / GB28181，添加时选择协议并填写参数
- 目标默认只读，点「修改」后编辑；保存只重连当前目标，其他目标不受影响
- 目标列表用横向标签切换，长 SIP ID 单行完整显示，支持一键复制
- 前台服务 + WakeLock + Wi-Fi Lock，锁屏/切后台继续推流
- Compose UI：预览、推流状态、目标管理、编码参数、运行日志
- 手机端编码为 **H.264 Baseline + AAC-LC**，x-media RTSP 输入可直接接收

## 构建 / 安装

```bash
cd android
./gradlew :app:assembleDebug
adb -s 192.168.88.240:5555 install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s 192.168.88.240:5555 shell am start -n top.lizhixing.cammerphone/.MainActivity

# 画面几何单元测试（生成标准测试图到 app/build/geometry-samples/）
./gradlew :app:testDebugUnitTest
```

### 签名发布 APK

发布签名配置读取本地的 `android/keystore.properties` 和 `android/keystore/cammerphone-release.jks`（均已加入 `.gitignore`，**不要提交或丢失**：后续升级必须使用同一签名密钥）：

```bash
cd android
./gradlew --no-daemon :app:assembleRelease
mkdir -p ../dist
cp app/build/outputs/apk/release/app-release.apk ../dist/CammerPhone-0.1.0-release.apk
```

校验与部署：

```bash
$ANDROID_HOME/build-tools/36.0.0/apksigner verify --verbose --print-certs dist/CammerPhone-*-release.apk
$ANDROID_HOME/build-tools/36.0.0/aapt dump badging dist/CammerPhone-*-release.apk | head -5
```

> 发布包使用独立发布密钥签名，与本地 `app-debug.apk`（Android debug keystore）签名不同；已安装 debug 版的设备需先卸载或清除旧签名包才能覆盖安装 release 版。

包名：`top.lizhixing.cammerphone`。

> 小米 MIX（Android 8）首次安装需要在开发者选项里打开「USB 安装」，安装时在手机上点「继续安装」。
> 首次启动需要在手机上允许「相机」「麦克风」权限；MIUI 可能还需要在权限管理里允许相机/录音。

## x-media 接入方式（推送）

x-media 的 RTSP server（默认 `:5544`）支持接收 RTSP 推流（`OnAnnounce` 接受任意 path），但 x-media 的「RTSP 输入端」本身是拉流客户端。因此当前链路是：

```
手机 CammerPhone
  │  RTSP ANNOUNCE + RTP/AVP/TCP
  ▼
x-media RTSP server :5544  (/cammer_phone)
  │  x-media RTSP 输入（transport=tcp）拉同一 path
  ▼
x-media pipe → RTSP 输出 :5545 / HTTP-FLV / GB28181
```

手机 App 默认推流地址：

```
rtsp://192.168.88.102:5544/cammer_phone
```

x-media 本机开发环境对应的对象（本机测试时创建）：

| 对象 | 配置 |
|---|---|
| RTSP 输入 | `rtsp://127.0.0.1:5544/cammer_phone`，`transport=tcp`，`reconnect=true` |
| RTSP 输出 | `:5545`，`mode=server` |
| Pipe | 输入 → 输出 |

验证：

```bash
# x-media 输出拉流
ffprobe -rtsp_transport tcp rtsp://127.0.0.1:5545/live/<output_id>

# 直接看手机推流（需要另起一个 RTSP 接收端）
ffplay -rtsp_transport tcp rtsp://192.168.88.102:5544/cammer_phone
```

> 手机 App 的「RTSP 推流地址」在 UI 的「目标」页可改，支持添加多个目标。

## 编码参数建议

| 项 | 默认 | 说明 |
|---|---|---|
| 分辨率 | 1280x720 | 支持 4K/1080p/720p/540p/480p 等常用组合和自定义宽高；编码器不支持时自动回退 |
| 帧率 | Auto | 自动使用摄像头最高采集帧率；也可选 15/20/24/25/30 |
| 视频码率 | 1500 kbps | 可调 1000–20000 |
| 关键帧 | 3 s | 新客户端/断线重连快速出图 |
| 方向 | 自动 | 手机按物理方向、平板按 display rotation；叠加每摄像头校准偏移 |
| 音频 | 16 kHz 单声道 AAC-LC 48 kbps | 语音场景足够，带宽友好 |

## 画面几何（旋转 / 裁切 / 适应 / 拉伸）

完整设计、公式、当前设备数值和验收方法见：

- [`docs/video-geometry.md`](docs/video-geometry.md)

核心约束：输出分辨率始终为配置值；旋转矩阵只做旋转；裁切/适应/拉伸只通过
`glViewport` 完成，viewport 宽高比严格等于内容宽高比，因此 CROP / FIT 不会改变
物体比例。旧实现把非等比缩放塞进纹理矩阵，会在部分 HAL 上把画面拉成条纹。

## 相机方向兼容性

不同 ROM/HAL 的 `SurfaceTexture` transform 不一致：有的返回单位矩阵，有的已经包含 90°/180° 旋转甚至翻转。应用层如果再按 `SENSOR_ORIENTATION` 旋转一次，就会在这类设备上多转 90°。

当前实现：

1. 始终使用 `SurfaceTexture.getTransformMatrix()` 采样；
2. 在 GL 首帧解析 transform 的 2x2 旋转部分，计算 `effectiveRotation = 期望旋转 - transform 旋转`；
3. 输出方向（横/竖）由设备重力方向单独决定，与旋转角解耦；
4. 前后摄分别保存「自动方向偏移 + 镜像」；旋转手机时始终按重力方向重新计算；
   - 前摄开启镜像：`sensor + device`
   - 前摄关闭镜像：`sensor - device`（否则横屏会倒）
5. MIX 默认：前置偏移 0° + 镜像关，后置偏移 0° + 镜像开；其他机型默认偏移 0° + 镜像关；
5. 编码器不支持自定义分辨率时自动回退。

仍建议在多台设备（API 26 legacy HAL、Android 10+ full HAL、不同厂商）上跑校准图验证。

## 预览页 UI（B + D 已实现）

预览页按评审选择实现 **B + D**：

- 手机/平板竖屏：固定底栏（推流/录像状态 + 开始/停止推流、开始/停止录像、拍照、切前置/切后置）+ 中间内容滚动；
- 宽屏/横屏：自适应双栏，左预览与状态，右操作/录像状态/当前目标；手机与平板均已实测；
- 保留画面校准弹窗、录像错误、最近错误、空目标提示和全部状态文案。

设计说明、完整设计图与实现记录：

- [`docs/preview-ui-redesign.md`](docs/preview-ui-redesign.md)
- [`docs/design/preview-states.png`](docs/design/preview-states.png)（状态与画面校准弹窗共用示意）

## 性能实测

当前手机硬编/绘图/摄像头输出上限，以及 720p、1080p、4K 实测和运行中切换分辨率的数据：

- [`docs/performance.md`](docs/performance.md)

## 本地录像

- 预览页录像开关，参数页配置录像目录、最大占用空间、片段时长；录像独立于任何协议目标，没推流也能录，停止推流不影响录像
- 录像状态自动保存：App 被强杀/后台回收/重新启动后，回到 App 自动恢复录像（仅录像模式，不自动重连推流目标）；强杀产生的半截片段会自动恢复
- 录像音视频（H.264 + AAC），分段落盘，超过容量循环覆盖最旧片段
- GB28181 录像查询（RecordInfo）、历史回放（Playback INVITE / PS/RTP）、VCR（Pause/Resume/Seek/Scale/Fast/Stop）
- 录像独立于 GB28181，多 GB 目标共用同一份录像；空间不足时录像优先，必要时终止回放并删除片段
- 设计、实现与自测记录：[`docs/recording.md`](docs/recording.md)

## GB28181 GPS 上报

响应平台 `SUBSCRIBE` 的 `MobilePosition` 订阅，通过 SIP `NOTIFY` 周期性上报 Android 定位（2022 A.2.5.6 批量格式）：

- 兼容 KDM 平台把 GPS 订阅 `Event` 头写成 `Catalog` 的差异；NOTIFY 回显订阅 Event 头
- 订阅 200 OK 携带 MANSCDP XML 应答；支持 `Expires: 0` 取消、订阅刷新、过期自动停止
- 仅订阅期间监听定位（GPS/网络/融合/被动）；过滤过期缓存和非法坐标
- 推流时申请定位权限，拒绝定位不阻塞推流/录像；Android 10+ 前台服务带 location 类型
- 设计、兼容点与实测记录：[`docs/gps-mobile-position.md`](docs/gps-mobile-position.md)

## OSD 字幕

两行字幕、GL 纹理叠加、预览/推流一致、实时修改不重启推流的实现和测试：

- [`docs/osd.md`](docs/osd.md)

## 音频与语音对讲

上行 AAC 音频和 GB28181 G.711 对讲的设计、流程、限制和验证方式见：

- [`docs/audio-talkback.md`](docs/audio-talkback.md)

## GB28181 状态恢复

SIP 注册、Call-ID/CSeq、本地端口、注册有效期和视频媒体目标都会持久化。
App 被杀后重启会先心跳探活，能恢复就不重新 REGISTER；服务端资源已拆则自动重注册。

- [`docs/gb28181-sip-state.md`](docs/gb28181-sip-state.md)

## 测试环境

平台、设备、通道、用户名/密码和网络地址记录在：

- [`docs/gb28181-test-device.md`](docs/gb28181-test-device.md)

> 重点：平台设备记录的用户名 `camapp-test2` **只用于 Digest 认证**；
> SIP 的 From / To / Contact / REGISTER To 仍然使用设备 SIP ID。

## 扫码添加目标

「目标」页提供「扫码添加」，扫描平台侧按规范生成的目标二维码即可自动解析并添加目标（无需逐项手填）：

- 规范：`cammerphone.target` v1，UTF-8 JSON，包含目标名称、启用状态、协议及全部配置（RTSP / GB28181）
- 版本化 + `protocol`/`config` 分层设计，后续可扩展其它协议；未知协议/版本会明确拒绝
- 推流/录像中扫码按需消费相机 YUV 采集帧（不经过 OSD/性能面板、不关闭编码器/推流）；未推流时使用后置相机独立扫码
- 自动去重、明确错误提示
- 完整规则与扩展示例（给平台侧工具）：[`docs/target-qr-code.md`](docs/target-qr-code.md)

## GB28181 接入（一期）

在「目标」页点「+ 添加」，协议选择 `GB28181`，即可作为 GB28181 设备注册到监控平台
（UDP 信令 + UDP PS/RTP）。旧配置里的顶层 `gb` 会自动迁移成一个 GB28181 目标：

- REGISTER + Digest 摘要认证、心跳、注销
- 目录 / 设备信息 / 设备状态 / 基本参数查询应答
- INVITE 点播 → PS(H.264 + AAC/ADTS) → RTP(PT 96) 推流，BYE 停止
- 平台默认：`172.16.240.76:33002`，SIP 域 `3200000000`，平台 ID `32000000002000000000`
- 测试设备：`32000000001120000046`，通道 `32000000001320000203`，报警通道 `32000000001340001381`
- 默认密码在目标卡片的 GB28181 参数里配置，保存后重新开始推流生效
- RTP 负载默认 1200 字节，降低 NAT/VPN 路径分片丢包概率
- 支持 SIP 传输 UDP / TCP（TCP 媒体暂未支持）；SIP 认证用户名留空时使用设备 SIP ID
- 目标卡片默认只读，点「修改」后编辑，保存后只重连该目标

> 已在 2026-12-11 真机验证：注册到 172.16.240.76:33002（UDP）成功，Catalog 正常，
> 平台预览出图。关键兼容项：RTP MTU 1200、SDP 使用 NAT 学习到的公网 IP。

## 已知限制 / 下一步

- 一期只实现 RTSP 推流；RTSP Server（别人来拉）、ONVIF、GB28181 放后续。
- ONVIF 不是媒体协议，而是设备发现/控制协议，后续会在 RTSP 基础上加 WS-Discovery + SOAP（Profile S）。
- 二期 GB28181：复用 H.264/AAC 编码数据，新增 SIP UAC + MANSCDP XML + PS/RTP 封装；可参考 `x-media/server/internal/gb28181` 的 Go 实现。
- iOS/桌面端需要重写采集/编码层，协议层可复用。
- 当前 UI 每个 Tab 的内容控制在单屏内，避免 Android 8 + Adreno 在超长 Compose 内容下的合成异常；后续可改为分页/分屏硬件加速方案。
- 语音对讲只支持 G.711 PCMA/PCMU；TCP 媒体对讲、G.722/AAC 对讲暂未支持。
- 扬声器播放 + 麦克风上行可能产生回声，依赖设备系统回声消除。

## 测试设备

- Xiaomi MIX（lithium），Android 8.0 / API 26，arm64-v8a
- adb：`192.168.88.240:5555`
- 本机：`192.168.88.102`，x-media `:18090`（HTTP）/ `:5544`（RTSP server）
