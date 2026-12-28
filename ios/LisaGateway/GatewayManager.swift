import Combine
import CoreBluetooth
import Foundation
import UIKit

/// 网关核心：CoreBluetooth central 连接手表（peripheral），
/// 把手表语音转发到服务器，把服务器回复文字分帧发回手表。
///
/// 后台保活说明（iOS 限制，务必理解）：
/// - Info.plist 声明了 `bluetooth-central` 后台模式，并给 CBCentralManager
///   传了 restore identifier。App 被系统挂起/终止后，蓝牙连接事件
///   （连接、断开、notify 到达）会把 App 在后台重新拉起，
///   `centralManager(_:willRestoreState:)` 里恢复外设对象。
/// - 但用户在多任务界面手动上滑杀掉 App 后，状态恢复失效，
///   必须手动重新打开 App 才会恢复连接。这是 iOS 的系统行为，无法绕过。
/// - 后台被唤醒后只有有限执行时间（通常约 10 秒量级），所以上传/拉取
///   都用 beginBackgroundTask 争取时间，并且不在后台做长轮询；
///   15 秒定时器只在前台有效。后台回复送达主要靠：语音上传后立即拉取、
///   手表 ping 唤醒时拉取、重新连接时拉取。建议手表端每 30–60 秒发一次 ping。
/// - delegate 回调统一在主队列执行（queue: .main）。语音分片流量很小，
///   主队列足够，且 @Published 状态更新无需再切线程。
final class GatewayManager: NSObject, ObservableObject {

    // MARK: - UI 状态

    @Published private(set) var connectionStateText = "等待蓝牙…"
    @Published private(set) var isConnected = false
    @Published private(set) var logs: [String] = []

    // MARK: - 蓝牙状态（只在主队列访问）

    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var txCharacteristic: CBCharacteristic?
    private var rxCharacteristic: CBCharacteristic?
    private var nextSeq: UInt16 = 0

    /// write with response 串行队列：等 didWriteValueFor 回调再写下一帧，
    /// 避免 CoreBluetooth 内部队列溢出丢帧。
    private var discoveryWatchdog: Timer?
    private var discoveryRetries = 0
    private var writeQueue: [Data] = []
    private var isWriting = false
    /// write withResponse 看门狗：didWriteValueFor 超时未回调说明链路假死，
    /// 断开重连而不是让写队列永久卡住（回复帧永远发不出去）。
    private var writeWatchdog: Timer?
    /// 服务未找到时的重连退避：3 秒起指数退避、上限约 30 秒，连上重置。
    /// 实测息屏时手表 GATT 服务未起，立即重连会同秒紧循环刷日志且更连不上。
    private var reconnectBackoffAttempt = 0
    /// 退避截止时间。退避靠 CBConnectPeripheralOptionStartDelayKey 交给系统，
    /// 不用 Timer：App 后台被挂起时 Timer 不触发，旧逻辑 suppress 掉立即重连
    /// 后就再也没挂 pending connect，断了永远连不上（2026-12-25 实测复发）。
    private var backoffUntil: Date?
    /// 最近一次收到手表帧的时间。手表就绪后每约 40 秒 ping；
    /// 长时间无帧 = 僵尸连接（手表进程重启后 iOS 还以为连着），主动断开重连。
    private var lastFrameAt: Date?
    private let livenessTimeout: TimeInterval = 100
    /// 控制帧分片重组缓冲（按 type 分开：控制队列优先于语音队列，
    /// ack/status 分片可能插在 voiceStart 分片之间，不能共用一个缓冲）。
    /// 旧手表不分片，此表恒空、帧直通 handleFrame。
    private var fragmentBuffers: [FrameType: Data] = [:]
    /// 各 type 上一分片的 seq：同组分片建帧时 seq 连续，若新分片 seq
    /// 与上一片不连续，说明上一逻辑帧中途被手表放弃（重试耗尽清组），
    /// 已攒半截缓冲必须丢弃，不能拼到新帧上。
    private var fragmentLastSeq: [FrameType: UInt16] = [:]
    /// 重组后逻辑帧 payload 上限（手表控制帧上限 1024，留余量防异常流量）。
    private let maxFragmentedPayload = 4096
    /// 上一物理帧 seq：手表 notify 失败会同帧同 seq 退避重试，
    /// 紧邻重复帧在此去重，避免 chunk 重复拼装/ack 重复触发。
    /// 正常帧 seq 逐帧递增，紧邻同 seq 只可能是重试；断开/重连时清零，
    /// 避免手表进程重启 seq 归零被误判重复。
    private var lastRxSeq: UInt16?

    // MARK: - 语音接收

