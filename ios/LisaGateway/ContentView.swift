import SwiftUI

/// 中文界面：连接状态卡片、服务器设置、最近日志。
/// 服务器地址与 token 通过 @AppStorage 存 UserDefaults，
/// GatewayManager / ServerClient 读同一组键，输入即自动保存。
/// 注意：token 明文存 UserDefaults，仅适合个人自用设备；
/// 如需更高安全性可改存 Keychain。
///
/// 配色：深海军蓝底 + 青绿主色，状态色统一为
/// 已连接=薄荷绿 / 搜索重连中=天蓝 / 蓝牙不可用=玫红。
struct ContentView: View {
    @EnvironmentObject private var gateway: GatewayManager
    @AppStorage(ServerClient.baseURLDefaultsKey) private var serverBaseURL = ""
    @AppStorage(ServerClient.tokenDefaultsKey) private var token = ""

    @State private var showToken = false
    @State private var pulse = false
    @FocusState private var focusedField: Field?

    private enum Field {
        case server
        case token
    }

    // MARK: - 连接状态归类
    //
    // GatewayManager 只暴露 isConnected 与 connectionStateText，
    // 这里按文案关键词归类，不侵入 BLE 逻辑：
    // isConnected 为真即已连接；蓝牙关闭/未授权/不支持为不可用；
    // 其余（等待、扫描、连接中、查找服务、断开自动重连…）都算搜索重连中。

    private enum ConnectionKind {
        case connected
        case searching
        case unavailable

        var color: Color {
            switch self {
            case .connected: return Palette.mint
            case .searching: return Palette.sky
            case .unavailable: return Palette.rose
            }
        }

        var iconName: String {
            switch self {
            case .connected: return "applewatch"
            case .searching: return "antenna.radiowaves.left.and.right"
            case .unavailable: return "exclamationmark.triangle.fill"
            }
        }

        var badgeText: String {
            switch self {
            case .connected: return "已连接"
            case .searching: return "搜索中"
            case .unavailable: return "未连接"
            }
        }

        var subtitle: String {
            switch self {
            case .connected: return "语音与回复的转发通道已就绪"
            case .searching: return "保持手表在附近，连上后会自动恢复转发"
            case .unavailable: return "请在系统设置中检查蓝牙开关与权限"
            }
        }
    }

    private var connectionKind: ConnectionKind {
        if gateway.isConnected {
            return .connected
        }
        let text = gateway.connectionStateText
        if text.contains("已关闭") || text.contains("未授权") || text.contains("不支持") {
            return .unavailable
        }
        return .searching
    }

    /// 徽章文案：已发现手表、正在建连时显示「连接中」，其余沿用状态归类。
    private var badgeText: String {
        let text = gateway.connectionStateText
        if connectionKind == .searching,
           text.contains("连接手表中") || text.contains("查找服务") {
            return "连接中"
        }
        return connectionKind.badgeText
    }

