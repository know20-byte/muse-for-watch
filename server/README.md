# server — Mac receiver 参考实现

纯 Python 标准库的接收端，跑在家里 Mac（或任何常开机器）上：

- `POST /watch-voice?type=voice`：接收手表语音（m4a 字节），存入 inbox 目录，等你的 AI/脚本处理
- `GET /watch-voice/reply`：取一条待投递回复。把回复文字写成 `.txt` 文件放进 outbox 目录即可投递（文字在响应头 `X-Reply-Text-B64`，手表本地朗读；也可同时放同名 `.m4a` 音频作兜底）；无回复返回 204
- `POST /watch-voice/reply/ack?id=<文件名>`：手表确认收到后，回复文件移入 `outbox/sent/`
- `GET /health`：健康检查
- `POST /watch-report`：JSON 日报存档（可选功能）

所有接口（除 /health）校验请求头 `X-Lisa-Token`，与同目录 `token.txt` 比对；带请求大小上限和按 IP 限流。

## 运行

```bash
# 1. 生成自己的 token（不要用示例值）
openssl rand -hex 16 > token.txt && chmod 600 token.txt
cat token.txt   # 填到 iOS 网关 App 和手表 Config 里
# 2. 启动（默认端口 8791，数据在 ~/muse-for-watch-data/）
python3 watch_receiver.py
```

开机自启可用 launchd（macOS）或 systemd（Linux），把工作目录设为本目录即可。

## 外网访问

手机网关在外面时要能连到这个服务：可用 Tailscale Funnel、Cloudflare Tunnel 或自有域名反向代理把 8791 暴露为 HTTPS。**务必保留 token 校验**，不要裸奔。