    private var voiceBuffer = Data()
    private var voiceFileName = ""
    private var isReceivingVoice = false
    /// 分片诊断：累计分片数/开始与最近分片时间，定位“只收到 voiceStart
    /// 后面分片断了”这类问题（2026-12-26 实测三条旧语音反复打转）。
    private var voiceChunkCount = 0
    private var voiceReceiveStartedAt: Date?
    private var voiceLastChunkAt: Date?
    /// 未收完超时：30 秒没新分片判定半截语音，丢弃并回 voice-fail。
    private let voiceReceiveTimeout: TimeInterval = 30
    /// 已成功上传服务器的语音文件名（持久化最近 50 个）：手表因 ack 丢失
    /// 重试同一文件时直接回 voice-ok，不重复上传造成服务器重复入库。
    private var uploadedVoiceNames: [String] = []
    private let uploadedVoiceNamesDefaultsKey = "uploadedVoiceNames"
    /// 正在上传的文件名：同一文件重复 voiceEnd 时不并发重复上传。
    private var uploadingVoiceNames: Set<String> = []
    /// 防止异常流量把内存撑爆：单段语音上限 10 MB（m4a 语音远小于此）。
    private let maxVoiceBytes = 10 * 1024 * 1024

    // MARK: - 回复转发

    private var pollTimer: Timer?
    private var isPollingReply = false
    /// 已发给手表、等待 ack 的回复。ack 丢失时靠它避免每 15 秒重复发送；
    /// 超过 resendInterval 仍未 ack 才重发（手表端应按 replyId 去重）。
    private var pendingReplyId: String?
    private var pendingReplySentAt: Date?
    private let replyResendInterval: TimeInterval = 60
    private var didWarnNoServer = false

    private let knownPeripheralDefaultsKey = "knownPeripheralIdentifier"
    private static let restoreIdentifier = "com.lisa.gateway.central"

    // MARK: - 初始化

    override init() {
        super.init()
        // 在 App 启动（含后台被蓝牙事件拉起）时就创建 central，
        // 状态恢复回调才能及时拿到外设。首次启动会弹蓝牙权限框。
        central = CBCentralManager(
            delegate: self,
            queue: .main,
            options: [
                CBCentralManagerOptionRestoreIdentifierKey: Self.restoreIdentifier,
                CBCentralManagerOptionShowPowerAlertKey: true
            ]
        )
        uploadedVoiceNames = UserDefaults.standard
            .stringArray(forKey: uploadedVoiceNamesDefaultsKey) ?? []
        // 前台定时拉取回复；后台定时器会被系统挂起，见类注释。
        pollTimer = Timer.scheduledTimer(withTimeInterval: 15, repeats: true) { [weak self] _ in
            self?.checkLiveness()
            self?.checkVoiceReceiveTimeout()
            self?.pollReply()
        }
        NotificationCenter.default.addObserver(
            forName: UIApplication.willEnterForegroundNotification,
            object: nil, queue: .main
        ) { [weak self] _ in
            self?.foregroundReconcile()
        }
        log("网关启动")
    }

    deinit {
        pollTimer?.invalidate()
    }

    // MARK: - 用户操作

    /// 手动重新扫描/重连（界面按钮）。
    func restartConnection() {
        reconnectBackoffAttempt = 0
        backoffUntil = nil
        guard central.state == .poweredOn else {
            log("蓝牙未开启，无法扫描")
            return
        }
        if let peripheral, peripheral.state == .connected {
            if isConnected {
                log("已连接，无需重连")
                return
            }
            // 链路连着但服务发现/notify 没完成（常见于手表 App 重装后
            // iOS 还握着旧 GATT 缓存）：必须断开重连强制重新发现，
            // 不能把"已连接"当就绪，否则永久卡在"查找服务…"。
            log("连接未就绪，断开强制重连…")
            forceReconnect(peripheral)
            return
        }
        log("手动重新扫描")
        startScan()
        reconnectKnownPeripheralIfPossible()
    }

    /// 手动立即检查一次回复（界面按钮）。
    func checkReplyNow() {
        pollReply(force: true)
    }

    // MARK: - 日志

