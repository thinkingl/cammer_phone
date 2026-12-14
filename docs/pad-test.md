# 平板 RTSP / GB28181 测试

最后更新：2026-12-14

## 1. 设备与链路

- 平板：Xiaomi Pad 6（`23046RP50C` / `liuqin`），Android 15 / API 35
- 屏幕：1800×2880，横屏使用
- 相机可用输出尺寸（后摄）包含：
  `4080x3060、4080x2550、3840x2160、1920x1080、1440x1080、1280x960、1280x720 ...`
- 相机固定帧率：24fps、30fps（没有 25fps 固定模式）

测试链路：

```text
平板 Camera2 → GL（旋转 + OSD）→ H.264
  ├─ RTSP push → x-media 5544/cammer_pad
  │    → x-media input → pipe → RTSP output 5546
  └─ GB28181 → 172.16.240.76:33002
```

## 2. x-media 新输入

本次为平板新建：

```text
input:  cammer_pad_test
  id:   68250476-402e-757b-f1db-620beeb9143b
  type: rtsp
  url:  rtsp://127.0.0.1:5544/cammer_pad
  transport: tcp
  audio_enable: false

output: cammer_pad_out
  id:   4091d1d0-2a39-b9ac-cb45-21a95010e6f8
  type: rtsp
  mode: server
  addr: :5546
  transport: tcp

pipe:   ba2b0456-e2fb-cc93-60bb-ef68c2dece58
  input → output
```

拉流地址：

```text
rtsp://192.168.88.102:5546/live/4091d1d0-2a39-b9ac-cb45-21a95010e6f8
```

状态：input / pipe / output 均为 `running`，ffprobe 能拉到
`1280x720`、`1920x1080`、`3840x2160`，随推流配置实时变化。

## 3. GB28181 入网信息

```text
平台：172.16.240.76:33002
SIP 域：3200000000
平台 ID：32000000002000000000

设备 ID：32000000001120000048
编码通道：32000000001320000204
名称：平板
用户名：ptable
密码：Ptable2026
传输：UDP
```

注册结果：

```text
GB28181 REGISTER 发送 Call-ID=4032110629@192.168.88.103
GB28181 REGISTER 响应 401 Unauthorized
GB28181 REGISTER 响应 200 OK
GB28181 REGISTER 200，设备在线
GB28181 Catalog 应答
GB28181 点播：172.16.240.76:30654 ssrc=4004
```

平台已成功下发 Catalog 和点播，App 侧持续发送 PS/RTP 媒体。
重启 App 后能复用持久化状态快速刷新 REGISTER，不需要重新申请入网。

## 4. 帧率 / 性能

测试条件：OSD 开、性能面板开、RTSP + GB28181 同时推流。

| 场景 | 实际帧率 | 发送码率 | App CPU | 温度 |
|---|---|---|---|---|
| **720p Auto / 1500kbps（默认）** | **30fps** | ~0.7–1.6Mbps | 10–11% | 40°C 左右 |
| 720p25 / 1500kbps | 24fps | ~1.1–1.6Mbps | 7–10% | 37–46°C |
| 1080p25 / 1500kbps | 24fps | ~1.5Mbps | 低 | 46°C 左右 |
| 4K25 / 1500kbps | 24fps | ~2.0Mbps | 低 | 49°C 左右 |
| 4K30 / 12000kbps | 29fps | ~15.1Mbps | 12% | 51–55°C |

结论：

- 平板性能远高于手机，4K30 + 12Mbps 可以稳定跑到 29fps；
- **默认 Auto 会直接使用摄像头最高固定档位 30fps**；
- 手动选 25fps 仍会回退到原生 24fps（相机没有 25fps 固定模式）；
- 30fps 使用原生 `30,30`，可以接近满帧；
- 运行中切换 720p → 1080p → 4K、25fps → 30fps、1500 → 12000kbps，
  都没有重新注册 GB28181，也没有重连 RTSP。

## 5. Android 15 前台服务修复

平板首次启动推流时崩溃：

```text
SecurityException: Starting FGS with type microphone ...
requires ... RECORD_AUDIO and the app must be in the eligible state
```

原因：`StreamingService` 无条件申请 `camera|microphone` 前台服务类型，
即使配置里关闭了音频。

修复：

- 根据 `config.audio.enabled` 只申请 `camera` 或 `camera|microphone`；
- `startForeground` 捕获 `SecurityException`，记录日志并停止服务，避免崩溃；
- 音频关闭时不再触发麦克风 while-in-use 校验。

修复后平板可以正常启动推流，GB28181 注册和 RTSP 推流都正常。

## 6. 平板方向适配修复

最终方案：不同设备的后摄在 `CameraProfiles` 里选择方向基准和符号。

| 设备 | 方向源 | 公式 | 竖屏 | 横屏 |
|---|---|---|---|---|
| 手机 MIX | 物理方向 device | `sensor - device` | 90° | 0° |
| 平板 Pad 6 | display rotation | `sensor + display` | 90° | 180° |

原因：

- 手机后摄用物理方向，横过来时 `deviceRotation` 变化，画面会跟着转；
- 平板把屏幕“竖起来”通常只是 pivot，物理方向可能一直为 0；
  但 `display rotation` 会从 90 变成 0，所以平板后摄必须用 display；
- 平板后摄的安装方向和手机相反，符号为 `+`，不是 `-`；
- 平板的 display 变化通过 `DisplayManager.DisplayListener` 监听，旋转后立即重算。

平板实测：

```text
横屏：sensor 90 + display 90 = 180°
竖屏：sensor 90 + display 0  = 90°
```

日志：

```text
画面方向 90°，输出 1280x720 不变，推流不中断
画面方向 180°，输出 1280x720 不变，推流不中断
```

之前的 `backOffset=180` 是 display 公式下的人工补偿；
改成平板 profile 的 `+` 符号后，等价基线是 `backOffset=0`，已迁移。
手机配置 `backOffset=0` 不变，竖屏仍是 90°。

纯逻辑测试在 `VideoRotationTest`。

## 7. 观察

- App 在横屏平板上仍按手机竖屏布局显示，居中成一条竖屏窗口；
  功能正常，但后续可以针对平板做自适应双栏布局。
- 4K 输出在平板上是原生 3840×2160 采集/编码，清晰度明显优于手机
  （手机只能从 1440×1080 放大）。
