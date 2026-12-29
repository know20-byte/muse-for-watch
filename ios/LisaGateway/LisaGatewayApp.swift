import SwiftUI

@main
struct LisaGatewayApp: App {
    // StateObject 在 App 启动时即创建 GatewayManager，从而立刻创建
    // CBCentralManager。App 被系统终止后因蓝牙事件在后台拉起时，
    // 同样会走到这里，状态恢复回调才能恢复与手表的连接。
    @StateObject private var gateway = GatewayManager()

    init() {
        // 自用包内预填配置（若有）在界面读取 UserDefaults 前先填好。
        ServerClient.applyPrefilledConfigIfNeeded()
    }

    var body: some Scene {
        WindowGroup {
            TabView {
                ContentView()
                    .environmentObject(gateway)
                    .tabItem { Label("手表", systemImage: "applewatch") }
                RobotView()
                    .tabItem { Label("机器人", systemImage: "video.fill") }
            }
        }
    }
}
