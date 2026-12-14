# 摄像头画面几何设计（旋转 / 裁切 / 适应 / 拉伸）

> **维护规则：任何修改摄像头采集方向、GL 渲染、viewport、预览蓝框、编码分辨率的改动，
> 必须同步更新本文档，并运行 `./gradlew :app:testDebugUnitTest`。**
>
> 设计目标：输出分辨率严格保持配置值（默认 `1280x720`），画面按物理方向转正，
> 裁切/适应/拉伸的几何结果可预测、可测试，预览与推流不再各自一套算法。

---

## 1. 不变量

1. 推流输出尺寸永远是配置的 `Wo × Ho`，默认 `1280×720`，**不随手机方向交换宽高**。
2. 画面内容以「物理上方」为上。
3. 三种填充语义：

| 模式 | 英文 | 行为 |
|---|---|---|
| 裁切（默认） | `CROP` / cover | 等比放大铺满输出，超出部分裁掉，**不改变物体比例** |
| 适应 | `FIT` / contain | 等比缩放到完整可见，剩余区域黑边，**不改变物体比例** |
| 拉伸 | `STRETCH` | 非等比铺满，允许变形 |

4. 除 `STRETCH` 外，任何形状在输出里都保持原有宽高比。

---

## 2. 三个坐标系

| 坐标系 | 含义 | 尺寸 / 比例 |
|---|---|---|
| B（buffer） | Camera2 输出给 `SurfaceTexture` 的原始帧 | `Ws × Hs`，如 `1280×960` |
| C（content） | 旋转/镜像到物理正立后的内容 | `Wc × Hc`，`Ac = Wc / Hc` |
| O（output） | 编码器 / 推流画幅 | `Wo × Ho`，`At = Wo / Ho` |

B 是各向同性像素。C 只是 B 做 90° 整数倍旋转（可能带镜像），所以
`Ac` 只可能是 `Ws/Hs` 或 `Hs/Ws`。

代号：

- `S` = `SENSOR_ORIENTATION`
- `D` = 设备相对自然方向的旋转（竖屏 `0`，横屏 `90/270`）
- `mirror` = 当前摄像头是否镜像
- `offset` = 每台摄像头独立校准偏移（0/90/180/270）

---

## 3. 旋转

### 3.1 期望旋转角

```text
后摄:              θ0 = (S - D + 360) % 360
前摄 + mirror:     θ0 = (S + D) % 360
前摄 + 不 mirror:  θ0 = (S - D + 360) % 360
θ = (θ0 + calibrationOffset) % 360
```

### 3.2 内容方向

```text
portrait = (θ % 180 == 90)
Ac = portrait ? Hs / Ws : Ws / Hs
```

当前测试机后摄 `S=270`、竖屏 `D=0`、offset `0`：

```text
θ = 270
C = 960 × 1280
Ac = 0.75
```

### 3.3 SurfaceTexture transform

HAL 给的 `T` 可能已经包含 90° 旋转、镜像，甚至自己的 crop。应用层不假设它是什么：

1. 从 `T` 解析出已有旋转 `Trot`；
2. 只补差值：`φ = (θ - Trot + 360) % 360`；
3. 最终纹理矩阵：

```text
M = R(φ) · T
```

**M 里只允许旋转/镜像，不允许任何缩放。** 这是 2026-12 修复画面拉伸的核心约束。

镜像作用在旋转后的屏幕坐标系，避免 180° 时变成上下翻转。

---

## 4. 裁切 / 适应 / 拉伸：viewport 方案

顶点永远是 NDC 全屏 quad，纹理坐标永远是 `0..1`：

```glsl
vTexCoord = (uTexMatrix * aTexCoord).xy;
```

变换只在 `glViewport` 上做。目标 framebuffer 仍是 `Wo × Ho`，viewport 超出
framebuffer 的部分由 GL 自动裁掉。

设：

```text
target = Wo / Ho
```

### 4.1 STRETCH

```text
viewport = (0, 0, Wo, Ho)
```

整幅 C 被非等比拉到输出，允许变形。

### 4.2 CROP（cover）

内容更窄（`Ac < At`）——以宽为准，高度溢出：

```text
Vh = round(Wo / Ac)          // > Ho
viewport = (0, round((Ho - Vh) / 2), Wo, Vh)
```

内容更宽（`Ac > At`）——以高为准，宽度溢出：

```text
Vw = round(Ho * Ac)          // > Wo
viewport = (round((Wo - Vw) / 2), 0, Vw, Ho)
```

相等时就是全屏。

### 4.3 FIT（contain）

内容更宽（`Ac > At`）——以宽为准，上下留黑边：

```text
Vh = round(Wo / Ac)          // < Ho
viewport = (0, round((Ho - Vh) / 2), Wo, Vh)
```

内容更窄（`Ac < At`）——以高为准，左右留黑边：

```text
Vw = round(Ho * Ac)          // < Wo
viewport = (round((Wo - Vw) / 2), 0, Vw, Ho)
```

黑边由 `glClearColor(0,0,0,1)` 填充。注意 `glClear` 不受 viewport 限制，
会清空整个 framebuffer，这是期望行为。