    private var isServerConfigured: Bool {
        !serverBaseURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && !token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    // MARK: - 主体

    var body: some View {
        NavigationStack {
            ZStack {
                Palette.backgroundGradient
                    .ignoresSafeArea()

                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        header
                        statusCard
                        serverCard
                        logCard
                        backgroundNote
                    }
                    .padding(.horizontal, 20)
                    .padding(.top, 12)
                    .padding(.bottom, 32)
                }
                .scrollDismissesKeyboard(.interactively)
            }
            .toolbar(.hidden, for: .navigationBar)
            .toolbar {
                ToolbarItemGroup(placement: .keyboard) {
                    Spacer()
                    Button("完成") { focusedField = nil }
                }
            }
        }
        .preferredColorScheme(.dark)
        .onAppear {
            withAnimation(.easeInOut(duration: 1.2).repeatForever(autoreverses: true)) {
                pulse = true
            }
        }
    }

    // MARK: - 页眉

    private var header: some View {
        HStack(spacing: 14) {
            Image("HeaderIcon")
                .resizable()
                .scaledToFill()
                .frame(width: 48, height: 48)
                .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))

            VStack(alignment: .leading, spacing: 3) {
                Text("Muse for Watch")
                    .font(.title2.weight(.bold))
                    .foregroundColor(Palette.textPrimary)
                Text("把手表语音转发给 Lisa，再把回复送回手表")
                    .font(.footnote)
                    .foregroundColor(Palette.textSecondary)
            }

            Spacer()
        }
        .padding(.bottom, 2)
    }

    // MARK: - 连接状态卡片

    private var statusCard: some View {
        let kind = connectionKind

        return VStack(alignment: .leading, spacing: 18) {
            HStack(spacing: 16) {
                ZStack {
                    // 搜索中时扩散的脉冲圈
                    Circle()
                        .stroke(kind.color.opacity(0.45), lineWidth: 2)
                        .frame(width: 58, height: 58)
                        .scaleEffect(pulse ? 1.28 : 1.0)
                        .opacity(kind == .searching ? (pulse ? 0.0 : 0.7) : 0.0)

                    Circle()
                        .fill(kind.color.opacity(0.16))
                        .frame(width: 58, height: 58)

                    Image(systemName: kind.iconName)
                        .font(.system(size: 26, weight: .medium))
                        .foregroundColor(kind.color)
                }

                VStack(alignment: .leading, spacing: 5) {
                    HStack(spacing: 8) {
                        Text(gateway.connectionStateText)
                            .font(.title3.weight(.semibold))
                            .foregroundColor(Palette.textPrimary)
                            .lineLimit(1)
                            .truncationMode(.tail)
                            .minimumScaleFactor(0.8)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .layoutPriority(0)

                        Text(badgeText)
                            .font(.caption2.weight(.semibold))
                            .foregroundColor(kind.color)
                            .lineLimit(1)
                            .fixedSize(horizontal: true, vertical: false)
                            .layoutPriority(1)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3)
                            .background(Capsule().fill(kind.color.opacity(0.16)))
                    }

                    Text(kind.subtitle)
                        .font(.footnote)
                        .foregroundColor(Palette.textSecondary)
                }

                Spacer(minLength: 0)
            }

            HStack(spacing: 12) {
                Button {
                    gateway.restartConnection()
                } label: {
                    Label("重新扫描 / 重连", systemImage: "arrow.clockwise")
                }
                .buttonStyle(GatewayButtonStyle(filled: true))

                Button {
                    gateway.checkReplyNow()
                } label: {
                    Label("立即检查回复", systemImage: "tray.and.arrow.down")
                }
                .buttonStyle(GatewayButtonStyle(filled: false))
            }
        }
        .padding(20)
        .background(
            RoundedRectangle(cornerRadius: 22, style: .continuous)
                .fill(
                    LinearGradient(
                        colors: [kind.color.opacity(0.14), Palette.cardFill],
                        startPoint: .topLeading,
                        endPoint: .bottomTrailing
                    )
                )
        )
        .overlay(
            RoundedRectangle(cornerRadius: 22, style: .continuous)
                .stroke(kind.color.opacity(0.28), lineWidth: 1)
        )
        .animation(.easeInOut(duration: 0.35), value: gateway.connectionStateText)
    }

    // MARK: - 服务器设置

    private var serverCard: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 8) {
                Image(systemName: "server.rack")
                    .foregroundColor(Palette.teal)
                Text("服务器设置")
                    .font(.headline)
                    .foregroundColor(Palette.textPrimary)

                Spacer()

                HStack(spacing: 5) {
                    Circle()
                        .fill(isServerConfigured ? Palette.mint : Palette.amber)
                        .frame(width: 7, height: 7)
                    Text(isServerConfigured ? "已配置" : "未填写完整")
                        .font(.caption)
                        .foregroundColor(Palette.textSecondary)
                }
            }

            VStack(alignment: .leading, spacing: 8) {
                fieldLabel("服务器地址", systemImage: "link")
                TextField(ServerClient.baseURLPlaceholder, text: $serverBaseURL)
                    .keyboardType(.URL)
                    .textContentType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled(true)
                    .submitLabel(.next)
                    .focused($focusedField, equals: .server)
                    .onSubmit { focusedField = .token }
                    .modifier(FieldStyle(isFocused: focusedField == .server))
            }

            VStack(alignment: .leading, spacing: 8) {
                fieldLabel("Token", systemImage: "key.fill")
                HStack(spacing: 8) {
                    Group {
                        if showToken {
                            TextField("X-Lisa-Token", text: $token)
                        } else if token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            SecureField("X-Lisa-Token", text: $token)
                        } else {
                            // 预填/已保存 token：SecureField 对外部写入的值常不渲染圆点，
                            // 看着像空的。固定显示 8 个掩码点（不暴露真实长度/值），
                            // 点眼睛切换到可编辑明文框。
                            Text("••••••••")
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .contentShape(Rectangle())
                                .onTapGesture { showToken = true }
                        }
                    }
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled(true)
                    .submitLabel(.done)
                    .focused($focusedField, equals: .token)
                    .onSubmit { focusedField = nil }

                    Button {
                        showToken.toggle()
                    } label: {
                        Image(systemName: showToken ? "eye.slash" : "eye")
                            .font(.system(size: 15))
                            .foregroundColor(Palette.textSecondary)
                    }
                    .accessibilityLabel(showToken ? "隐藏 Token" : "显示 Token")
                }
                .modifier(FieldStyle(isFocused: focusedField == .token))
            }

            Text("填写你自己的服务器地址和 token，输入后自动保存。不要把真实 token 提交到公开仓库。")
                .font(.caption)
                .foregroundColor(Palette.textTertiary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(20)
        .modifier(CardStyle())
    }

    private func fieldLabel(_ title: String, systemImage: String) -> some View {
        HStack(spacing: 6) {
            Image(systemName: systemImage)
                .font(.caption)
            Text(title)
                .font(.subheadline.weight(.medium))
        }
        .foregroundColor(Palette.textSecondary)
    }

    // MARK: - 日志

    private var logCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Image(systemName: "terminal")
                    .foregroundColor(Palette.teal)
                Text("最近日志")
                    .font(.headline)
                    .foregroundColor(Palette.textPrimary)

                Spacer()

                if !gateway.logs.isEmpty {
                    Text("最新在上 · 共 \(gateway.logs.count) 条")
                        .font(.caption)
                        .foregroundColor(Palette.textTertiary)
                }
            }

            if gateway.logs.isEmpty {
                HStack(spacing: 8) {
                    Image(systemName: "text.alignleft")
                    Text("暂无日志")
                }
                .font(.footnote)
                .foregroundColor(Palette.textTertiary)
                .padding(.vertical, 4)
            } else {
                VStack(alignment: .leading, spacing: 7) {
                    ForEach(
                        Array(gateway.logs.suffix(20).reversed().enumerated()),
                        id: \.offset
                    ) { _, line in
                        LogRow(line: line)
                    }
                }
                .textSelection(.enabled)
            }
        }
        .padding(20)
        .modifier(CardStyle())
    }

    // MARK: - 后台说明

    private var backgroundNote: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: "moon.zzz.fill")
                .font(.footnote)
                .foregroundColor(Palette.textTertiary)
                .padding(.top, 1)

            VStack(alignment: .leading, spacing: 4) {
                Text("后台保活")
                    .font(.footnote.weight(.semibold))
                    .foregroundColor(Palette.textSecondary)
                Text("本 App 靠蓝牙后台模式保活，切到后台仍可收发。请不要在多任务界面上滑杀掉 App，杀掉后必须手动重新打开才会恢复连接。")
                    .font(.footnote)
                    .foregroundColor(Palette.textTertiary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.horizontal, 4)
    }
}

