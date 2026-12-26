import Foundation

/// 与用户自配服务器（Mac receiver）的 HTTP 接口：
/// - POST {base}/watch-voice?type=voice&name=文件名  body = m4a 字节，头 X-Lisa-Token
///   （name 为手表录音文件名，服务器清洗后作入库名主体，便于追溯/去重核对）
/// - GET  {base}/watch-voice/reply             204 = 无回复；200 时文字在头
///                                             X-Reply-Text-B64（Base64 UTF-8），
///                                             id 在头 X-Reply-Id
/// - POST {base}/watch-voice/reply/ack?id=...  确认回复已送达手表
///
/// base 与 token 都由用户在设置界面填写，存 UserDefaults；代码里不硬编码
/// 任何真实地址或 token。
struct ServerReply {
    let id: String
    let text: String
}

enum ServerClientError: LocalizedError {
    case invalidBaseURL(String)
    case httpStatus(Int, String)
    case invalidResponse

    var errorDescription: String? {
        switch self {
        case .invalidBaseURL(let value):
            return "服务器地址无效：\(value)"
        case .httpStatus(let code, let body):
            return body.isEmpty ? "服务器返回 HTTP \(code)" : "服务器返回 HTTP \(code)：\(body)"
        case .invalidResponse:
            return "服务器响应无法解析"
        }
    }
}

enum ServerClient {
    /// UserDefaults 键名，ContentView 的 @AppStorage 与 GatewayManager 共用。
    static let baseURLDefaultsKey = "serverBaseURL"
    static let tokenDefaultsKey = "lisaToken"

    /// 占位符，仅作输入框提示，不是真实地址。
    static let baseURLPlaceholder = "https://your-server.example.com"

    static var configuredBaseURL: String {
        UserDefaults.standard.string(forKey: baseURLDefaultsKey) ?? ""
    }

    static var configuredToken: String {
        UserDefaults.standard.string(forKey: tokenDefaultsKey) ?? ""
    }