    private static let logTimeFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss"
        return formatter
    }()

    /// 只在主队列调用（网络回调里先切回主队列）。
    private func log(_ message: String) {
        let line = "[\(Self.logTimeFormatter.string(from: Date()))] \(message)"
        print(line)
        logs.append(line)
        if logs.count > 50 {
            logs.removeFirst(logs.count - 50)
        }
    }

    // MARK: - 扫描与重连

    private func startScan() {
        guard central.state == .poweredOn else { return }
        if !(peripheral?.state == .connected) {
            connectionStateText = "扫描手表中…"
        }
        central.scanForPeripherals(
            withServices: [BLEProtocol.serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
    }

    /// 对已知外设发起 connect：iOS 的 pending connect 不会超时，
    /// 手表回到信号范围内会自动连上并唤醒后台 App，比纯扫描更可靠。
    /// 同时保留扫描，覆盖手表蓝牙地址变化导致 identifier 改变的情况。
    private func reconnectKnownPeripheralIfPossible() {
        guard central.state == .poweredOn else { return }
        if let peripheral {
            if peripheral.state == .disconnected {
                log("重连已知手表…")
                central.connect(peripheral, options: connectOptions)
            }
            return
        }
        guard let stored = UserDefaults.standard.string(forKey: knownPeripheralDefaultsKey),
              let identifier = UUID(uuidString: stored) else {
            return
        }
        let known = central.retrievePeripherals(withIdentifiers: [identifier])
        if let restored = known.first {
            peripheral = restored
            restored.delegate = self
            if restored.state == .connected {
                handleConnected(restored)
            } else if restored.state == .disconnected {
                log("重连上次的手表…")
                central.connect(restored, options: connectOptions)
            }
        }
    }

    private var connectOptions: [String: Any] {
        var options: [String: Any] = [
            CBConnectPeripheralOptionNotifyOnDisconnectionKey: true
        ]
        if let backoffUntil {
            let delay = backoffUntil.timeIntervalSinceNow
            if delay > 0 {
                // 系统持有的延迟 pending connect：后台挂起也有效，
                // 到期手表在广播就自动连上并唤醒 App。
                options[CBConnectPeripheralOptionStartDelayKey] = delay
            }
        }
        return options
    }

    /// 僵尸连接检测：isConnected 但手表长时间无帧（正常每约 40 秒 ping）。
    private func checkLiveness() {
        guard isConnected, let peripheral, peripheral.state == .connected,
              let lastFrameAt,
              Date().timeIntervalSince(lastFrameAt) > livenessTimeout else { return }
        log("手表 \(Int(livenessTimeout)) 秒无帧，疑似僵尸连接，断开重连…")
        forceReconnect(peripheral)
    }

    /// 回前台对账：连接已僵死就重连；已断开就确保 pending connect + 扫描挂着。
    private func foregroundReconcile() {
        guard central.state == .poweredOn else { return }
        if isConnected {
            checkLiveness()
        } else if peripheral?.state != .connected && peripheral?.state != .connecting {
            reconnectKnownPeripheralIfPossible()
            startScan()
        }
    }

    private func handleConnected(_ peripheral: CBPeripheral) {
        // 新连接：清分片重组/seq 去重状态（手表可能已重启、seq 归零）
        fragmentBuffers.removeAll()
        fragmentLastSeq.removeAll()
        lastRxSeq = nil
        connectionStateText = "已连接，查找服务…"
        peripheral.discoverServices([BLEProtocol.serviceUUID])
        startDiscoveryWatchdog(peripheral)
    }

    /// 服务发现看门狗：连接后 8 秒还没就绪（发现/订阅任一步卡住），
    /// 断开重连。iOS 对同一外设缓存 GATT 数据库，手表 App 重装后
    /// 旧特征句柄失效时 discoverServices 可能永不回调或订阅无响应，
    /// 只有断开重连能刷新。最多自动重试 5 次，之后等手动重连。
    private func startDiscoveryWatchdog(_ peripheral: CBPeripheral) {
        discoveryWatchdog?.invalidate()
        discoveryWatchdog = Timer.scheduledTimer(withTimeInterval: 8, repeats: false) { [weak self] _ in
            guard let self, !self.isConnected,
                  peripheral.state == .connected else { return }
            self.discoveryRetries += 1
            if self.discoveryRetries > 5 {
                self.log("服务发现多次未完成，请点重新扫描/重连")
                self.connectionStateText = "服务发现未完成，点重连重试"
                return
            }
            self.log("服务发现超时（第\(self.discoveryRetries)次），断开重连…")
            self.forceReconnect(peripheral)
        }
    }

    private func forceReconnect(_ peripheral: CBPeripheral, withBackoff: Bool = false) {
        discoveryWatchdog?.invalidate()
        writeWatchdog?.invalidate()
        txCharacteristic = nil
        rxCharacteristic = nil
        isConnected = false
        connectionStateText = "重新连接手表中…"
        if withBackoff {
            // 退避：didDisconnect 里照常挂 pending connect，但带系统级
            // StartDelay，退避期间不真连；扫描发现也走同一 connectOptions。
            let delay = min(30.0, 3.0 * pow(2.0, Double(reconnectBackoffAttempt)))
            reconnectBackoffAttempt += 1
            backoffUntil = Date().addingTimeInterval(delay)
            log("退避 \(Int(delay)) 秒后重连（第\(reconnectBackoffAttempt)次）")
        } else {
            backoffUntil = nil
        }
        central.cancelPeripheralConnection(peripheral)
        // didDisconnectPeripheral 里挂 pending connect（带退避延迟）+ 扫描兜底
    }

    private func updateReadyState() {
        let ready = peripheral?.state == .connected
            && txCharacteristic?.isNotifying == true
            && rxCharacteristic != nil
        let wasConnected = isConnected
        isConnected = ready
        if ready {
            discoveryWatchdog?.invalidate()
            discoveryRetries = 0
            reconnectBackoffAttempt = 0
            backoffUntil = nil
            lastFrameAt = Date()
            connectionStateText = "已连接手表"
            if !wasConnected {
                log("手表连接就绪")
                // 触发 MTU 协商：iOS 在首次读取 maximumWriteValueLength
                // 或写入超过当前 MTU 的长值时才发起 MTU exchange。
                // 不触发时 MTU 卡在 23，手表每帧只能带 15 字节，
                // 语音分片上千帧必然中途失败（2026-12-26 实测）。
                if let peripheral {
                    let maxResp = peripheral.maximumWriteValueLength(for: .withResponse)
                    let maxNoResp = peripheral.maximumWriteValueLength(for: .withoutResponse)
                    log("MTU 协商触发：最大写入 withResponse=\(maxResp) withoutResponse=\(maxNoResp)")
                }
                // 填充到 180 字节的长 status 帧，强制长写走 MTU 协商；
                // 手表端按前缀识别 "gateway ready"，尾部空格忽略。
                sendStatus("gateway ready" + String(repeating: " ", count: 167))
                pollReply()
            }
        }
    }

    // MARK: - 发送帧（手机 → 手表）

    private func enqueueFrame(type: FrameType, payload: Data) {
        let frame = BLEFrame(type: type, seq: nextSeq, payload: payload)
        nextSeq = nextSeq &+ 1
        writeQueue.append(frame.encoded())
        processWriteQueue()
    }

    private func processWriteQueue() {
        guard !isWriting,
              let peripheral,
              peripheral.state == .connected,
              let rxCharacteristic,
              !writeQueue.isEmpty else {
            return
        }
        let data = writeQueue.removeFirst()
        isWriting = true
        peripheral.writeValue(data, for: rxCharacteristic, type: .withResponse)
        writeWatchdog?.invalidate()
        writeWatchdog = Timer.scheduledTimer(withTimeInterval: 15, repeats: false) { [weak self] _ in
            guard let self, self.isWriting else { return }
            self.log("写入手表超时（15 秒无回调），断开重连…")
            self.isWriting = false
            if let peripheral = self.peripheral {
                self.forceReconnect(peripheral, withBackoff: true)
            }
        }
    }

    private func sendStatus(_ text: String) {
        for chunk in chunkedPayload(Data(text.utf8)) {
            enqueueFrame(type: .status, payload: chunk)
        }
    }

    /// 回复文字按 UTF-8 字节切分（可能切在多字节字符中间），
    /// 手表端拼齐全部 replyTextChunk 后再按 UTF-8 解码。
    /// replyEnd 的 payload 带 replyId，手表据此回 ack(type 6)。
    private func sendReply(_ reply: ServerReply) {
        pendingReplyId = reply.id
        pendingReplySentAt = Date()
        let chunks = chunkedPayload(Data(reply.text.utf8))
        for chunk in chunks {
            enqueueFrame(type: .replyTextChunk, payload: chunk)
        }
        enqueueFrame(type: .replyEnd, payload: Data(reply.id.utf8))
        log("回复已发往手表（\(chunks.count) 帧，id=\(reply.id)）")
    }

    // MARK: - 接收帧（手表 → 手机）

    /// 回送语音送达结果给手表（复用 status 帧）：voice-ok:<文件名> =
    /// 完整收到并成功上传服务器，手表收到才删队列文件；
    /// voice-fail:<文件名> = 上传失败，手表保留文件退避重试。
    private func sendVoiceResult(ok: Bool, name: String) {
        guard !name.isEmpty else { return }
        sendStatus((ok ? "voice-ok:" : "voice-fail:") + name)
        log("已回送语音结果 \(ok ? "voice-ok" : "voice-fail")：\(name)")
    }

    private func resetVoiceReceive() {
        voiceBuffer = Data()
        voiceFileName = ""
        isReceivingVoice = false
        voiceChunkCount = 0
        voiceReceiveStartedAt = nil
        voiceLastChunkAt = nil
    }

    /// 半截语音超时：开始接收后 30 秒没新分片（或一直没分片），
    /// 丢弃并回 voice-fail，让手表退避重试而不是无限等结果。
    private func checkVoiceReceiveTimeout() {
        guard isReceivingVoice else { return }
        let lastActivity = voiceLastChunkAt ?? voiceReceiveStartedAt
        guard let lastActivity,
              Date().timeIntervalSince(lastActivity) > voiceReceiveTimeout else { return }
        let name = voiceFileName
        log("语音未收完超时：\(name) 已收 \(voiceBuffer.count) 字节/"
            + "\(voiceChunkCount) 分片，\(Int(voiceReceiveTimeout)) 秒无新分片，丢弃")
        resetVoiceReceive()
        sendVoiceResult(ok: false, name: name)
    }

    /// 物理帧入口：seq 去重 + 控制帧分片重组，拼完整的逻辑帧才进
    /// handleFrame。非最后一片只攒缓冲、不触发任何业务处理
    /// （半截 voiceStart/ack/status 不能被当完整帧执行）。
    private func handleRawFrame(_ frame: BLEFrame) {
        lastFrameAt = Date()
        if frame.seq == lastRxSeq {
            log("收到重复帧 seq=\(frame.seq) type=\(frame.type.rawValue)（手表重试），忽略")
            return
        }
        lastRxSeq = frame.seq
        // 未分片帧（旧手表全部帧、新表 MTU 足够大时）直通；若同 type
        // 还攒着上一逻辑帧半截缓冲，说明它已被手表放弃，丢弃不误拼。
        guard frame.moreFragments || frame.isFragment else {
            if let stale = fragmentBuffers[frame.type], !stale.isEmpty {
                log("丢弃半截分片缓冲 type=\(frame.type.rawValue) \(stale.count) 字节")
                fragmentBuffers[frame.type] = nil
                fragmentLastSeq[frame.type] = nil
            }
            handleFrame(frame)
            return
        }
        var buffer = fragmentBuffers[frame.type] ?? Data()
        // 首片（0x80 且非 0x40）无条件重置缓冲：上一逻辑帧若被放弃，
        // 其半截缓冲绝不拼到新帧上。中间片再靠 seq 连续性兜底校验。
        if frame.moreFragments, !frame.isFragment, !buffer.isEmpty {
            log("首片到达，丢弃上一逻辑帧半截缓冲 type=\(frame.type.rawValue)"
                + " \(buffer.count) 字节")
            buffer = Data()
        }
        if !buffer.isEmpty,
           let lastSeq = fragmentLastSeq[frame.type],
           frame.seq != lastSeq &+ 1 {
            log("分片 seq 不连续 type=\(frame.type.rawValue) last=\(lastSeq)"
                + " now=\(frame.seq)，丢弃上一逻辑帧半截缓冲 \(buffer.count) 字节")
            buffer = Data()
        }
        // 中间片到达但无缓冲：首片已丢/被放弃，从中间开始攒必然拼错，
        // 整组丢弃（后续中间片同理、末片无缓冲亦丢）。
        if frame.moreFragments, frame.isFragment, buffer.isEmpty {
            log("收到无前置分片的中间片 type=\(frame.type.rawValue)，丢弃")
            return
        }
        // 末片到达但无缓冲：前面的分片全丢了，半截 payload 不能当
        // 完整逻辑帧执行（如缺前半的 ack id），如实丢弃。
        if !frame.moreFragments, buffer.isEmpty {
            log("收到无前置分片的末片 type=\(frame.type.rawValue)，丢弃")
            return
        }
        buffer.append(frame.payload)
        if buffer.count > maxFragmentedPayload {
            fragmentBuffers[frame.type] = nil
            fragmentLastSeq[frame.type] = nil
            log("分片重组超上限 type=\(frame.type.rawValue) \(buffer.count) 字节，丢弃")
            return
        }
        if frame.moreFragments {
            fragmentBuffers[frame.type] = buffer
            fragmentLastSeq[frame.type] = frame.seq
            return
        }
        fragmentBuffers[frame.type] = nil
        fragmentLastSeq[frame.type] = nil
        log("分片重组完成 type=\(frame.type.rawValue) payload=\(buffer.count) 字节")
        handleFrame(BLEFrame(type: frame.type, seq: frame.seq, payload: buffer))
    }

    private func handleFrame(_ frame: BLEFrame) {
        lastFrameAt = Date()
        // 非分片帧到达时先检查半截语音是否已超时（后台 Timer 不跑时的兜底）
        if frame.type != .voiceChunk && frame.type != .voiceStart {
            checkVoiceReceiveTimeout()
        }
        switch frame.type {
        case .voiceStart:
            let newName = frame.payloadString
            if isReceivingVoice {
                // 上一条没收完就被新 voiceStart 打断：记清断点；
                // 不同文件名回 voice-fail 让手表退避，同一文件重发则
                // 以新一轮为准，不回 fail 干扰正在进行的重试。
                let prevName = voiceFileName
                log("语音接收被新 voiceStart 打断：上一条 \(prevName) "
                    + "已收 \(voiceBuffer.count) 字节/\(voiceChunkCount) 分片，"
                    + "新一条 \(newName)")
                if prevName != newName {
                    sendVoiceResult(ok: false, name: prevName)
                }
            }
            voiceBuffer = Data()
            voiceFileName = newName
            isReceivingVoice = true
            voiceChunkCount = 0
            voiceReceiveStartedAt = Date()
            voiceLastChunkAt = nil
            log("开始接收语音：\(voiceFileName.isEmpty ? "(无文件名)" : voiceFileName)")

        case .voiceChunk:
            if !isReceivingVoice {
                // 没收到 voiceStart 也先收下，避免整段语音丢失。
                isReceivingVoice = true
                voiceBuffer = Data()
                voiceChunkCount = 0
                voiceReceiveStartedAt = Date()
                log("未收到 voiceStart，直接接收分片")
            }
            voiceBuffer.append(frame.payload)
            voiceChunkCount += 1
            voiceLastChunkAt = Date()
            if voiceChunkCount == 1 || voiceChunkCount % 50 == 0 {
                log("语音分片累计：\(voiceFileName) \(voiceBuffer.count) 字节/"
                    + "\(voiceChunkCount) 分片")
            }
            if voiceBuffer.count > maxVoiceBytes {
                let name = voiceFileName
                log("语音超过 \(maxVoiceBytes / 1024 / 1024) MB 上限，丢弃：\(name)")
                resetVoiceReceive()
                sendVoiceResult(ok: false, name: name)
            }

        case .voiceEnd:
            let data = voiceBuffer
            let name = voiceFileName
            let chunks = voiceChunkCount
            let elapsed = voiceReceiveStartedAt
                .map { Date().timeIntervalSince($0) } ?? 0
            resetVoiceReceive()
            if data.isEmpty {
                log("收到 voiceEnd 但语音为空：\(name)，回 voice-fail")
                sendVoiceResult(ok: false, name: name)
            } else {
                log("语音接收完成：\(name) \(data.count) 字节/\(chunks) 分片，"
                    + "耗时 \(String(format: "%.1f", elapsed)) 秒，开始上传")
                uploadVoice(data, name: name)
            }

        case .ack:
            let replyId = frame.payloadString
            log("手表 ack 回复 id=\(replyId)")
            if replyId == pendingReplyId {
                pendingReplyId = nil
                pendingReplySentAt = nil
            }
            ackReplyOnServer(id: replyId)

        case .ping:
            // ping 同时是后台唤醒点：回 pong，并顺手拉一次回复。
            sendStatus("pong")
            pollReply()

        case .status:
            log("手表状态：\(frame.payloadString)")

        case .replyTextChunk, .replyEnd:
            log("收到意外的帧 type=\(frame.type.rawValue)（应为手机→手表方向），忽略")
        }
    }

    // MARK: - 服务器转发

    private func uploadVoice(_ data: Data, name: String) {
        // 去重：同一文件名已成功上传过（手表没收到 voice-ok 又重试），
        // 直接回 voice-ok，不重复上传造成服务器重复入库。
        if !name.isEmpty && uploadedVoiceNames.contains(name) {
            log("语音已上传过，去重直接回 voice-ok：\(name)")
            sendVoiceResult(ok: true, name: name)
            return
        }
        if !name.isEmpty && uploadingVoiceNames.contains(name) {
            log("语音正在上传中，忽略重复 voiceEnd：\(name)")
            return
        }
        guard ServerClient.isConfigured else {
            log("未设置服务器地址，语音未上传：\(name)（\(data.count) 字节）")
            sendVoiceResult(ok: false, name: name)
            return
        }
        if !name.isEmpty { uploadingVoiceNames.insert(name) }
        let baseURL = ServerClient.configuredBaseURL
        let token = ServerClient.configuredToken
        let backgroundTask = UIApplication.shared.beginBackgroundTask(withName: "uploadVoice")
        Task { [weak self] in
            do {
                try await ServerClient.uploadVoice(data, name: name,
                                                   baseURL: baseURL, token: token)
                await MainActor.run { [weak self] in
                    guard let self else { return }
                    self.uploadingVoiceNames.remove(name)
                    if !name.isEmpty {
                        self.uploadedVoiceNames.removeAll { $0 == name }
                        self.uploadedVoiceNames.append(name)
                        if self.uploadedVoiceNames.count > 50 {
                            self.uploadedVoiceNames.removeFirst(
                                self.uploadedVoiceNames.count - 50)
                        }
                        UserDefaults.standard.set(self.uploadedVoiceNames,
                            forKey: self.uploadedVoiceNamesDefaultsKey)
                    }
                    self.log("语音上传成功：\(name)")
                    self.sendVoiceResult(ok: true, name: name)
                    // 回复可能需要生成时间：立即拉一次，5 秒后再拉一次，
                    // 之后靠 15 秒定时器 / 手表 ping 继续拉。
                    self.pollReply()
                    DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in
                        self?.pollReply()
                    }
                }
            } catch {
                await MainActor.run { [weak self] in
                    guard let self else { return }
                    self.uploadingVoiceNames.remove(name)
                    self.log("语音上传失败：\(name) \(error.localizedDescription)")
                    self.sendVoiceResult(ok: false, name: name)
                }
            }
            if backgroundTask != .invalid {
                UIApplication.shared.endBackgroundTask(backgroundTask)
            }
        }
    }

    /// 拉取服务器回复并转发给手表。手表未连接时不拉取，
    /// 回复留在服务器上，等连接就绪后自然会被拉到，不会丢。
    private func pollReply(force: Bool = false) {
        guard isConnected else {
            if force { log("手表未连接，暂不拉取回复") }
            return
        }
        // 回复已发、手表 ack 未回且在 60 秒重发间隔内：不重复拉取/重发/刷日志。
        // 服务器上同一条回复会一直被 serve 到 ack 为止，拉了也只是同一条。
        if let pendingReplyId, let sentAt = pendingReplySentAt,
           Date().timeIntervalSince(sentAt) < replyResendInterval {
            if force {
                log("回复 id=\(pendingReplyId) 已发送，等待手表 ack（60 秒内不重发）")
            }
            return
        }
        guard !isPollingReply else { return }
        guard ServerClient.isConfigured else {
            if force || !didWarnNoServer {
                log("未设置服务器地址，跳过回复拉取")
                didWarnNoServer = true
            }
            return
        }
        didWarnNoServer = false
        isPollingReply = true
        let baseURL = ServerClient.configuredBaseURL
        let token = ServerClient.configuredToken
        let backgroundTask = UIApplication.shared.beginBackgroundTask(withName: "pollReply")
        Task { [weak self] in
            var fetched: ServerReply?
            var failure: Error?
            do {
                fetched = try await ServerClient.fetchReply(baseURL: baseURL, token: token)
            } catch {
                failure = error
            }
            await MainActor.run { [weak self] in
                guard let self else { return }
                self.isPollingReply = false
                if let failure {
                    self.log("拉取回复失败：\(failure.localizedDescription)")
                } else if let reply = fetched {
                    if reply.id == self.pendingReplyId,
                       let sentAt = self.pendingReplySentAt,
                       Date().timeIntervalSince(sentAt) < self.replyResendInterval {
                        // 已发给手表、只是 ack 还没回来，避免重复发送（不刷日志）。
                    } else {
                        self.sendReply(reply)
                    }
                }
            }
            if backgroundTask != .invalid {
                UIApplication.shared.endBackgroundTask(backgroundTask)
            }
        }
    }

    private func ackReplyOnServer(id: String) {
        guard !id.isEmpty, ServerClient.isConfigured else { return }
        let baseURL = ServerClient.configuredBaseURL
        let token = ServerClient.configuredToken
        let backgroundTask = UIApplication.shared.beginBackgroundTask(withName: "ackReply")
        Task { [weak self] in
            do {
                try await ServerClient.ackReply(id: id, baseURL: baseURL, token: token)
                await MainActor.run { [weak self] in
                    self?.log("已向服务器确认回复 id=\(id)")
                }
            } catch {
                await MainActor.run { [weak self] in
                    self?.log("向服务器 ack 失败：\(error.localizedDescription)")
                }
            }
            if backgroundTask != .invalid {
                UIApplication.shared.endBackgroundTask(backgroundTask)
            }
        }
    }
}