### 4.4 为什么不会拉伸

CROP / FIT 的 viewport 宽高比严格等于 `Ac`：

```text
viewport.width / viewport.height == Ac
```

两个轴的缩放因子相同：

```text
kx = viewport.width  / Wc
ky = viewport.height / Hc
kx == ky
```

所以圆还是圆、正方形还是正方形。区别只是 framebuffer 保留了多少内容。

### 4.5 当前设备的实际数字

```text
Ws×Hs = 1280×960
C     = 960×1280, Ac = 0.75
O     = 1280×720, At = 1.7778
```

CROP：

```text
Vh = 1280 / 0.75 = 1706.67 → 1707
y  = (720 - 1707) / 2 = -493
viewport = (0, -493, 1280, 1707)
可见高度 = 720 / 1707 = 42.2%
```

FIT：

```text
Vw = 720 * 0.75 = 540
x  = (1280 - 540) / 2 = 370
viewport = (370, 0, 540, 720)
左右黑边各 370px
```

STRETCH：

```text
viewport = (0, 0, 1280, 720)
```

---

## 5. 预览与推流的一致性

同一帧、同一个 GL 线程里画两次，**共用同一个 `M` 和同一个 `Ac`**：

1. 绑定 encoder EGLSurface：
   ```text
   VideoGeometry.viewport(Ac, Wo, Ho, fillMode)
   ```
2. 绑定 preview EGLSurface：
   ```text
   VideoGeometry.viewport(Ac, pw, ph, fillMode)
   ```

预览策略：

| 模式 | 预览卡片比例 | GL 预览绘制 | UI 叠加 |
|---|---|---|---|
| `CROP` | `Ac`（完整内容） | 全屏显示完整内容 | 蓝框标出 `At` 裁切区域，框外压暗 |
| `FIT` | `At`（输出比例） | 按 FIT viewport 绘制，带黑边 | 无 |
| `STRETCH` | `At`（输出比例） | 全屏拉伸 | 无 |

所以：

- CROP 模式预览看到的是「完整画面 + 最终推流区域蓝框」；
- FIT / STRETCH 模式预览看到的就是最终输出（WYSIWYG）；
- 两条路径的旋转矩阵完全一致，只有 viewport 目标尺寸不同。

### 5.1 蓝框几何

在完整内容框 `boxW × boxH`（比例 = `Ac`）里，目标比例的居中裁切框：

```text
Ac < At:  guide = (0, (boxH - boxW/At)/2, boxW, boxW/At)
Ac > At:  guide = ((boxW - boxH*At)/2, 0, boxH*At, boxH)
```

它与 CROP viewport 的可见区域严格对应：

```text
guide.height / boxH == Ho / Vh   // Ac < At
guide.width  / boxW == Wo / Vw   // Ac > At
```

### 5.2 旋转手机不重启推流

旋转手机只改变 `θ`、`Ac` 和填充区域，**编码分辨率、码率、帧率、关键帧间隔都不变**，
服务端不需要感知，也不应该重连。

实现路径：

```text
OrientationEventListener
  -> Camera2VideoSource.applyOrientation()
  -> GlVideoRenderer.updateTransform(rotation, mirror, fillMode, aspect)
  -> 下一帧用新的 R(φ) 和 viewport 绘制
```

- `GlVideoRenderer` 的 `SurfaceTexture`、EGL context、编码器 input surface 全部保持不变；
- RTSP ANNOUNCE/RECORD、GB28181 REGISTER/INVITE 和 RTP 会话全部保持不变；
- 每帧重新解析 `SurfaceTexture` transform，避免旋转后 display rotation 变化导致 `T` 变了而应用层还按首帧角度计算；
- 预览卡片比例通过 `onPreviewGeometryChanged` 立即更新，`TextureView` 尺寸变化只重建预览
  EGL surface，不影响编码器。

「是否需要重建管线」的判定收敛到
`VideoConfig.requiresEncoderRestart(next)`：

| 变化 | 是否重启编码器/推流 |
|---|---|
| 旋转、镜像、填充模式、校准 offset、镜像开关、前后摄切换 | 否 |
| 分辨率、帧率、码率、关键帧间隔 | 是（当前实现） |

> 编码参数变化后续也应该走媒体层带内更新：
> RTSP 保持会话并发送新的 SPS/PPS（必要时 re-ANNOUNCE / SET_PARAMETER），
> GB28181 在 PS 里携带新的 SPS/PPS 或对已有 SIP 会话 re-INVITE。
> 当前代码在 `StreamEngine.updateVideoTransform()` 里留了 TODO，先保证旋转/裁切/校准不中断。

### 5.3 前后摄切换不重启推流

切换前后摄像头和旋转手机类似，属于「画面源变化」，不是编码参数变化：

1. 只关闭旧的 `CameraCaptureSession` / `CameraDevice`；
2. 保留 `H264Encoder`、`GlVideoRenderer`、EGL context 和 Camera2 输出 `Surface`；
3. 用新摄像头重新 `openCamera`，复用同一个 GL `SurfaceTexture`；
4. 更新 GL 的采集尺寸、旋转/镜像/viewport；
5. 请求一个关键帧，让平台/RTSP 端尽快拿到新画面的 IDR；
6. RTSP ANNOUNCE/RECORD、GB28181 REGISTER/INVITE/RTP 全部保持不动。