// MARK: - 日志行（时间弱化、内容等宽小字）

private struct LogRow: View {
    let line: String

    /// 日志格式为 "[HH:mm:ss] 内容"，拆开后时间单独弱化显示。
    private var parts: (time: String, message: String) {
        if line.hasPrefix("["), let close = line.firstIndex(of: "]") {
            let time = String(line[line.index(after: line.startIndex)..<close])
            let message = String(line[line.index(after: close)...])
                .trimmingCharacters(in: .whitespaces)
            return (time, message)
        }
        return ("", line)
    }

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            if !parts.time.isEmpty {
                Text(parts.time)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundColor(Palette.teal.opacity(0.75))
            }
            Text(parts.message)
                .font(.system(size: 12, design: .monospaced))
                .foregroundColor(Palette.textSecondary)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
    }
}

// MARK: - 配色与共用样式

private enum Palette {
    static let textPrimary = Color(red: 0.95, green: 0.97, blue: 1.00)
    static let textSecondary = Color(red: 0.68, green: 0.74, blue: 0.84)
    static let textTertiary = Color(red: 0.48, green: 0.54, blue: 0.65)

    static let teal = Color(red: 0.18, green: 0.83, blue: 0.75)
    static let mint = Color(red: 0.20, green: 0.83, blue: 0.60)
    static let sky = Color(red: 0.22, green: 0.74, blue: 0.97)
    static let amber = Color(red: 0.98, green: 0.75, blue: 0.28)
    static let rose = Color(red: 0.98, green: 0.44, blue: 0.52)