// MARK: - CBCentralManagerDelegate

extension GatewayManager: CBCentralManagerDelegate {

    /// 状态恢复：App 被系统终止后因蓝牙事件在后台拉起时回调。
    /// 恢复出的外设要重新设 delegate；已连接的直接走服务发现，
    /// 未连接的重新发起 connect（pending connect 会等手表出现）。
    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        log("蓝牙状态恢复")
        if let restored = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] {
            for restoredPeripheral in restored {
                restoredPeripheral.delegate = self
                peripheral = restoredPeripheral
                if restoredPeripheral.state == .connected {
                    handleConnected(restoredPeripheral)
                } else if restoredPeripheral.state == .disconnected {
                    central.connect(restoredPeripheral, options: connectOptions)
                }
            }
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn:
            log("蓝牙已开启")
            reconnectKnownPeripheralIfPossible()
            startScan()
        case .poweredOff:
            connectionStateText = "蓝牙已关闭"
            isConnected = false
            log("蓝牙已关闭")
        case .unauthorized:
            connectionStateText = "蓝牙权限未授权"
            isConnected = false
            log("蓝牙权限未授权，请到系统设置里允许")
        case .unsupported:
            connectionStateText = "此设备不支持蓝牙 LE"
            log("此设备不支持蓝牙 LE")
        case .resetting:
            connectionStateText = "蓝牙重置中…"
            log("蓝牙服务重置中")
        case .unknown:
            connectionStateText = "蓝牙状态未知…"
        @unknown default:
            connectionStateText = "蓝牙状态未知…"
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        // 已经在连接/已连接同一块手表时忽略重复发现（扫描与 pending connect 并行）。
        if let current = self.peripheral,
           current.identifier == peripheral.identifier,
           current.state == .connecting || current.state == .connected {
            return
        }
        log("发现手表：\(peripheral.name ?? "(无名)") RSSI=\(RSSI.intValue)")
        // 换了新外设时，先取消旧的 pending connect。
        if let current = self.peripheral, current.identifier != peripheral.identifier {
            central.cancelPeripheralConnection(current)
        }
        central.stopScan()
        self.peripheral = peripheral
        peripheral.delegate = self
        UserDefaults.standard.set(peripheral.identifier.uuidString, forKey: knownPeripheralDefaultsKey)
        connectionStateText = "连接手表中…"
        central.connect(peripheral, options: connectOptions)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        log("已连接手表：\(peripheral.name ?? peripheral.identifier.uuidString)")
        UserDefaults.standard.set(peripheral.identifier.uuidString, forKey: knownPeripheralDefaultsKey)
        handleConnected(peripheral)
    }

    func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        log("连接失败：\(error?.localizedDescription ?? "未知错误")，继续扫描/重连")
        isConnected = false
        connectionStateText = "连接失败，重试中…"
        // 重新挂 pending connect 并继续扫描，哪个先成功用哪个。
        central.connect(peripheral, options: connectOptions)
        startScan()
    }

    func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        let reason = error?.localizedDescription ?? "正常断开"
        log("手表已断开（\(reason)），自动重连中")
        if isReceivingVoice {
            log("断开时语音未收完：\(voiceFileName) 已收 \(voiceBuffer.count) 字节/"
                + "\(voiceChunkCount) 分片，丢弃半截")
            resetVoiceReceive()
        }
        writeWatchdog?.invalidate()
        txCharacteristic = nil
        rxCharacteristic = nil
        writeQueue.removeAll()
        isWriting = false
        // 半截分片随连接作废，不能拼到重连后的新帧上
        fragmentBuffers.removeAll()
        fragmentLastSeq.removeAll()
        lastRxSeq = nil
        // 断线前排队的回复帧可能没送达，清掉发送时间，
        // 重连后拉取到同一回复时会立即重发（手表按 replyId 去重）。
        pendingReplySentAt = nil
        isConnected = false
        connectionStateText = "已断开，自动重连中…"
        // 无条件挂 pending connect（退避时 connectOptions 带系统 StartDelay，
        // 后台挂起也有效）+ 扫描兜底。绝不能在这里 return 等 Timer，
        // 后台 Timer 不触发 = 断了永远连不上。
        central.connect(peripheral, options: connectOptions)
        startScan()
    }
}

