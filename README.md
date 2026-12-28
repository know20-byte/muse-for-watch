# Muse for Watch — 手表蓝牙网关

让智能手表通过 iPhone 蓝牙和家里的 AI 服务器说话，不用连 WiFi、不用开手机热点。

## 为什么做这个

安卓手表上跑着一个自制应用（实测机型 OPPO Watch 2）「Lisa手表」：按住按钮说话，录音上传到家里 Mac，AI 回复文字，手表本地朗读。原来的通道是手表 WiFi 直连家里（在外靠手机热点），问题是：

- 手表 WiFi + 手机热点都很费电
- 手表蓝牙连手机时，OPPO 的蓝牙网络代理只给自家应用用，第三方应用拿不到网络

微信手表版的解法是手机当网关：手表只跟手机蓝牙通信，手机负责联网。本项目照这个思路做自己的网关，以后机器人等设备也走同一个网关。

## 架构

```
┌─────────────┐  BLE GATT   ┌──────────────┐  HTTPS   ┌────────────────┐
│ 安卓手表      │ ◄─────────► │ iPhone 网关   │ ◄──────► │ 家里 Mac        │
│ Muse for Watch│  语音/文字帧  │ Muse for Watch│  语音/回复 │ receiver + AI   │
│ 本地 TTS 朗读 │             │ CoreBluetooth│          │                │
└─────────────┘             └──────────────┘          └────────────────┘
     watch/                       ios/                      server/
```

- **watch/**：手表应用（Java，标准 Android API 27+，无 Gradle 手工构建，不绑死单一品牌；实测 OPPO Watch 2）。BLE peripheral 广播 GATT 服务；按住说话录音分帧发送；收回复文字本地朗读（sherpa-onnx 离线 TTS，需另装引擎）；消息历史页；防杀后台一整套（见 watch/README.md）。无蓝牙连接时回退 WiFi 直连服务器。
- **ios/**：iPhone 网关（Swift + CoreBluetooth central，后台模式 + 状态恢复）。扫描连接手表，语音转发到可配置服务器，轮询回复文字分帧下发。服务器地址和 token 在 App 设置里填，代码里无任何真实地址。
- **server/**：Mac receiver 参考实现（Python 标准库）。收语音存 inbox，回复文字放 outbox 即投递，token 校验 + 限流。

## BLE 协议

| 项目 | UUID |
|---|---|
| Service | `4C495341-0001-4000-8000-000000000001` |
| TX（手表→手机，notify） | `4C495341-0002-4000-8000-000000000001` |
| RX（手机→手表，write） | `4C495341-0003-4000-8000-000000000001` |

帧格式：`[type:1][seq:2 BE][len:2 BE][payload ≤180 字节]`。
手表→手机的 voiceStart/ack/status 按当前 MTU 切分（整帧 ≤ MTU-3），
type 高位两比特标志区分首/中/末片（0x80/0xC0/0x40），网关按 type 重组并按 seq
去重重试帧；旧手表不分片的帧网关照常处理（手表 2.9.6 / 网关 1.3.2）。

| type | 含义 |
|---|---|
| 1 | voiceStart（payload=UTF-8 文件名） |
| 2 | voiceChunk（m4a 分片） |
| 3 | voiceEnd |
| 4 | replyTextChunk（UTF-8 分片） |
| 5 | replyEnd |
| 6 | ack（payload=UTF-8 replyId） |
| 7 | ping |
| 8 | status（UTF-8 状态文字；含语音送达结果 `voice-ok:<文件名>` / `voice-fail:<文件名>`） |

语音送达是端到端确认的：手表录音入队显示“发送中…”；网关完整收到分片并成功上传服务器后回 `voice-ok:<文件名>`，手表收到才删队列文件并显示“已送达 ✓”；上传失败/半截超时回 `voice-fail:<文件名>`，手表显示“发送失败，已保留稍后重试”，同一文件至少间隔 60 秒再重试。队列语音超过 15 分钟自动丢弃（显示“已过期丢弃”），不再无限重试旧语音。网关按文件名去重已上传语音，手表因确认丢失重试不会造成服务器重复入库。

## 构建（GitHub Actions）

推送后自动构建，产物在 Actions 运行页的 Artifacts 下载：

- **LisaGateway-unsigned-ipa**：未签名 IPA。用全能签等签名工具以自己的证书签名后安装到 iPhone（证书有效期内可用）。
- **lisa-watch-apk**：手表 APK（debug 签名），`adb install -r` 覆盖安装；无线 ADB 亦可。

本地构建见各子目录 README。

## 联调步骤

1. 家里 Mac 跑 `server/watch_receiver.py`，生成自己的 `token.txt`（见 server/README.md）；外网访问用 Tailscale Funnel / Cloudflare Tunnel 等暴露为 HTTPS。
2. 手表装 APK，确认蓝牙开着；应用会广播 BLE 服务。
3. iPhone 装签名后的网关 App，填服务器地址和 token，允许蓝牙权限。
4. 网关显示已连接手表后，在手表上按住说话；语音应到达服务器 inbox，回复文字写进 outbox 后手表自动朗读。

## 支持范围

- **手表**：通用安卓手表（Android 8.1/API 27 及以上，标准 Android，非 Wear OS 专有 API）。实测机型 OPPO Watch 2。防杀后台各品牌差异较大（白名单/后台管理入口不同），见 watch/README.md。Wear OS 设备核心逻辑（BLE 协议、录音、TTS、历史）可复用，但界面需按 Wear OS 规范适配。
- **手机**：iPhone，iOS 16+。
- **服务器**：任何能跑 Python 3 的常开机器。

## 已知限制

- iOS 后台蓝牙：靠 `bluetooth-central` 后台模式 + 状态恢复保活；系统仍可能在极端情况下终止 App，需打开一次恢复。App 被用户手动上滑杀掉后，状态恢复不生效。
- BLE 带宽有限：语音 m4a 分帧传输，几十 KB 录音约需数秒；回复文字很快。
- 手表本地朗读需另装离线 TTS 引擎（如 sherpa-onnx TTS + 中文模型），未装时只显示文字不发声。
- 服务器接口是参考实现，AI 处理部分（转写、回复生成）不在本仓库内。

## 安全说明

仓库内无任何真实 IP、域名、token、证书或账号信息；所有配置走占位符和 App 设置界面。部署时请生成自己的 token 并妥善保管。