所以切换前后摄时，GB28181 目标不会重新注册，推流不会中断。

### 5.4 预览自身的二次缩放

`TextureView` 的 Surface buffer 尺寸必须等于 View 尺寸，并且卡片比例要与
`VideoGeometry` 使用的比例一致。否则 GL 里比例对了，`TextureView` 又会把
buffer 拉进不同比例的 View，预览就会假性变形。

`CameraPreview` 在 `onSurfaceTextureSizeChanged` 里重新发布 Surface，布局稳定后
以最终尺寸为准。

---

## 6. 旧实现为什么会「拉得很厉害」

旧实现把裁切做成纹理坐标上的非等比缩放，再乘进纹理矩阵：

```text
M = C · R · T
C = scale(sx, sy) around (0.5, 0.5)
```

问题：

1. `T` 来自 HAL，可能已经包含 90° 旋转/镜像；`C` 在纹理坐标空间缩放，
   旋转后缩放轴和屏幕轴不再一一对应。
2. 组合后的采样坐标会超出 `[0,1]`。
3. 纹理是 `GL_CLAMP_TO_EDGE`，越界采样会把边缘像素拉成条纹。
4. 预览用的是另一个目标比例，和推流不是同一套裁切参数，问题被预览掩盖。

现象：灯变成横向长条/椭圆，预览里却是圆的。

现在的做法：**M 只含旋转；裁切/适应/拉伸全部由 viewport + framebuffer 裁剪完成，
不存在越界采样。**

---

## 7. 实现位置

| 文件 | 职责 |
|---|---|
| `android/.../media/VideoGeometry.kt` | 纯函数：viewport、蓝框、可见比例 |
| `android/.../media/GlVideoRenderer.kt` | GL 首帧解析 transform、应用旋转、双 surface 绘制 |
| `android/.../media/OesRenderer.kt` | 全屏 quad + 外部纹理 shader，`drawViewport` |
| `android/.../media/Camera2VideoSource.kt` | 选采集尺寸、计算 `Ac` / `θ`、启动管线 |
| `android/.../ui/MainScreen.kt` | 预览卡片比例、蓝框 `CropGuide`、填充模式选择 |
| `android/.../config/AppConfig.kt` | `FillMode` 与持久化（兼容旧 `crop` 布尔值） |

---

## 8. 测试

### 8.1 运行

```bash
cd android
./gradlew :app:testDebugUnitTest
```

样例图输出到：

```text
android/app/build/geometry-samples/
```

包含：

- `01_source_portrait_960x1280.png`：竖屏标准测试图
- `02_stream_crop_1280x720.png`：CROP 结果
- `03_source_landscape_1280x960.png`：横屏标准测试图
- `04_stream_crop_landscape_1280x720.png`
- `05_stream_fit_1280x720.png`：FIT 结果
- `06_stream_stretch_1280x720.png`：STRETCH 结果（圆变宽椭圆，符合预期）
- `07_preview_crop_guide_720x960.png`：CROP 预览 + 蓝框
- `08_preview_fit_960x540.png`：FIT 预览

### 8.2 测试图约定

- 深灰底 + 网格：观察缩放和裁切；
- 中央白色圆：量宽高比。CROP / FIT 必须仍是 `1.0`，STRETCH 必须等于
  `At / Ac`；
- 四角红/绿/蓝/黄方块：判断哪些区域被裁掉；
- 预览图额外有半透明压暗 + 蓝色描边。

### 8.3 覆盖的断言

- viewport 数值表（CROP / FIT / STRETCH）；
- 多种内容比例 × 多种目标尺寸：viewport 比例 = `Ac`、居中、CROP 覆盖、FIT 内接；
- 蓝框比例与推流可见比例严格相等；
- CROP：圆不变形、居中、无黑边、上下角标被裁掉；
- FIT：圆不变形、左右黑边、四角完整可见；
- STRETCH：圆按预期比例变形、无黑边、四角完整可见；
- 预览蓝框：蓝线位置、框外压暗、框内不变、与推流可见带一致；
- FIT 预览与推流 WYSIWYG 一致。

### 8.4 真机 / 平台验收（单元测试之后）

1. 笔记本全屏显示正方形二维码/棋盘格，手机与屏幕平行；
2. PS / RTSP 解帧后测二维码外框宽高比，应为 `1.00 ± 2%`；
3. App 预览截图里测同一个框，两边比例应一致；
4. 竖屏/横屏 × 前/后摄 × 镜像 × 校准 offset，输出始终 `1280×720`。

---

## 9. 变更记录

| 日期 | 变更 |
|---|---|
| 2026-12-11 | 初版：viewport 替代纹理坐标裁切；新增 `FIT`；补充标准图单元测试 |
| 2026-12-11 | 旋转/镜像/填充/校准改为运行中更新 GL，不重启编码器和 RTSP/GB28181 会话；宽高比改由最终旋转角决定 |