// MARK: - CBPeripheralDelegate

extension GatewayManager: CBPeripheralDelegate {

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if let error {
            log("服务发现失败：\(error.localizedDescription)，断开重连…")
            forceReconnect(peripheral, withBackoff: true)
            return
        }
        guard let service = peripheral.services?.first(where: { $0.uuid == BLEProtocol.serviceUUID }) else {
            log("未找到 Lisa 服务，断开重连刷新缓存…")
            forceReconnect(peripheral, withBackoff: true)
            return
        }
        log("已找到 Lisa 服务，查找特征…")
        peripheral.discoverCharacteristics(
            [BLEProtocol.txCharacteristicUUID, BLEProtocol.rxCharacteristicUUID],
            for: service
        )
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        if let error {
            log("特征发现失败：\(error.localizedDescription)")
            return
        }
        for characteristic in service.characteristics ?? [] {
            switch characteristic.uuid {
            case BLEProtocol.txCharacteristicUUID:
                txCharacteristic = characteristic
                peripheral.setNotifyValue(true, for: characteristic)
            case BLEProtocol.rxCharacteristicUUID:
                rxCharacteristic = characteristic
            default:
                break
            }
        }
        if txCharacteristic == nil || rxCharacteristic == nil {
            log("TX/RX 特征不完整，断开重连刷新缓存…")
            forceReconnect(peripheral, withBackoff: true)
            return
        }
        updateReadyState()
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if let error {
            log("订阅 notify 失败：\(error.localizedDescription)")
        } else if characteristic.isNotifying {
            log("已订阅手表 notify")
            updateReadyState()
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        if let error {
            log("读取特征失败：\(error.localizedDescription)")
            return
        }
        guard characteristic.uuid == BLEProtocol.txCharacteristicUUID,
              let data = characteristic.value else {
            return
        }
        guard let frame = BLEFrame.decode(data) else {
            log("收到无法解析的帧（\(data.count) 字节），忽略")
            return
        }
        handleRawFrame(frame)
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didWriteValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        writeWatchdog?.invalidate()
        isWriting = false
        if let error {
            log("写入手表失败：\(error.localizedDescription)")
        }
        processWriteQueue()
    }
}
