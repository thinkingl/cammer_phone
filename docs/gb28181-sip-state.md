# GB28181 SIP 状态持久化与快速恢复

最后更新：2026-12-14

## 1. 目标

App 进程被杀/重启后，不必立刻重新 REGISTER，也不需要等平台旧绑定超时：

1. 复用上次的本地 SIP 端口、Call-ID、CSeq、SN；
2. 先发一次 Keepalive，确认平台注册仍在；
3. 恢复上次的视频媒体发送目标（RTP 目的 IP/端口/SSRC），视频尽快续上；
4. 如果平台资源已经拆掉，心跳失败后自动重新 REGISTER；
5. 正常停止 App 时先注销并清空持久化状态，下次是干净注册。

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
  │    → 正常 REGISTER
  ├─ 状态有效（registered=true 且 expiresAt > now+30s 且 localIp/localPort 未变）
  │    → 绑定原本地端口
  │    → 立即发 Keepalive
  │       ├─ 200 → 不重新 REGISTER，恢复视频媒体
  │       └─ 失败 → 清视频媒体，重新 REGISTER
  └─ 状态过期 / 未注册 / IP 或端口变化
       → 重新 REGISTER
         ├─ IP/端口未变 → 第一次沿用旧 Call-ID
         └─ 否则 → 新 Call-ID
```

- 重新 REGISTER 前会先判断 `expiresAt`，提前 60 秒刷新绑定；
- 心跳失败会清掉持久化的视频媒体目标，避免一直向已拆的媒体地址发 RTP；
- 重连后本地端口没变才继续沿用旧 Call-ID。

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
- 有效状态 → 跳过 REGISTER，立即心跳，复用 Call-ID；
- fingerprint 变化 → 重新注册且不复用；
- 本地 IP 变化 → 重新注册且不复用；
- 本地端口变化 → 重新注册且不复用；
- 本地端口为 0 → 不恢复；
- 注册过期 / 进入 30 秒安全窗口 → 重新注册，可复用 Call-ID；
- 过期边界（now+30s / now+30s+1）；
- registered=false → 不恢复，可复用 Call-ID；
- Call-ID 为空/空白 → 不复用；
- 心跳成功 → 保持在线、保留媒体；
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
GB28181 REGISTER 200
GB28181 媒体发送 192.168.88.102:20000 (local ...)
GB28181 点播：... ssrc=12345678
```

强制杀掉 App 后重启：

```text
GB28181 恢复会话：192.168.88.240:5060，剩余 3507s (resume)
GB28181 启动：192.168.88.240:5060/UDP → 192.168.88.102:33001
GB28181 媒体发送 192.168.88.102:20000 (local ...)
GB28181 恢复视频会话：192.168.88.102:20000 ssrc=12345678
GB28181 会话恢复成功（心跳 200）
```

没有出现新的 `REGISTER 403`，mock 的 PS 文件在重启后继续增长，
说明注册和视频媒体都快速恢复了。

## 8. 限制

- TCP 信令连接无法跨进程复用；会重新建立连接，再用心跳/注册判断服务端状态。
- 媒体恢复是 best-effort：本地媒体源端口会变化，平台可能丢弃旧会话；
  平台重新 INVITE 时会覆盖为新媒体目标。
- 语音对讲是临时会话，不持久化；重启后由平台重新下发 Broadcast/INVITE。
- 状态按 GB 目标 ID 隔离；多个 GB 目标各自恢复自己的端口和媒体。
