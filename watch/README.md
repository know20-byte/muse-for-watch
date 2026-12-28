# Muse for Watch（watch 手表端）

按住说话 → 语音经 **BLE 蓝牙**发给 iPhone 网关 App 转发（或 HTTP 直连接收端）→
回复文字回来后存入历史页，并用手表本地 TTS 朗读 + 震动。

## 支持范围（不绑死单一品牌）

- **目标平台：通用安卓手表，Android 8.1 / API 27 及以上标准 Android。**
  代码只用标准 Android API（GATT peripheral、MediaRecorder、TextToSpeech、
  AccessibilityService、AlarmManager 等），**没有任何厂商专有 API 依赖**。
- **实测机型：OPPO Watch 2**（Android 8.1 / API 27）。其他品牌（小米/红米、
  华为/荣耀、vivo 等基于 AOSP 的手表）理论可跑，差异主要在两处，见下
  「防杀后台」与「已知限制」：各品牌后台管理/白名单入口不同、物理按键行为不同。
- **Wear OS**（Google Pixel Watch、三星 Galaxy Watch 等）：核心逻辑
  （`BleServer` 协议、`CollectService` 队列/朗读、`Store`/`Net`）可直接复用；
  界面需适配——本界面按通用安卓手表的全屏 Activity + 左右滑分页写的，
  Wear OS 上应改用其导航/表冠/磁贴（Tile）规范，且权限模型为新版
  （`BLUETOOTH_CONNECT`/`BLUETOOTH_ADVERTISE` 等，API 31+），Manifest 需相应调整。
  本仓库当前未做 Wear OS 适配。
- 硬件要求：蓝牙 BLE 且支持 **peripheral（广播）模式**
  （`BluetoothAdapter.isMultipleAdvertisementSupported()`）、麦克风、扬声器。
  内存普遍较小（多为 1GB 级），代码按小内存设计：无第三方库、录音文件流式
  分帧、BLE 一帧在飞的流控、历史只存最近 50 条文字。

## 架构与通道选择

```
按住说话录 m4a (AAC 16kHz 单声道 32kbps)
        │
        ▼
  语音队列（files/voice-queue/*.m4a，落盘持久化）
        │
        ├─ BLE 已连接且已订阅 notify ─► 分帧 notify ─► iPhone 网关 ─► 接收端
        └─ 否则/发送失败 ─────────────► HTTP POST /watch-voice ─► 接收端
回复文字：
        ├─ BLE：replyTextChunk 拼齐 → 存历史 + 本地 TTS 朗读 + 震动 → 回 ack 帧
        └─ HTTP：每 20 秒轮询 /watch-voice/reply（BLE 已连接时停轮询省电）
```

- BLE 优先的理由：手表开 WiFi 连热点费电且外出不稳定；蓝牙常连功耗低得多。
- BLE 发送失败（断线/超时）时同一文件立即回退 HTTP；手机端收到半截语音
  因没有 `voiceEnd` 帧应丢弃，不会与 HTTP 重复入库。两条都失败则文件留队，
  20 秒循环/闹钟唤醒/BLE 重连时重试，成功才删文件。
- 回复去重：按 `replyId` 持久化最近 20 个已处理 id，网关重发未 ack 的回复
  时只补 ack、不重播、不重复存历史。
- 本地 TTS：通过标准 `TextToSpeech` 接口指定 sherpa-onnx 引擎
  （`com.k2fsa.sherpa.onnx.tts.engine`，Piper 中文女声）秒读回复文字；
  引擎未装/朗读失败时，如 HTTP 回复带音频则改播音频兜底。
  换引擎只需改 `CollectService.TTS_ENGINE`。
- 界面：第一页渐变圆形「按住说话」按钮 + 状态胶囊（显示蓝牙连接状态），
  左滑第二页消息历史卡片，底部页码点；内容按圆屏留安全边距。
  物理按键唤起录音有两条路：无障碍拦截按键长按/双击（`LisaKeyService`，
  只拦按键不读屏幕）、系统语音助手角色（`LisaVoiceService`，
  厂商按键是否走助手通道因品牌而异，实测 OPPO 上键不走，故以无障碍为主）。

## BLE 协议（与 iOS 网关端约定，两端必须一致）

手表作 GATT **peripheral** 广播，iPhone 网关作 **central** 连接。

| 项 | UUID |
|---|---|
| Service | `4C495341-0001-4000-8000-000000000001` |
| TX（手表→手机，notify，带 CCCD `00002902-…`） | `4C495341-0002-4000-8000-000000000001` |
| RX（手机→手表，write / write-no-response） | `4C495341-0003-4000-8000-000000000001` |

