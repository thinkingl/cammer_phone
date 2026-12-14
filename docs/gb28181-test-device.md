# GB28181 测试环境与设备信息

> 这份文档记录当前联调用的平台、设备、网络和测试凭据，避免上下文丢失。
> 仅用于测试环境；凭据不要用于生产。

最后更新：2026-12-11

## 平台

| 字段 | 值 |
|---|---|
| SIP 服务器 | `172.16.240.76` |
| SIP 端口 | `33002`（UDP / TCP 均在监听） |
| 传输协议 | 国标设备默认用 **UDP** |
| 设备接入 HTTP 端口 | `32304`（平台自身服务，不是 SIP 注册口） |
| 平台 SIP ID | `32000000002000000000` |
| SIP 域 | `3200000000` |

## 设备记录

| 字段 | 值 |
|---|---|
| dev_id | `c719a1e0a775472099b52ad8d2517c71` |
| 名称 | `camapp-test2` |
| 类型 / 型号 | `device-IPC` / 固定 IPC |
| 协议 | `sip`，`local`，`parental=true` |
| 设备 SIP | `32000000001120000046`（类型码 112） |
| 设备 IP | `172.16.240.199`（平台记录字段，**忽略**，点播不按它下发） |
| 状态 | `offline`，`enabled` |
| 用户名 | **`camapp-test2`**（测试设备专用，需在 App 里填写；代码默认留空） |
| 密码 | `Camapp2026` |
| 创建 / 更新 | `2026-12-11T13:35:24+08:00` |

### 编码通道

| 字段 | 值 |
|---|---|
| 名称 | `camapp-test2-编码通道1` |
| SIP | `32000000001320000203`（类型码 132） |
| channel_id | `472e84202e7546d4aae9cfba8127cb5d` |

### 报警输入

| 字段 | 值 |
|---|---|
| 名称 | `camapp-test2-报警输入1` |
| SIP | `32000000001340001381` |
| channel_id | `7356607177e74b51ab780170df75d509` |

### 国标属性

```text
device_type_code       = 112
encode_channel_type_code = 132
video_src_count        = 1
channel_defaults       = encode ×1 + alarm ×1
direction_type         = 0
point_type             = 0
function_type          = [0]
PTZ                    = 关闭 (type 3)
store_enable           = false
address / description  = 空
install_height / lat / lon = 65535（未配置）
```

## 重要：认证用户名与 SIP 身份是两回事

平台设备记录里的用户名是：

```text
camapp-test2
```

**只用于 Digest 认证**，不要拿它替换 SIP 身份：

| 位置 | 值 |
|---|---|
| From / To / Contact / REGISTER To | `32000000001120000046`（设备 SIP ID） |
| Authorization username | `camapp-test2` |
| 密码 | `Camapp2026` |

两种常见错误都会导致平台直接返回 `403 Forbidden`（并且不一定先给 401）：

1. Authorization username 用设备 SIP ID；
2. From / To / Contact 用 `camapp-test2`。

正确组合验证结果：

```text
GB28181 启动：192.168.88.240:5060/UDP → 172.16.240.76:33002
GB28181 REGISTER 200
GB28181 Catalog 应答
GB28181 点播：172.16.240.76:<port> ssrc=...
GB28181 媒体发送 172.16.240.76:<port>
```

## 网络

| 角色 | 地址 |
|---|---|
| 手机（App 所在设备，adb） | `192.168.88.240:5555`，相机/推流 |
| 开发机 | `192.168.88.102` |
| x-media RTSP server | `192.168.88.102:5544` |
| x-media RTSP 输出 | `192.168.88.102:5545` |
| 呼叫测试平板 | `192.168.88.103:5555`，运行 cu-android |
| 平台看到的 NAT 出口 | `172.16.194.145` |

> 平台设备记录里的 `172.16.240.199` 是无效记录字段，**忽略它**。
> 平台点播按 REGISTER 的源地址 / Contact 回到设备，不要用它做可达性判断。

## App 测试配置

「目标」页添加一个 GB28181 目标：

```text
平台 IP       172.16.240.76
端口          33002
SIP 传输      UDP
SIP 认证用户名 camapp-test2   # 代码默认留空 → 使用设备 SIP ID；本测试设备必须填 camapp-test2
密码          Camapp2026
SIP 域        3200000000
平台 ID       32000000002000000000
设备名称      camapp-test2
设备 SIP ID   32000000001120000046
通道 SIP ID   32000000001320000203
报警通道 SIP  32000000001340001381
```

正常日志：

```text
GB28181 启动：192.168.88.240:5060/UDP → 172.16.240.76:33002
GB28181 REGISTER 200
GB28181 Catalog 应答 (...)
GB28181 点播：172.16.240.76:<port> ssrc=...
GB28181 媒体发送 172.16.240.76:<port> (local ...)
```

## 呼叫/对讲验证（2026-12-14）

- 平台向 Cammer 下发 `Broadcast`，`SourceID=32000000001360000001`，
  `TargetID=32000000001120000046`。
- Cammer 回 `BroadcastResponse`（必须元素形式，属性形式平台回 404）。
- Cammer 主动向 `SourceID@172.16.240.76:33002` 发 audio-only INVITE，
  `m=audio ... RTP/AVP 8` / PCMA，SSRC 必须无符号。
- 平台 100 Trying → 200 OK → Cammer ACK → G.711 音频下发，
  呼叫成功。
- 详细流程见 [`docs/audio-talkback.md`](audio-talkback.md) §8。

## 备注

- 平台可能保留旧注册绑定；如果确认认证用户名/密码正确仍 403，先在平台上删除/强制离线旧设备记录。
- 认证用户名只影响 Digest；SIP 身份始终用设备 SIP ID。
- App 停止 GB 目标时会先发送 `REGISTER Expires: 0` 注销。
- 当前 TCP 支持的是 **SIP 信令 TCP**；如果平台 INVITE 要求 `TCP/RTP/AVP` 媒体，仍会返回 488。
