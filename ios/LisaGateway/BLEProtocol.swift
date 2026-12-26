import CoreBluetooth
import Foundation

/// 与手表端约定的 BLE GATT 协议。手表作 peripheral 广播，iPhone 作 central。
///
/// 帧格式：[type: UInt8][seq: UInt16 BE][len: UInt16 BE][payload: len 字节]
/// 单帧 payload 上限 180 字节（加上 5 字节帧头共 185 字节，
/// 在 iOS 协商出的常见 MTU 之内；write with response 时 CoreBluetooth
/// 对超长写入也会自动走 long write）。
enum BLEProtocol {
    static let serviceUUID = CBUUID(string: "4C495341-0001-4000-8000-000000000001")
    /// 手表 → 手机，notify。
    static let txCharacteristicUUID = CBUUID(string: "4C495341-0002-4000-8000-000000000001")
    /// 手机 → 手表，write with response。
    static let rxCharacteristicUUID = CBUUID(string: "4C495341-0003-4000-8000-000000000001")

    static let maxPayloadLength = 180
    static let headerLength = 5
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

    /// 编码为一帧。调用方保证 payload 不超过 `BLEProtocol.maxPayloadLength`。
    func encoded() -> Data {
        var data = Data()
        data.reserveCapacity(BLEProtocol.headerLength + payload.count)
        data.append(type.rawValue)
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
        guard let type = FrameType(rawValue: bytes[0]) else { return nil }
        let seq = (UInt16(bytes[1]) << 8) | UInt16(bytes[2])
        let length = Int((UInt16(bytes[3]) << 8) | UInt16(bytes[4]))
        guard data.count >= BLEProtocol.headerLength + length else { return nil }
        let payload = data.subdata(in: BLEProtocol.headerLength..<(BLEProtocol.headerLength + length))
        return BLEFrame(type: type, seq: seq, payload: payload)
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
