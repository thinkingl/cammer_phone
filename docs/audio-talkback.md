# 音频与语音对讲

最后更新：2026-12-11

## 1. 上行音频（设备 → 平台）

已经支持，和视频一起推：

- RTSP：AAC-LC，作为 trackID=1 随 RTSP 推流发送。
- GB28181：AAC-LC + ADTS 封装进 MPEG-PS，随视频 RTP 一起发送。
- 采样率/声道/码率在「参数」页配置，默认 16 kHz 单声道 48 kbps。

## 2. 语音对讲（平台 ↔ 设备）

GB28181 对讲使用 **G.711**（PCMA/8 或 PCMU/0），与主视频的 AAC 音频独立。

支持两种平台流程：

### 2.1 平台直接下发 audio-only INVITE

```text
平台 → 设备  INVITE  m=audio ... RTP/AVP 8
设备 → 平台  200 OK  m=audio <devicePort> RTP/AVP 8
平台 → 设备  RTP G.711
设备 → 平台  RTP G.711   （a=recvonly / sendrecv 时）
```

- `a=sendonly`：平台只发，设备播放。
- `a=recvonly`：平台只收，设备用麦克风上行。
- 无方向 / sendrecv：双向。
- 设备用 G.711 解码后通过 AudioTrack（8 kHz 单声道）播放。
- 设备从 AacEncoder 的 PCM 旁路取麦克风数据，重采样到 8 kHz，
  按 20 ms（160 字节）一包发回平台。
- 播放时临时切到 `MODE_IN_COMMUNICATION` + 扬声器，结束后恢复。

### 2.2 平台先发 Broadcast 通知，设备回 INVITE

```text
平台 → 设备  MESSAGE  CmdType=Broadcast  SourceID/TargetID
设备 → 平台  MESSAGE  Response CmdType="Broadcast" Result=OK
设备 → 平台  INVITE   m=audio ... PCMA/8000 + Subject
平台 → 设备  200 OK
设备 → 平台  ACK
平台 → 设备  RTP G.711
```

- 设备根据通知里的 `SourceID` 向平台发起 audio-only INVITE。
- 平台 200 OK 的 SDP 里若有媒体地址，设备先发一个空 RTP 打通 NAT。
- 当前 Broadcast 流程是**接收播放**；麦克风上行由平台再下发的 audio-only INVITE 完成。

## 3. 代码位置

| 文件 | 职责 |
|---|---|
| `media/G711.kt` | G.711 A-law/μ-law 编解码、PCM → 8 kHz 重采样 |
| `media/GbTalkbackSession.kt` | RTP 收发、AudioTrack 播放、麦克风 G.711 上行、NAT 打洞 |
| `protocol/gb28181/TalkbackSdp.kt` | audio-only INVITE 解析、应答 SDP |
| `protocol/gb28181/Gb28181Client.kt` | INVITE/BYE/Broadcast 信令、对讲会话生命周期 |
| `media/AacEncoder.kt` | 麦克风 PCM 旁路（`onPcm`） |
| `media/StreamHub.kt` | PCM sink 广播 |
| `stream/StreamEngine.kt` | 把 AacEncoder PCM 接到 StreamHub |

## 4. 状态与日志

对讲期间 GB28181 目标状态会变成：

```text
在线 · 对讲播放上行
在线 · 对讲播放
在线 · 语音广播
```

日志示例：

```text
GB28181 对讲开始：PCMA 播放 + 麦克风上行
GB28181 对讲：PCMA 192.168.88.102:22000 收=true 发=true
GB28181 对讲结束（收 390 包 / 发 375 包）

GB28181 对讲开始：PCMA 播放
GB28181 语音广播：SourceID=32000000002000000000 已建立接收
GB28181 对讲结束（收 245 包 / 发 0 包）
```

## 5. 前置条件

- 「参数」页必须开启「采集音频」，否则对讲没有麦克风上行。
- `RECORD_AUDIO` 权限。
- `MODIFY_AUDIO_SETTINGS` 权限（切换扬声器/音频模式）。

## 6. 已知限制

- 只支持 G.711 PCMA/PCMU；不支持 G.722/AAC 对讲。
- TCP 媒体对讲不支持，平台 INVITE 里出现 `TCP/RTP/AVP` 时返回 488。
- 同一时间只保留一个对讲/广播会话；新的会停掉旧的。
- 扬声器播放 + 麦克风上行可能产生回声；当前依赖系统/设备的回声消除能力。
- Broadcast 流程里设备是接收方；如果平台要求设备在广播里同时上行，
  需要平台再发 `a=recvonly` 的 audio-only INVITE。

## 7. 验证

已用本地 mock 平台验证：

- 直接 audio-only INVITE：设备 200、收 390 包、发 375 包。
- Broadcast 通知：设备回 BroadcastResponse、主动 INVITE、收 245 包。
- G.711 编解码和 16k→8k 重采样有 JVM 单元测试。

真实平台验证时需要平台侧点「语音对讲」/「语音广播」，观察 App「日志」页即可。

## 8. 真实平台呼叫验证（2026-12-14）

测试环境：

- 平台：`172.16.240.76:33002`（UDP）
- Cammer 设备：`32000000001120000046`
- 被叫通道：`32000000001320000203`
- 主叫：平板 `192.168.88.103:5555`，运行 cu-android

成功链路：

```text
平台 → 设备  MESSAGE Notify Broadcast
            SN=34605
            SourceID=32000000001360000001
            TargetID=32000000001120000046
设备 → 平台  MESSAGE BroadcastResponse
平台 → 设备  SIP 200 OK
设备 → 平台  INVITE sip:32000000001360000001@172.16.240.76:33002
            Subject: 32000000001360000001:<ssrc>,32000000001120000046:0
            m=audio <port> RTP/AVP 8 / PCMA
平台 → 设备  100 Trying
平台 → 设备  200 OK
设备 → 平台  ACK
平台 → 设备  G.711 RTP
设备播放平台语音
```

这次联调确认的关键协议点：

1. **BroadcastResponse 必须用元素形式**：

   ```xml
   <Response>
     <CmdType>Broadcast</CmdType>
     <SN>...</SN>
     <DeviceID>...</DeviceID>
     <Result>OK</Result>
   </Response>
   ```

   用属性形式 `CmdType="Broadcast" SN="..."` 会被平台返回
   `404 Not Found`。

2. **SSRC 必须是无符号十进制**：SDP `y=` 和 `Subject` 里都不能出现负数；
   用 Kotlin `toUInt()` 输出。

3. **BroadcastResponse 回给 Broadcast 消息的发送方**：优先 `Contact`，
   没有 `Contact` 时用 `From`，不要硬编码 SIP 域。

4. **INVITE 的 100 Trying 不是最终响应**：必须继续等待 200/4xx/5xx，
   最终收到 200 后发 ACK。

5. 平台后续仍可能返回 `kdrest` 相关错误；本次成功的路径是 GB28181
   Broadcast + 设备 INVITE-back，说明平台已经按 GB 对讲流程完成。
