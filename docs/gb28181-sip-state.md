# GB28181 SIP 状态持久化与快速恢复

最后更新：2026-12-14

## 1. 目标

App 进程被杀/重启后，不必立刻重新 REGISTER，也不需要等平台旧绑定超时：

1. 复用上次的本地 SIP 端口、Call-ID、CSeq、SN；
2. 恢复上次的视频媒体发送目标（RTP 目的 IP/端口/SSRC），视频尽快续上；
3. **始终刷新一次 REGISTER**，让平台重新确认设备在线；
4. 心跳 MESSAGE 只用于探活，`200 OK` 不能单独证明平台登记在线；
5. 如果平台资源已经拆掉，心跳失败/注册失败后自动重连重注册；
6. 正常停止 App 时先注销并清空持久化状态，下次是干净注册。

## 2. 持久化状态

每个 GB28181 目标使用自己的 `targetId` 作为 key，存到
`SharedPreferences: gb_sip_state`。

字段：

| 字段 | 说明 |
|---|---|
| fingerprint | 平台 IP/端口、平台 ID、SIP 域、设备 ID、用户名、传输协议 |
| localIp / localPort | 上次绑定的本地 SIP 地址/端口 |
| registered | 上次是否注册成功 |
| callId | 上次注册的 SIP Call-ID |
| cseq / sn | 注册/心跳事务号 |
| publicIp | 从平台响应 Via `received=` 学到的 NAT 公网 IP |
| lastRegisterAt / lastKeepaliveAt | 时间戳 |
| expiresAt | 注册过期时间（提前 60s 刷新） |
| mediaDestIp / mediaDestPort / mediaSsrc | 上次视频点播的平台媒体目标 |

存储格式是纯文本，便于单测和排查：

```text
v=1
fingerprint=172.16.240.76|33002|32000000002000000000|3200000000|32000000001120000046|camapp-test2|UDP
localIp=192.168.88.240
localPort=5060
registered=1
callId=1609615657@192.168.88.240
cseq=2108
sn=1
publicIp=172.16.194.145
lastRegisterAt=...
lastKeepaliveAt=...
expiresAt=...
mediaDestIp=172.16.240.76
mediaDestPort=30554
mediaSsrc=3946
```

旧版本 JSON 状态会被识别为无效，自动走一次干净注册。

## 3. 启动恢复流程

```text
读取状态
  ├─ 没有状态 / fingerprint 变化
  │    → 新 Call-ID 正常 REGISTER
  ├─ 状态有效（registered=true 且 expiresAt > now+30s 且 localIp/localPort 未变）
  │    → 绑定原本地端口
  │    → 恢复视频媒体
  │    → 立即刷新 REGISTER（沿用旧 Call-ID/CSeq）
  │       ├─ 200 → 平台重新确认在线
  │       └─ 失败 → 重试；必要时换新 Call-ID
  └─ 状态过期 / 未注册 / IP 或端口变化
       → 重新 REGISTER
         ├─ IP/端口未变 → 第一次沿用旧 Call-ID
         └─ 否则 → 新 Call-ID
```

> 重要：Keepalive 是 MESSAGE 事务，平台 SIP 层可能回 200，但设备注册
> 绑定已经丢失，平台业务状态仍显示离线。因此启动恢复必须刷新 REGISTER，
> 不能只凭心跳 200 就认为“在线”。

- 重新 REGISTER 前会先判断 `expiresAt`，提前 60 秒刷新绑定；
- 心跳失败会清掉持久化的视频媒体目标，避免一直向已拆的媒体地址发 RTP；
- 重连后本地端口没变才继续沿用旧 Call-ID；
- REGISTER 的每次发送、响应/超时都会写日志；认证挑战和最终状态也会打印；
- 心跳发送/响应会带 Call-ID 打印，便于区分“SIP 可达”和“注册在线”。

## 4. 视频媒体恢复

收到平台视频 INVITE 后，把：

- `c=IN IP4` 的媒体 IP；
- `m=video` 的端口；
- `y=` / 实际发送 SSRC；

写入状态。重启时如果这些字段存在，就重新创建 `GbMediaSession`，
使用同一个 SSRC 向原目标继续发 PS/RTP。

如果平台已经拆掉媒体资源，恢复的 RTP 会被丢弃；心跳失败/注册刷新后，
平台重新 INVITE 时再用新的媒体目标覆盖。

## 5. 正常停止 vs 进程被杀