帧格式：`[type:1][seq:2 BE][len:2 BE][payload，len ≤ 180]`，
**一次 notify / 一次 write 只带一帧**。`seq` 由发送方逐帧递增（16 位回绕），
接收方仅做丢帧日志（BLE 本身有序可靠）。
手表→手机的 voiceStart/ack/status 按当前 MTU 切分（整帧 ≤ MTU-3），
type 高位两比特标志区分首/中/末片（0x80/0xC0/0x40），网关按 type 重组；MTU 足够大
时不分片、与旧版帧一致（v2.9.6 / 网关 1.3.2 起，旧手表帧网关照常处理）。

| type | 名称 | 方向 | payload |
|---|---|---|---|
| 1 | voiceStart | 手表→手机 | UTF-8 文件名（如 `1735…-voice.m4a`） |
| 2 | voiceChunk | 手表→手机 | 录音文件字节分片 |
| 3 | voiceEnd | 手表→手机 | 空（手机据此判定文件完整，半截文件丢弃） |
| 4 | replyTextChunk | 手机→手表 | 回复文字的 **UTF-8 字节**分片，可能切在多字节字符中间，手表拼齐后才解码 |
| 5 | replyEnd | 手机→手表 | UTF-8 `replyId`（可为空，手表生成本地 id） |
| 6 | ack | 双向 | UTF-8 `replyId`；手表朗读完回复后回 ack，网关据此不再重发 |
| 7 | ping | 手机→手表 | 空；手表回一帧 status（或任意帧）唤醒/保活 |
| 8 | status | 双向 | UTF-8 状态串；网关连接就绪发 `gateway ready`，手表回 `ok queue=N playing=0/1` |

流控与连接管理（手表端 `BleServer.java`）：

- 同一时刻只发一帧 notify，等 `onNotificationSent` 再发下一帧；
  ack/status 走控制队列，优先于语音帧。单帧 5 秒无回调按失败处理。
  notify 同步返回 false 或 `onNotificationSent` status≠0（含 143
  GATT_CONGESTED）时同帧同 seq 退避重试（50ms 起指数退避、上限
  10 次/单帧 10 秒，网关按 seq 去重防重复拼装），耗尽才判失败，
  不再一次拥塞整条语音判失败。
- 分片大小 = `min(180, MTU-8)`；发送前等 MTU 协商（iOS central 自动发起，
  常见 185/247/512）。MTU 仍为 23 时每帧只能带 15 字节（慢但可用）。
- 广播只带 service UUID，不带设备名（省电、防泄露）；未连接时用
  `ADVERTISE_MODE_LOW_LATENCY`（黑屏待机时手机扫描窗口短），连接后停广播
  （单连接），断线 500ms 后自动重新广播；蓝牙开关切换由广播接收器处理；
  `CollectService` 每 20 秒循环 + 25 秒 alarm 调 `ensureRunning()` 看门狗
  自愈：未连接时每 2 分钟重启一次广播防系统暂停的假死，连接 30 秒未
  订阅 notify 判假连接主动断开重连，并打状态对账日志。
- 「已连接」的判据是连接 **且** 手机已订阅 TX 的 CCCD notify；
  仅连接未订阅时语音仍走 HTTP。

## 防杀后台措施清单

手表系统普遍激进杀后台，本应用叠了多层（全部保留自实测版本）：

1. **前台服务常驻**：`CollectService` 低优先级常驻通知 + `START_STICKY`。
2. **开机自启**：`BootReceiver` 收 `BOOT_COMPLETED` 拉起前台服务。
3. **Exact alarm 唤醒**：每 25 秒 `setExactAndAllowWhileIdle(RTC_WAKEUP)`
   唤醒轮询/队列扫描——息屏/Doze 时主线程 Handler 随 CPU 休眠停摆，靠它兜底；
   闹钟处理时先 `ble.ensureRunning()` 自愈广播/GATT 服务，再补发队列，
   服务死了不用等用户打开 App。
4. **20 秒主循环**：上传队列扫描、回复轮询（BLE 连接时跳过）、BLE 看门狗、
   pending ack 补发。
5. **WakeLock**：语音上传全程、收到 BLE 回复到朗读完成 ack 发出期间、
   HTTP 轮询期间都持 `PARTIAL_WAKE_LOCK`（单次上限 3 分钟防漏放，
   活动结束即释放）——息屏时 CPU 睡眠会暂停上传线程与 BLE 分帧 pump，
   不持锁语音会卡队列、回复不朗读。音频播放另用 `MediaPlayer.setWakeMode`。
   连接窗口另有一把锁：黑屏未连接时每个 alarm 持锁 30 秒、断开后持锁
   60 秒，给 iOS 扫描/连接/服务发现/订阅留完整窗口，连上即释放；手机
   长时间不在身边（连续 20 个窗口未连上）降频到每 4 个 alarm 一次，
   队列有积压时不降频，避免无上限常持锁耗电。
