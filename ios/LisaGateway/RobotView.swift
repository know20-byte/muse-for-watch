import SwiftUI

/// 机器人遥控页：MJPEG 实时画面 + 底盘方向键 + 机械臂微调。
/// 服务器是家里 Mac 的 robot-receiver（局域网）。
struct RobotView: View {
    @AppStorage("robotBaseURL") private var baseURL = "https://mac-mini.taild81638.ts.net:8443"
    @StateObject private var stream = MJPEGStream()
    @State private var msg = ""
    @State private var showSettings = false

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                HStack {
                    Text("Lisa 移动监视器").font(.headline)
                    Spacer()
                    Button { showSettings.toggle() } label: {
                        Image(systemName: "gearshape")
                    }
                }
                if showSettings {
                    TextField("服务器地址", text: $baseURL)
                        .textFieldStyle(.roundedBorder)
                        .autocapitalization(.none)
                    Button("重连画面") { stream.start(baseURL + "/stream") }
                }
                ZStack {
                    Color.black
                    if let img = stream.image {
                        Image(uiImage: img).resizable().scaledToFit()
                    } else {
                        VStack {
                            ProgressView().tint(.white)
                            Text("连接画面中…").foregroundColor(.white).font(.caption)
                        }
                    }
                }
                .aspectRatio(4.0 / 3.0, contentMode: .fit)
                .cornerRadius(12)

                Text(msg.isEmpty ? " " : msg)
                    .font(.footnote).foregroundColor(.orange)

                // 底盘
                VStack(spacing: 8) {
                    HStack { Spacer(); driveBtn("前进", "fwd", .green); Spacer() }
                    HStack {
                        driveBtn("左转", "left", .green)
                        driveBtn("停", "stop", .red)
                        driveBtn("右转", "right", .green)
                    }
                    HStack { Spacer(); driveBtn("后退", "back", .green); Spacer() }
                }
                // 机械臂：最上面6号爪子，最下面1号底座
                VStack(spacing: 8) {
                    servoRow("6号 爪子", "servo6", "张开", "闭合")
                    servoRow("5号 腕旋转", "servo5", "左转", "右转")
                    servoRow("4号 腕俯仰", "servo4", "向后", "向前")
                    servoRow("3号 肘", "servo3", "向后", "向前")
                    servoRow("2号 肩", "servo2", "向后", "向前")
                    servoRow("1号 底座", "servo1", "左转", "右转")
                }
            }
            .padding()
        }
        .onAppear { stream.start(baseURL + "/stream") }
        .onDisappear { stream.stop() }
    }

    private func driveBtn(_ title: String, _ action: String, _ color: Color) -> some View {
        Button(title) { send(action) }
            .font(.title3.bold())
            .frame(maxWidth: .infinity, minHeight: 56)
            .background(color)
            .foregroundColor(.white)
            .cornerRadius(12)
    }

    private func servoRow(_ name: String, _ code: String, _ l: String, _ r: String) -> some View {
        HStack {
            driveBtn("◀ " + l, code + "_minus", .blue)
            Text(name).frame(maxWidth: .infinity)
            driveBtn(r + " ▶", code + "_plus", .blue)
        }
    }

    private func send(_ action: String) {
        guard let url = URL(string: baseURL + "/drive") else { return }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if let u = Bundle.main.url(forResource: "PrefilledConfig", withExtension: "plist"),
           let d = NSDictionary(contentsOf: u) as? [String: String],
           let t = d["driveToken"] {
            req.setValue(t, forHTTPHeaderField: "X-Drive-Token")
        }
        req.httpBody = try? JSONSerialization.data(withJSONObject: ["action": action])
        req.timeoutInterval = 10
        URLSession.shared.dataTask(with: req) { data, _, err in
            DispatchQueue.main.async {
                if let err = err { msg = "连接失败：\(err.localizedDescription)"; return }
                if let data = data,
                   let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                    if (obj["ok"] as? Bool) == true { msg = "\(action) 完成" }
                    else { msg = (obj["error"] as? String) ?? "失败" }
                }
            }
        }.resume()
    }
}

/// MJPEG 解析：从字节流里切 JPEG 帧（FFD8…FFD9）。
final class MJPEGStream: NSObject, ObservableObject, URLSessionDataDelegate {
    @Published var image: UIImage?
    private var session: URLSession?
    private var task: URLSessionDataTask?
    private var buffer = Data()

    func start(_ urlString: String) {
        stop()
        guard let url = URL(string: urlString) else { return }
        var req = URLRequest(url: url)
        // 画面接口已加钥匙锁: 与 /drive 一样带 driveToken
        if let u = Bundle.main.url(forResource: "PrefilledConfig", withExtension: "plist"),
           let d = NSDictionary(contentsOf: u) as? [String: String],
           let t = d["driveToken"] {
            req.setValue(t, forHTTPHeaderField: "X-Drive-Token")
        }
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 15
        session = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
        task = session?.dataTask(with: req)
        task?.resume()
    }

    func stop() {
        task?.cancel(); task = nil
        session?.invalidateAndCancel(); session = nil
        buffer.removeAll()
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        buffer.append(data)
        // 找最后一帧完整 JPEG
        let soi = Data([0xFF, 0xD8]), eoi = Data([0xFF, 0xD9])
        while let s = buffer.range(of: soi),
              let e = buffer.range(of: eoi, in: s.lowerBound..<buffer.endIndex) {
            let frame = buffer[s.lowerBound..<e.upperBound]
            if let img = UIImage(data: Data(frame)) {
                DispatchQueue.main.async { self.image = img }
            }
            buffer.removeSubrange(buffer.startIndex..<e.upperBound)
        }
        if buffer.count > 2_000_000 { buffer.removeAll() }
    }
}