| 场景 | 行为 |
|---|---|
| 用户点“停止推流” | 发送 `REGISTER Expires: 0`，清空持久化状态 |
| App 进程被杀/崩溃/系统回收 | 状态保留，下次启动快速恢复 |
| 服务端注册被拆 | 心跳失败 → 清媒体 → 重新 REGISTER |
| 配置（平台/设备/用户名/传输）改变 | fingerprint 不匹配 → 重新 REGISTER |

## 6. 单元测试

代码：

- `app/src/test/java/.../protocol/gb28181/SipStateCodecTest.kt`
- `app/src/test/java/.../protocol/gb28181/SipRecoveryTest.kt`

覆盖场景：

### 状态编码

- 完整字段往返；
- 可选字段为空；
- 负数/边界数值（CSeq、SN、SSRC、Long.MAX）；
- registered=false；
- 未知字段忽略；
- 缺少 fingerprint 拒绝；
- 版本不匹配拒绝；
- 旧 JSON / 空串 / 垃圾数据拒绝；
- CRLF 兼容；
- 值里包含 `=`；
- 可选字段缺省。

### 恢复策略

- 无状态 → 重新注册；
- 有效状态 → 状态/端口/Call-ID 可复用，但仍刷新 REGISTER；
- fingerprint 变化 → 重新注册且不复用；
- 本地 IP 变化 → 重新注册且不复用；
- 本地端口变化 → 重新注册且不复用；
- 本地端口为 0 → 不恢复；
- 注册过期 / 进入 30 秒安全窗口 → 重新注册，可复用 Call-ID；
- 过期边界（now+30s / now+30s+1）；
- registered=false → 不恢复，可复用 Call-ID；
- Call-ID 为空/空白 → 不复用；
- 心跳成功 → SIP 可达、保留媒体（在线状态仍以 REGISTER 200 为准）；
- 心跳失败 → 标记未注册、清媒体、可复用 Call-ID；
- 模拟“服务端资源被拆”路径；
- 重连时端口不变才复用 Call-ID；
- 媒体恢复需要目的 IP 和非零端口；
- 注册过期时媒体状态仍可独立判断；
- CSeq/SN 只前进不回退；
- expiresAt=0 不恢复。

运行：

```bash
cd android
./gradlew :app:testDebugUnitTest
```

当前共 52 个 JVM 测试，其中 SIP 状态编解码/恢复策略 32 个。

## 7. 真机验证

用本地 mock 平台验证：

首次启动：

```text
GB28181 REGISTER 发送 Call-ID=...
GB28181 REGISTER 响应 401 Unauthorized
GB28181 REGISTER 响应 200 OK
GB28181 REGISTER 200，设备在线
GB28181 媒体发送 ...
GB28181 点播：... ssrc=12345678
```

强制杀掉 App 后重启：

```text
GB28181 恢复状态：192.168.88.240:5060 剩余 ...s (valid)，刷新注册
GB28181 恢复视频会话：... ssrc=12345678
GB28181 开始注册（复用 Call-ID）
GB28181 REGISTER 发送 Call-ID=...
GB28181 REGISTER 响应 200 OK
GB28181 REGISTER 200，设备在线
GB28181 心跳发送 Call-ID=...
GB28181 心跳响应 200 Call-ID=...
```

关键修正：之前的实现把“心跳 200”直接当成“会话恢复成功”，跳过了 REGISTER；
平台可能只回了 MESSAGE 的 200，但设备注册状态仍离线。现在心跳只做探活，
启动恢复必须完成 REGISTER 200 才认为在线。

如果服务端资源已拆：

```text
GB28181 心跳响应 超时 Call-ID=...
GB28181 心跳失败，重新注册
GB28181 开始注册（复用 Call-ID）
GB28181 REGISTER 发送 Call-ID=...
GB28181 REGISTER 响应 200 OK
GB28181 REGISTER 200，设备在线
```

## 8. 限制

- TCP 信令连接无法跨进程复用；会重新建立连接，再用心跳/注册判断服务端状态。
- 媒体恢复是 best-effort：本地媒体源端口会变化，平台可能丢弃旧会话；
  平台重新 INVITE 时会覆盖为新媒体目标。
- 语音对讲是临时会话，不持久化；重启后由平台重新下发 Broadcast/INVITE。
- 状态按 GB 目标 ID 隔离；多个 GB 目标各自恢复自己的端口和媒体。
