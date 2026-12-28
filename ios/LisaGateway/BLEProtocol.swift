import CoreBluetooth
import Foundation

/// 与手表端约定的 BLE GATT 协议。手表作 peripheral 广播，iPhone 作 central。
///
/// 帧格式：[type: UInt8][seq: UInt16 BE][len: UInt16 BE][payload: len 字节]
/// 单帧 payload 上限 180 字节（加上 5 字节帧头共 185 字节，
/// 在 iOS 协商出的常见 MTU 之内；write with response 时 CoreBluetooth
/// 对超长写入也会自动走 long write）。
///
/// 控制帧分片（网关 1.3.2 / 手表 2.9.6，P0）：手表→手机的
/// voiceStart/ack/status 按当前 MTU 切分，整帧 ≤ mtu-3（MTU=23 时
/// payload ≤15 字节）。type 字节高位 0x80 置位 = 本逻辑帧还有后续
/// 分片，两比特状态机：首片 0x80、中间片 0xC0、末片 0x40。
/// 向后兼容：旧手表从不置位，
/// 帧按单帧直接处理；MTU 足够大时新表也不分片，帧与旧版一致。
/// 手机→手表方向暂不分片，仍靠 long write + 手表 preparedBuf 拼装。
enum BLEProtocol {
    static let serviceUUID = CBUUID(string: "4C495341-0001-4000-8000-000000000001")
    /// 手表 → 手机，notify。
    static let txCharacteristicUUID = CBUUID(string: "4C495341-0002-4000-8000-000000000001")
    /// 手机 → 手表，write with response。
    static let rxCharacteristicUUID = CBUUID(string: "4C495341-0003-4000-8000-000000000001")

    static let maxPayloadLength = 180
    static let headerLength = 5
    /// type 高位分片标志：还有后续分片。
    static let moreFragmentsFlag: UInt8 = 0x80
    /// type 次高位标志：中间片/末片置位（首片仅 0x80、中间片 0xC0、
    /// 末片仅 0x40、未分片两标志皆清零）。
    static let fragmentFlag: UInt8 = 0x40
}

enum FrameType: UInt8 {
    case voiceStart = 1   // payload = UTF-8 文件名（手表 → 手机）
    case voiceChunk = 2   // payload = m4a 分片（手表 → 手机）
    case voiceEnd = 3     // payload 为空（手表 → 手机）
    case replyTextChunk = 4 // payload = 回复文字 UTF-8 分片（手机 → 手表）
    case replyEnd = 5     // payload = UTF-8 replyId（手机 → 手表），手表据此回 ack
    case ack = 6          // payload = UTF-8 replyId（手表 → 手机）
    case ping = 7         // payload 为空（手表 → 手机）
    case status = 8       // payload = UTF-8 状态文字（双向）；含语音送达结果
                          // "voice-ok:<文件名>"/"voice-fail:<文件名>"（手机 → 手表，
                          // 网关完整收到并成功上传服务器才回 ok，手表收到才删队列）
}

struct BLEFrame {
    let type: FrameType
    let seq: UInt16
    let payload: Data
    /// 本逻辑帧还有后续分片（type 0x80 标志）。手机→手表方向恒为 false。
    var moreFragments: Bool = false
    /// 中间片/末片标志（type 0x40）；首片为 moreFragments 且此为 false。
    var isFragment: Bool = false

    /// 编码为一帧。调用方保证 payload 不超过 `BLEProtocol.maxPayloadLength`。
    func encoded() -> Data {
        var data = Data()
        data.reserveCapacity(BLEProtocol.headerLength + payload.count)
        data.append(type.rawValue
            | (moreFragments ? BLEProtocol.moreFragmentsFlag : 0)
            | (isFragment ? BLEProtocol.fragmentFlag : 0))
        data.append(UInt8(seq >> 8))
        data.append(UInt8(seq & 0x00FF))
        let length = UInt16(payload.count)
        data.append(UInt8(length >> 8))
        data.append(UInt8(length & 0x00FF))
        data.append(payload)
        return data
    }

    /// 从一次 notify 的数据解码一帧。约定一次 notify 只携带一帧；
    /// 数据不足帧头、len 超出实际数据或 type 未知时返回 nil。
    static func decode(_ data: Data) -> BLEFrame? {
        guard data.count >= BLEProtocol.headerLength else { return nil }
        let bytes = [UInt8](data)
        let moreFragments = bytes[0] & BLEProtocol.moreFragmentsFlag != 0
        let isFragment = bytes[0] & BLEProtocol.fragmentFlag != 0
        guard let type = FrameType(
            rawValue: bytes[0] & ~(BLEProtocol.moreFragmentsFlag
                | BLEProtocol.fragmentFlag)) else { return nil }
        let seq = (UInt16(bytes[1]) << 8) | UInt16(bytes[2])
        let length = Int((UInt16(bytes[3]) << 8) | UInt16(bytes[4]))
        guard data.count >= BLEProtocol.headerLength + length else { return nil }
        let payload = data.subdata(in: BLEProtocol.headerLength..<(BLEProtocol.headerLength + length))
        return BLEFrame(type: type, seq: seq, payload: payload,
                        moreFragments: moreFragments, isFragment: isFragment)
    }

    var payloadString: String {
        String(data: payload, encoding: .utf8) ?? ""
    }
}

/// 把一段数据切成不超过单帧上限的分片。空数据返回一个空分片，
/// 保证接收端至少收到一帧（例如空回复文字时仍有 replyTextChunk 可选，
/// 调用方也可自行跳过）。
func chunkedPayload(_ data: Data, maxLength: Int = BLEProtocol.maxPayloadLength) -> [Data] {
    guard !data.isEmpty else { return [Data()] }
    var chunks: [Data] = []
    var offset = 0
    while offset < data.count {
        let end = min(offset + maxLength, data.count)
        chunks.append(data.subdata(in: offset..<end))
        offset = end
    }
    return chunks
}
