# OSD 字幕

最后更新：2026-12-14

## 1. 首版能力

- 2 行字幕：
  - 第一行：设备名，默认取 GB28181 设备名（`camapp-test2`）；
    可以在「参数 → OSD 字幕」里改成自定义文字；留空恢复设备名。
  - 第二行：当前本地时间，格式 `yyyy-MM-dd HH:mm:ss.SSS`，毫秒精度。
- 字幕烧录到编码画面，RTSP / GB28181 / 录像都会带 OSD。
- 可选右上角详细性能面板：分辨率、实际/目标帧率、编码码率、App CPU、
  CPU 当前/限制主频、温度、电量、运行时长、在线目标数。
- 预览也显示 OSD，并与推流使用同一套文字纹理。
- **修改 OSD 参数实时生效，不重新推流，不重新注册 GB28181。**

## 2. 为什么用 GL 纹理叠加

可选的实现方式：

| 方案 | 问题 |
|---|---|
| MediaCodec 后处理 / 二次编码 | 多一次编码，性能和延迟都差 |
| SurfaceView 上盖 TextView | 只能预览看到，进不了编码码流 |
| 摄像头同时输出两个 Surface 再合成 | Camera2 输出 Surface 数量/格式受限，复杂 |
| OpenGL 纹理叠加 | 同一帧在 GL 里先画视频再画字幕，编码/预览共用，成本低 |

当前方案：

```text
Camera SurfaceTexture
  → OesRenderer 画视频（旋转 + viewport 裁切）
  → OsdRenderer 画字幕纹理（alpha 混合）
  → EGLSurface
      ├─ MediaCodec 编码
      └─ 预览 Surface
```

`OsdRenderer` 在 GL 线程里维护一张 `1280×160` 的透明位图：

1. `Canvas.drawColor(CLEAR)`；
2. 画半透明圆角背景；
3. 画第一行（sans-serif bold 40px）；
4. 画第二行（monospace 34px，本地时间毫秒）；
5. `GLUtils.texSubImage2D` 上传纹理；
6. 用一个简单纹理 shader 把纹理画到目标画面左上角。

位图只占 1280×160，按帧重绘/上传的成本远低于整帧 RGBA 上传。

## 3. 位置

- 编码输出：字幕画在输出画幅（如 1280×720）左上角。
- 预览：
  - 裁切模式：字幕画在蓝框（实际推流区域）左上角；
  - 适应/拉伸模式：字幕画在预览卡片（就是输出画幅）左上角。

这样预览里看到的 OSD 位置和平台/RTSP 画面一致。

## 4. 配置

`AppConfig` 增加：

```kotlin
data class OsdConfig(
    val enabled: Boolean = true,
    val line1: String = "",
    /** 右上角详细性能面板 */
    val perfEnabled: Boolean = false,
)
```

- `line1` 留空时解析为设备名：
  1. 第一个 GB28181 目标的 `gb.deviceName`；
  2. 否则第一个目标名称；
  3. 最后回退 `CammerPhone`。
- 「参数」页有「OSD 字幕」行，点「设置」打开：
  - 显示设备名/时间（左上角）开关；
  - 第一行字幕输入框（占位提示设备名）；
  - 第二行格式说明；
  - 右上角性能信息开关。
- OSD 设置运行中也可以修改。

## 5. 实时更新（不重启推流）

旧逻辑里「参数」页控件运行中禁用；OSD 改为纯渲染参数，单独走热更新：

```text
UI 修改 OSD
  → MainActivity.persist 检测 osd 变化
  → StreamEngine.updateOsd()
  → Camera2VideoSource.updateOsd()
  → GlVideoRenderer.updateOsd()
      - 关闭：释放字幕纹理
      - 打开/改文字：更新/创建 OsdRenderer
  → 下一帧直接生效
```

不碰：

- Camera2 采集；
- H264 编码器；
- RTSP 连接；
- GB28181 注册/INVITE/RTP 会话。

时间行本来每帧重绘，所以毫秒会持续刷新。

## 6. 测试

纯逻辑单元测试：

- `OsdGeometryTest`
  - 本地时区 + 毫秒格式（`Asia/Shanghai` 固定时区断言）；
  - 裁切模式预览蓝框位置；
  - 横屏/竖屏裁切；
  - 适应/拉伸全画幅；
  - OSD 位图比例；
  - 第一行留空时回退设备名。

运行：

```bash
cd android
./gradlew :app:testDebugUnitTest
```

真机验证：

