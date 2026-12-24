#!/usr/bin/env python3
# Lisa手表上报接收端：监听局域网 8791，POST /watch-report 存 JSON，GET /health 健康检查。
# 共享 token 在同目录 token.txt（chmod 600），请求头 X-Lisa-Token 校验。
import base64
import hmac
import json
import os
import threading
import time
import urllib.parse
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = os.path.dirname(os.path.abspath(__file__))
REPORT_DIR = os.path.expanduser("~/muse-for-watch-data/reports")
VOICE_INBOX = os.path.expanduser("~/muse-for-watch-data/inbox")
VOICE_OUTBOX = os.path.expanduser("~/muse-for-watch-data/outbox")
PORT = 8791
# 公网暴露后的基本防护：请求大小上限 + 按来源 IP 限流
MAX_REPORT_BYTES = 1 * 1024 * 1024      # 日报 JSON 上限 1MB
MAX_VOICE_BYTES = 10 * 1024 * 1024      # 语音 m4a 上限 10MB
RATE_LIMIT = 120                        # 每 IP 每分钟最多请求数（回复轮询 20 秒一次=3/分，足够）
_rate_lock = threading.Lock()
_rate_hits = {}

with open(os.path.join(BASE, "token.txt")) as f:
    TOKEN = f.read().strip()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        print("%s %s" % (datetime.now().isoformat(timespec="seconds"), fmt % args), flush=True)

    def _authed(self):
        return hmac.compare_digest(self.headers.get("X-Lisa-Token", ""), TOKEN)

    def _rate_ok(self):
        ip = self.client_address[0]
        now = time.time()
        with _rate_lock:
            hits = [t for t in _rate_hits.get(ip, []) if now - t < 60]
            if len(hits) >= RATE_LIMIT:
                _rate_hits[ip] = hits
                return False
            hits.append(now)
            _rate_hits[ip] = hits
            return True

    def _read_body(self, max_bytes):
        length = int(self.headers.get("Content-Length", "0"))
        if length < 0 or length > max_bytes:
            return None
        return self.rfile.read(length)

    def _send(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if not self._rate_ok():
            self._send(429, {"ok": False, "error": "rate limited"})
            return
        if self.path == "/watch-voice/reply":
            if not self._authed():
                self._send(403, {"ok": False, "error": "bad token"})
                return
            os.makedirs(VOICE_OUTBOX, exist_ok=True)
            # 回复单元按文件名前缀分组：纯文字 .txt（手表本地朗读）或 .txt+音频（兜底）或纯音频
            units = {}
            for f in os.listdir(VOICE_OUTBOX):
                stem, ext = os.path.splitext(f)
                if ext in (".m4a", ".mp3", ".wav", ".aac"):
                    units.setdefault(stem, {})["audio"] = f
                elif ext == ".txt":
                    units.setdefault(stem, {})["txt"] = f
            if not units:
                self.send_response(204)
                self.end_headers()
                return
            stem = sorted(units)[0]
            unit = units[stem]
            name = unit.get("audio") or unit["txt"]
            body = b""
            if "audio" in unit:
                with open(os.path.join(VOICE_OUTBOX, unit["audio"]), "rb") as f:
                    body = f.read()
            self.send_response(200)
            self.send_header("Content-Type", "audio/mp4" if body else "text/plain")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("X-Reply-Id", name)
            self.send_header("X-Reply-Audio", "1" if body else "0")
            if "txt" in unit:
                with open(os.path.join(VOICE_OUTBOX, unit["txt"]), "rb") as tf:
                    self.send_header("X-Reply-Text-B64",
                                     base64.b64encode(tf.read()).decode("ascii"))
            self.end_headers()
            if body:
                self.wfile.write(body)
            print("reply served %s audio=%d bytes text=%s" % (
                name, len(body), "txt" in unit), flush=True)
        elif self.path == "/health":
            self._send(200, {"ok": True, "service": "muse-for-watch-receiver"})
        else:
            self._send(404, {"ok": False, "error": "not found"})

    def do_POST(self):
        if not self._rate_ok():
            self._send(429, {"ok": False, "error": "rate limited"})
            return
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/watch-voice":
            if not self._authed():
                self._send(403, {"ok": False, "error": "bad token"})
                return
            qs = urllib.parse.parse_qs(parsed.query)
            vtype = qs.get("type", ["voice"])[0]
            if vtype not in ("voice", "memo"):
                vtype = "voice"
            data = self._read_body(MAX_VOICE_BYTES)
            if data is None:
                self._send(413, {"ok": False, "error": "too large"})
                return
            os.makedirs(VOICE_INBOX, exist_ok=True)
            # 文件名必须唯一：队列积压补发时多条语音同秒到达，
            # 只按秒命名会互相覆盖丢数据（2026-12-25 实测丢 3 条）。
            # 优先用请求提供的 name（手表录音文件名含毫秒时间戳）清洗后作主体；
            # 无 name（iOS 网关转发）用微秒后缀；最后 O_EXCL 独占创建兜底。
            now = datetime.now()
            stamp = now.strftime("%Y%m%d-%H%M%S")
            watch_name = os.path.basename(qs.get("name", [""])[0])
            stem = os.path.splitext(watch_name)[0]
            stem = "".join(c for c in stem if c.isalnum() or c in "._-")[:80].strip("._-")
            if stem:
                base_name = "%s-%s" % (stamp, stem)
            else:
                base_name = "%s-%s-%06d" % (stamp, vtype, now.microsecond)
            name = None
            for attempt in range(1000):
                candidate = base_name + ("" if attempt == 0 else "-%d" % (attempt + 1)) + ".m4a"
                try:
                    fd = os.open(os.path.join(VOICE_INBOX, candidate),
                                 os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o644)
                except FileExistsError:
                    continue
                with os.fdopen(fd, "wb") as f:
                    f.write(data)
                name = candidate
                break
            if name is None:
                self._send(500, {"ok": False, "error": "cannot allocate unique filename"})
                return
            meta = {"type": vtype, "file": name, "bytes": len(data),
                    "received_at": datetime.now().astimezone().isoformat(timespec="seconds"),
                    "watch_name": qs.get("name", [""])[0]}
            with open(os.path.join(VOICE_INBOX, name + ".json"), "w", encoding="utf-8") as f:
                json.dump(meta, f, ensure_ascii=False, indent=2)
            print("voice saved %s type=%s %d bytes" % (name, vtype, len(data)), flush=True)
            self._send(200, {"ok": True, "saved": name})
            return
        if parsed.path == "/watch-voice/reply/ack":
            if not self._authed():
                self._send(403, {"ok": False, "error": "bad token"})
                return
            qs = urllib.parse.parse_qs(parsed.query)
            rid = os.path.basename(qs.get("id", [""])[0])
            stem = os.path.splitext(rid)[0]
            moved = []
            if stem:
                sent = os.path.join(VOICE_OUTBOX, "sent")
                os.makedirs(sent, exist_ok=True)
                for ext in (".txt", ".m4a", ".mp3", ".wav", ".aac"):
                    src = os.path.join(VOICE_OUTBOX, stem + ext)
                    if os.path.exists(src):
                        os.rename(src, os.path.join(sent, stem + ext))
                        moved.append(stem + ext)
            if moved:
                print("reply acked %s moved=%s" % (rid, ",".join(moved)), flush=True)
            self._send(200, {"ok": True})
            return
        if parsed.path != "/watch-report":
            self._send(404, {"ok": False, "error": "not found"})
            return
        if not self._authed():
            self._send(403, {"ok": False, "error": "bad token"})
            return
        try:
            raw = self._read_body(MAX_REPORT_BYTES)
            if raw is None:
                self._send(413, {"ok": False, "error": "too large"})
                return
            payload = json.loads(raw.decode("utf-8"))
        except Exception as e:
            self._send(400, {"ok": False, "error": str(e)})
            return
        date = str(payload.get("date", datetime.now().strftime("%Y-%m-%d")))
        # 防路径穿越：只允许 YYYY-MM-DD 形态
        safe = "".join(c for c in date if c.isdigit() or c == "-")[:10]
        suffix = "-test" if payload.get("test") else ""
        os.makedirs(REPORT_DIR, exist_ok=True)
        payload["_received_at"] = datetime.now().astimezone().isoformat(timespec="seconds")
        path = os.path.join(REPORT_DIR, safe + suffix + ".json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump(payload, f, ensure_ascii=False, indent=2)
        print("saved %s hr=%s steps=%s" % (
            path,
            payload.get("heart_rate_summary", {}).get("count"),
            payload.get("steps")), flush=True)
        self._send(200, {"ok": True, "saved": os.path.basename(path)})


if __name__ == "__main__":
    os.makedirs(REPORT_DIR, exist_ok=True)
    os.makedirs(VOICE_INBOX, exist_ok=True)
    os.makedirs(VOICE_OUTBOX, exist_ok=True)
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    print("muse-for-watch-receiver listening on %d, reports -> %s" % (PORT, REPORT_DIR), flush=True)
    server.serve_forever()