    static var isConfigured: Bool {
        !configuredBaseURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// 预填配置（可选）：自用打包时可在 App 包内放一个 PrefilledConfig.plist，
    /// 含 serverBaseURL / lisaToken 两键，首次启动自动填入 UserDefaults，
    /// 省去手动输入。公开仓库不含此文件，逻辑自动跳过；真实地址/token
    /// 只应出现在本地自用产物里，绝不提交到仓库。
    /// 触发条件：地址为空，或 token 为空/明显填错（如填成了文件路径）。
    static func applyPrefilledConfigIfNeeded() {
        guard let url = Bundle.main.url(forResource: "PrefilledConfig", withExtension: "plist"),
              let dict = NSDictionary(contentsOf: url) as? [String: String],
              let base = dict[baseURLDefaultsKey], !base.isEmpty,
              let token = dict[tokenDefaultsKey], !token.isEmpty else {
            return
        }
        let defaults = UserDefaults.standard
        let currentBase = (defaults.string(forKey: baseURLDefaultsKey) ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let currentToken = (defaults.string(forKey: tokenDefaultsKey) ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let tokenLooksWrong = currentToken.isEmpty
            || currentToken.contains("/")
            || currentToken.hasPrefix("~")
        if currentBase.isEmpty || tokenLooksWrong {
            defaults.set(base, forKey: baseURLDefaultsKey)
            defaults.set(token, forKey: tokenDefaultsKey)
        }
    }

    // MARK: - 接口

    static func uploadVoice(_ data: Data, name: String,
                            baseURL: String, token: String) async throws {
        let encodedName = name.addingPercentEncoding(
            withAllowedCharacters: .urlQueryAllowed) ?? ""
        let path = encodedName.isEmpty
            ? "/watch-voice?type=voice"
            : "/watch-voice?type=voice&name=\(encodedName)"
        var request = try makeRequest(baseURL: baseURL, pathAndQuery: path, token: token)
        request.httpMethod = "POST"
        request.setValue("audio/mp4", forHTTPHeaderField: "Content-Type")
        request.httpBody = data
        request.timeoutInterval = 60
        let (body, response) = try await URLSession.shared.data(for: request)
        try checkStatus(response, body: body)
    }

    /// 返回 nil 表示暂无回复（HTTP 204）。
    static func fetchReply(baseURL: String, token: String) async throws -> ServerReply? {
        var request = try makeRequest(baseURL: baseURL, pathAndQuery: "/watch-voice/reply", token: token)
        request.httpMethod = "GET"
        request.timeoutInterval = 15
        let (body, response) = try await URLSession.shared.data(for: request)
        guard let http = response as? HTTPURLResponse else {
            throw ServerClientError.invalidResponse
        }
        if http.statusCode == 204 {
            return nil
        }
        try checkStatus(http, body: body)

        let replyId = http.value(forHTTPHeaderField: "X-Reply-Id") ?? ""
        var text = ""
        if let encoded = http.value(forHTTPHeaderField: "X-Reply-Text-B64"),
           let decoded = Data(base64Encoded: encoded),
           let decodedText = String(data: decoded, encoding: .utf8) {
            text = decodedText
        } else if let bodyText = String(data: body, encoding: .utf8),
                  !bodyText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            // 兜底：个别实现可能把文字放在 body 里。
            text = bodyText
        }
        guard !text.isEmpty else { return nil }
        return ServerReply(id: replyId, text: text)
    }

    static func ackReply(id: String, baseURL: String, token: String) async throws {
        let trimmed = try validatedBase(baseURL)
        guard var components = URLComponents(string: trimmed + "/watch-voice/reply/ack") else {
            throw ServerClientError.invalidBaseURL(baseURL)
        }
        components.queryItems = [URLQueryItem(name: "id", value: id)]
        guard let url = components.url else {
            throw ServerClientError.invalidBaseURL(baseURL)
        }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = 15
        applyToken(token, to: &request)
        let (body, response) = try await URLSession.shared.data(for: request)
        try checkStatus(response, body: body)
    }

    // MARK: - 内部

    /// 校验并规整 base：去首尾空白和尾部斜杠，必须是 http/https 绝对地址。
    /// base 可以带路径前缀，如 https://example.com/lisa，后面直接拼接口路径。
    private static func validatedBase(_ baseURL: String) throws -> String {
        var trimmed = baseURL.trimmingCharacters(in: .whitespacesAndNewlines)
        while trimmed.hasSuffix("/") {
            trimmed.removeLast()
        }
        guard let url = URL(string: trimmed),
              let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              url.host != nil else {
            throw ServerClientError.invalidBaseURL(baseURL)
        }
        return trimmed
    }

    private static func makeRequest(baseURL: String, pathAndQuery: String, token: String) throws -> URLRequest {
        let trimmed = try validatedBase(baseURL)
        guard let url = URL(string: trimmed + pathAndQuery) else {
            throw ServerClientError.invalidBaseURL(baseURL)
        }
        var request = URLRequest(url: url)
        applyToken(token, to: &request)
        return request
    }

    private static func applyToken(_ token: String, to request: inout URLRequest) {
        let trimmed = token.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty {
            request.setValue(trimmed, forHTTPHeaderField: "X-Lisa-Token")
        }
    }

    private static func checkStatus(_ response: URLResponse, body: Data) throws {
        guard let http = response as? HTTPURLResponse else {
            throw ServerClientError.invalidResponse
        }
        try checkStatus(http, body: body)
    }

    private static func checkStatus(_ http: HTTPURLResponse, body: Data) throws {
        guard (200..<300).contains(http.statusCode) else {
            let snippet = String(data: body.prefix(200), encoding: .utf8) ?? ""
            throw ServerClientError.httpStatus(http.statusCode, snippet)
        }
    }
}