    static let cardFill = Color.white.opacity(0.05)
    static let cardBorder = Color.white.opacity(0.08)
    static let fieldFill = Color.white.opacity(0.06)

    static let backgroundGradient = LinearGradient(
        colors: [
            Color(red: 0.04, green: 0.07, blue: 0.13),
            Color(red: 0.06, green: 0.11, blue: 0.18),
            Color(red: 0.03, green: 0.05, blue: 0.10)
        ],
        startPoint: .topLeading,
        endPoint: .bottomTrailing
    )

    static let accentGradient = LinearGradient(
        colors: [teal, sky],
        startPoint: .topLeading,
        endPoint: .bottomTrailing
    )
}

/// 普通卡片：半透明白底 + 细边框 + 大圆角。
private struct CardStyle: ViewModifier {
    func body(content: Content) -> some View {
        content
            .background(
                RoundedRectangle(cornerRadius: 22, style: .continuous)
                    .fill(Palette.cardFill)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 22, style: .continuous)
                    .stroke(Palette.cardBorder, lineWidth: 1)
            )
    }
}

/// 输入框：内嵌圆角底，聚焦时边框变青绿。
private struct FieldStyle: ViewModifier {
    let isFocused: Bool

    func body(content: Content) -> some View {
        content
            .font(.system(size: 15, design: .monospaced))
            .foregroundColor(Palette.textPrimary)
            .padding(.horizontal, 14)
            .padding(.vertical, 12)
            .background(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .fill(Palette.fieldFill)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .stroke(
                        isFocused ? Palette.teal.opacity(0.7) : Palette.cardBorder,
                        lineWidth: 1
                    )
            )
            .animation(.easeInOut(duration: 0.2), value: isFocused)
    }
}

/// 统一按钮：主按钮青绿渐变填充，次按钮描边半透明；按下轻微缩放。
private struct GatewayButtonStyle: ButtonStyle {
    let filled: Bool

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.subheadline.weight(.semibold))
            .lineLimit(1)
            .minimumScaleFactor(0.85)
            .foregroundColor(filled ? Color(red: 0.02, green: 0.10, blue: 0.12) : Palette.textPrimary)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 13)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(
                        filled
                            ? AnyShapeStyle(Palette.accentGradient)
                            : AnyShapeStyle(Color.white.opacity(0.07))
                    )
            )
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .stroke(filled ? Color.clear : Palette.cardBorder, lineWidth: 1)
            )
            .scaleEffect(configuration.isPressed ? 0.97 : 1.0)
            .opacity(configuration.isPressed ? 0.85 : 1.0)
            .animation(.easeOut(duration: 0.15), value: configuration.isPressed)
    }
}

struct ContentView_Previews: PreviewProvider {
    static var previews: some View {
        ContentView()
            .environmentObject(GatewayManager())
    }
}
