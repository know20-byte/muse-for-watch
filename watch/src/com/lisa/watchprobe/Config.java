package com.lisa.watchprobe;

// 应用配置常量（公开仓库占位符，部署前改成你自己的值，不要把真实值提交进仓库）。
//
// HTTP 通道是 BLE 不可用时的回退路径：
//   - LAN_BASE：家里局域网里接收端（receiver）的地址。
//   - PUBLIC_BASE：公网 HTTPS 地址（例如反向代理 / 隧道暴露的接收端）。
//   - TOKEN：与接收端约定的共享 token，请求头 X-Lisa-Token 携带。
// 局域网地址变了也可以不重装，用广播覆盖（见 AlarmReceiver 的 SET_BASE）：
//   adb shell am broadcast -a com.lisa.watchprobe.SET_BASE \
//       -n com.lisa.watchprobe/.AlarmReceiver --es base http://192.168.1.100:8791
public final class Config {
    public static final String LAN_BASE = "http://192.168.1.100:8791";
    public static final String PUBLIC_BASE = "https://your-server.example.com";
    public static final String TOKEN = "CHANGE_ME";
    private Config() {}
}
