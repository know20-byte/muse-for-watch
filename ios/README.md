# Muse for Watch — iOS 手机网关

iPhone 作 BLE central，连接 OPPO Watch 2 手表应用（peripheral 广播），
把手表语音转发到用户自配服务器，再把服务器回复文字发回手表显示/朗读。

- Swift + SwiftUI，iOS 16+，App 显示名 `Muse for Watch`（工程名 LisaGateway），bundle id `com.lisa.gateway`
- 工程由 [XcodeGen](https://github.com/yonaskolb/XcodeGen) 的 `project.yml` 定义，
  生成的 `.xcodeproj` 不进仓库
- 服务器地址与 token 在 App 设置界面填写（存 UserDefaults），
  代码中不硬编码任何真实地址/token；占位符 `https://your-server.example.com`

## 数据流

```
手表 --BLE notify(voiceStart/Chunk/End)--> iPhone --POST /watch-voice?type=voice--> 服务器
手表 <--BLE write(replyTextChunk/End)-- iPhone <--GET /watch-voice/reply--------- 服务器
手表 --BLE notify(ack replyId)---------> iPhone --POST /watch-voice/reply/ack----> 服务器
```

服务器接口约定（Mac receiver）：

| 接口 | 说明 |
|---|---|
| `POST {base}/watch-voice?type=voice` | body = m4a 字节，头 `X-Lisa-Token` |
| `GET {base}/watch-voice/reply` | 204 = 无回复；200 时文字在头 `X-Reply-Text-B64`（Base64 UTF-8），id 在头 `X-Reply-Id` |
| `POST {base}/watch-voice/reply/ack?id=...` | 手表 ack 后由手机调用，确认送达 |

回复拉取时机：前台每 15 秒定时、语音上传成功后（立即 + 5 秒后）、
手表 ping 唤醒时、（重新）连接手表时、界面手动点「立即检查回复」。
手表未连接时不拉取，回复留在服务器上不会丢；已发出但未收到手表 ack 的
回复 60 秒内不重复发送，超时才重发（手表端应按 replyId 去重）。

## BLE 协议（与手表端约定）

- Service UUID：`4C495341-0001-4000-8000-000000000001`
- TX 特征（手表 → 手机，notify）：`4C495341-0002-4000-8000-000000000001`
- RX 特征（手机 → 手表，write with response）：`4C495341-0003-4000-8000-000000000001`
- 帧格式：`[type: UInt8][seq: UInt16 BE][len: UInt16 BE][payload]`，单帧 payload ≤ 180 字节
- 一次 notify / write 只携带一帧
- 手表→手机的 voiceStart/ack/status 按当前 MTU 切分（整帧 ≤ MTU-3），
  type 高位两比特标志区分首/中/末片（0x80/0xC0/0x40），网关按 type 重组、按 seq
  去重手表同帧重试；旧手表不分片的帧照常处理（手表 2.9.6 / 网关 1.3.2）

| type | 含义 | 方向 | payload |
|---|---|---|---|
| 1 | voiceStart | 手表 → 手机 | UTF-8 文件名 |
| 2 | voiceChunk | 手表 → 手机 | m4a 分片 |
| 3 | voiceEnd | 手表 → 手机 | 空 |
| 4 | replyTextChunk | 手机 → 手表 | 回复文字 UTF-8 字节分片（拼齐后再解码，可能切在多字节字符中间） |
| 5 | replyEnd | 手机 → 手表 | UTF-8 replyId（手表据此回 ack） |
| 6 | ack | 手表 → 手机 | UTF-8 replyId |
| 7 | ping | 手表 → 手机 | 空；手机回 type 8 `pong` 并顺手拉一次回复 |
| 8 | status | 双向 | UTF-8 状态文字 |

## 构建（无签名）

在 macOS 上（本地或 CI）：

```bash
brew install xcodegen
cd ios
xcodegen generate
xcodebuild \
  -project LisaGateway.xcodeproj \
  -scheme LisaGateway \
  -configuration Release \
  -sdk iphoneos \
  -derivedDataPath build \
  CODE_SIGNING_ALLOWED=NO \
  build
```

产物在 `build/Build/Products/Release-iphoneos/LisaGateway.app`。
打包成未签名 IPA（供签名工具使用）：

```bash
mkdir -p Payload
cp -r build/Build/Products/Release-iphoneos/LisaGateway.app Payload/
zip -r LisaGateway.ipa Payload
```

## 全能签签名安装

1. 把 `LisaGateway.ipa` 传到 iPhone（隔空投送、文件 App、网盘等均可）。
2. 打开全能签，导入 IPA，选择你的证书（个人证书/开发者证书）签名；
   bundle id 保持 `com.lisa.gateway` 即可，如与证书的 App ID 冲突可在签名时改。
3. 签名完成后在全能签内安装；首次打开若提示未受信任，到
   「设置 → 通用 → VPN 与设备管理」信任对应开发者证书。
   （个人免费证书签名的 App 有效期 7 天，到期需重新签名安装；
   付费开发者证书为 1 年。）
4. 首次打开 App 时允许蓝牙权限；在设置区填服务器地址与 token。
5. 打开手表端应用广播，手机界面显示「已连接手表」即就绪。

## 后台保活与 iOS 限制

- 靠 `bluetooth-central` 后台模式 + CBCentralManager 状态恢复
  （restore identifier `com.lisa.gateway.central`）保活：
  App 被系统挂起/终止后，蓝牙连接、断开、notify 事件会把 App 在后台拉起，
  断线后自动重连（pending connect 不超时 + 扫描兜底）。
- **不要在多任务界面上滑杀掉 App**：手动杀掉后状态恢复失效，
  必须手动重新打开才会恢复连接，这是 iOS 系统行为，无法绕过。
- 后台被唤醒后执行时间有限（约 10 秒量级），上传/拉取已用
  `beginBackgroundTask` 争取时间；15 秒定时拉取只在前台有效。
  建议手表端每 30–60 秒发一次 ping，既作心跳，也唤醒手机拉取回复。
- token 明文存 UserDefaults，仅适合个人自用；不要把真实地址/token
  写进代码或提交到公开仓库。

## 文件说明

```
ios/
├── project.yml                  # XcodeGen 工程定义
├── README.md
└── LisaGateway/
    ├── LisaGatewayApp.swift     # @main 入口，启动即创建 GatewayManager
    ├── ContentView.swift        # 中文界面：状态 / 服务器设置 / 日志
    ├── GatewayManager.swift     # BLE central、自动重连、转发逻辑
    ├── BLEProtocol.swift        # UUID、帧编解码、分片
    ├── ServerClient.swift       # 服务器 HTTP 接口
    ├── Info.plist               # 蓝牙权限说明、bluetooth-central 后台模式
    └── LisaGateway.entitlements # 空（无推送等特殊权限）
```

暂未提供 App 图标，构建会有警告但可正常编译安装；需要时把
`Assets.xcassets`（含 AppIcon）加到 `LisaGateway/` 并在 `project.yml`
设置 `ASSETCATALOG_COMPILER_APPICON_NAME: AppIcon`。