6. **卡死看门狗**：朗读状态 90 秒未复位强制复位；TTS 初始化 15 秒超时兜底；
   BLE 单帧 notify 5 秒超时判失败，队列不永久卡死；上传防并发锁。
7. **落盘队列**：录音先落盘入队，发送成功才删；进程被杀重启后继续发。
   pending ack、已处理 replyId、历史消息都持久化在 SharedPreferences。
8. **无障碍按键服务**（可选）：系统级服务不易被杀，兼作按键唤起入口。

**各品牌仍需用户手动放行（入口因品牌而异，代码无法代劳）：**

- 通用：设置 → 应用 → 本应用 → 电池/耗电管理 → 允许后台运行 / 忽略电池优化；
  允许自启动；锁定最近任务（如有）。
- OPPO/一加（ColorOS）：设置 → 电池 → 应用耗电管理 → 允许后台活动；
  设置 → 应用管理 → 自启动管理 打开。
- 小米/红米（HyperOS/MIUI）：设置 → 应用设置 → 应用管理 → 省电策略选
  「无限制」；自启动管理打开；最近任务下拉锁定。
- 华为/荣耀（HarmonyOS/EMUI）：设置 → 应用和服务 → 应用启动管理 →
  关闭自动管理并允许自启动/关联启动/后台活动。
- vivo（OriginOS）：设置 → 电池 → 后台耗电管理 → 允许后台高耗电；
  自启动管理打开。
- 麦克风、定位（旧权限模型下蓝牙需要）权限也可能被厂商安全层单独拦截，
  需在手表设置里手动允许；录音文件 <1KB 视为没录上会被丢弃。

## 构建

无 Gradle，手工流水线 `aapt2 + javac + d8 + zipalign + apksigner`，
只需 JDK 17 + Android SDK（build-tools + android-27 平台），CI 友好：

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_SDK_ROOT=/path/to/android-sdk
bash build.sh        # 产物 build/lisa-watch.apk（debug 签名）
```

环境变量：`JAVA_HOME`、`ANDROID_SDK_ROOT`（或 `ANDROID_HOME`/`SDK_DIR`）、
`BUILD_TOOLS_VERSION`（默认选最新）、`PLATFORM`（默认 `android-27`）、
`KEYSTORE`（默认 `./debug.keystore`，不存在则自动生成）、`APK_OUT`。
构建产物与 keystore 已在 `.gitignore` 中，不进仓库。

部署前改 `src/com/lisa/watchprobe/Config.java` 里的占位符
（`LAN_BASE` / `PUBLIC_BASE` / `TOKEN`），**不要把真实地址/token 提交进仓库**；
局域网地址也可不重装、广播覆盖：
`adb shell am broadcast -a com.lisa.watchprobe.SET_BASE -n com.lisa.watchprobe/.AlarmReceiver --es base http://192.168.1.100:8791`
（不带 `--es base` 清除覆盖）。

安装：手表开 ADB（充电底座/无线调试因品牌而异）后 `adb install -r build/lisa-watch.apk`。

## 已知限制

- **BLE peripheral 支持因机型而异**：部分手表蓝牙栈不支持广播/多广播，
  `BleServer` 会打日志并回退 HTTP，但蓝牙通道不可用。实测机型需真机验证
  广播→iOS 连接→MTU 协商全链路（本文档编写时仅本地编译验证，未上真机联调）。
- **GATT 未做配对/加密/身份校验**：附近任何 central 都能连上并注入回复文字
  或收语音。当前定位是个人设备小范围使用；公开部署前应加 bonding 白名单
  或应用层 token 握手（如 status 帧带签名）。
- 单连接：同时只服务一个 central；连接期间停广播，第二台手机连不上。
- BLE 已连接时停 HTTP 轮询：若网关 App 被 iOS 杀掉但蓝牙连接假活，
  回复会延迟到断线/重连后；ping/status 保活可缓解，网关端需做后台恢复
  （CoreBluetooth state restoration）。
- 语音文件整文件读入内存再分帧（32kbps 下 1 分钟约 240KB，小内存可接受；
  超长录音请控制时长）。
- 本地 TTS 依赖外部 sherpa-onnx 引擎 APK；未装时 BLE 回复只有震动+历史，
  无朗读（HTTP 回复可带音频兜底）。
- 物理按键唤起依赖无障碍服务，用户需手动开启；按键 keyCode 因品牌/机型
  而异，候选清单见 `LisaKeyService.isCandidate()`，靠 logcat `LisaKey` 对照。
- targetSdk 27 的旧权限模型：上架应用商店需升级 targetSdk 并适配
  API 31+ 蓝牙权限与前台服务类型声明，本仓库定位为自用侧载。