- 预览截图：左上角 `camapp-test2` / `时间(ms)`；
- mock PS 解帧：同样的两行字幕，时间毫秒递增；
- 运行中把第一行改成 `LIVE-OSD`：
  - 预览立即变化；
  - 没有新的 `GB28181 启动/REGISTER`；
  - 没有新的 `x-media 已连接`；
  - 推流 uptime 继续累加。

## 7. 限制 / 后续

- 首版固定左上角、固定字号，不支持位置/字号/颜色配置。
- 不支持多行模板或变量占位符（如 `{device}`、`{time}`）。
- 时间按帧刷新；25fps 下毫秒显示间隔约 40ms。
- OSD 会烧进码流，平台录像也会包含。
- 如果编码器/预览需要不同字号，后续可以按 surface 尺寸分别生成纹理。

## 8. 右上角性能面板（详细诊断）

在左上角设备名/时间之外，新增一块独立的右上角性能面板。
两块 OSD 分开控制，可以只开其中一块。

### 8.1 显示内容

```text
1280x720  20/25fps
码率 1.5/1.5Mbps
APP 34%  1.67/1.67GHz↓
温度 62°C  电量 100%
运行 00:00:20  目标 2/2
```

| 行 | 内容 | 来源 |
|---|---|---|
| 1 | 分辨率、实际/目标帧率 | `hub.videoConfig` + `StreamEngine` 帧计数 |
| 2 | 实际编码码率/配置码率 | `hub.videoBytes` 每秒增量 + `VideoConfig.bitrateKbps` |
| 3 | App CPU、当前/限制主频 | `Process.getElapsedCpuTime()` + sysfs `cpufreq` |
| 4 | 最高温区温度、电量 | `thermal_zone*/temp` + `BatteryManager` |
| 5 | 运行时长、在线目标数 | `startedAt` + `TargetStatus` |

说明：

- App CPU 按全部核心归一化到 `0–100%`；例如 4 核总计 134% 会显示为 `APP 34%`。
- 主频显示 `当前/系统限制`；`↓` 表示系统限制已低于硬件最高主频的 85%，
  即发生了热降频/限频。
- 温度取所有 `thermal_zone` 的最高值；都不可读时回退电池温度。
- 目标数统计当前处于 `STREAMING` 的目标 / 已启用目标。

### 8.2 刷新与开销

- 左上角时间仍每帧刷新（毫秒精度）。
- 右上角性能面板**每秒刷新一次**：`StreamEngine` 统计线程采样后
  `Camera2VideoSource.updatePerf()` → `GlVideoRenderer.updatePerf()`，
  只重绘/上传 900×460 的小纹理。
- 除每秒一次小纹理上传外，每帧只多一次纹理绘制，成本可忽略。

### 8.3 位置

- 编码输出：右上角，距右/上边缘约输出宽度的 1.2%；
- 面板宽度约为输出宽度的 40%，最大高度不超过输出高度的 58%；
- 裁切模式预览：锚定蓝框（实际推流区域）右上角；
- 适应/拉伸模式预览：锚定预览卡片右上角；
- 性能面板开启时，左上角第一行字幕自动缩短到输出宽度的 54%，
  避免长设备名压到右侧面板。

### 8.4 告警颜色

以下情况对应行显示为橙色：

- 实际帧率低于目标的 80%；
- 当前主频低于系统限制的 70%，或系统限制低于硬件最高主频的 85%（`↓`）；
- 温度 ≥ 60°C；
- 在线目标数小于已启用目标数。

### 8.5 实时开关

「参数 → OSD 字幕 → 右上角性能信息」可以运行中开关：

```text
切换开关
  → MainActivity.persist
  → StreamEngine.updateOsd
  → Camera2VideoSource.updateOsd
  → GlVideoRenderer.updateOsd
      - 开启：创建 PerfOsdRenderer，使用最近一次指标
      - 关闭：释放性能面板纹理
  → 下一帧生效
```

不重启摄像头、编码器、RTSP 或 GB28181 注册。

### 8.6 测试

- `PerfTextTest`
  - 5 行文本包含全部分辨率/帧率/码率/CPU/主频/温度/电量/运行时长/目标；
  - 空数据占位符；
  - 运行时长格式；
  - 帧率、限频、温度、目标离线告警；
  - `↓` 限频标记。
- `OsdGeometryTest`
  - 性能面板在输出右上角且不越界；
  - 裁切预览时位于蓝框内；
  - 超宽输出时高度受限。

真机验证：

- 720p 推流时预览和 RTSP 解帧都能看到右上角面板；
- 面板数值随码率/CPU/温度/运行时长变化；
- 运行中关闭/开启性能面板，面板立即消失/恢复；
- 期间没有新的 `REGISTER` 或推流重连日志。
