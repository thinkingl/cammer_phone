# OSD 字幕

最后更新：2026-12-14

## 1. 首版能力

- 2 行字幕：
  - 第一行：设备名，默认取 GB28181 设备名（`camapp-test2`）；
    可以在「参数 → OSD 字幕」里改成自定义文字；留空恢复设备名。
  - 第二行：当前本地时间，格式 `yyyy-MM-dd HH:mm:ss.SSS`，毫秒精度。
- 字幕烧录到编码画面，RTSP / GB28181 / 录像都会带 OSD。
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
)
```

- `line1` 留空时解析为设备名：
  1. 第一个 GB28181 目标的 `gb.deviceName`；
  2. 否则第一个目标名称；
  3. 最后回退 `CammerPhone`。
- 「参数」页有「OSD 字幕」行，点「设置」打开：
  - 显示 OSD 开关；
  - 第一行字幕输入框（占位提示设备名）；
  - 第二行格式说明。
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
