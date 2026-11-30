"""本地 Mock 模型 API：OpenAI 兼容 /v1/chat/completions。

把收到的 HTTP 请求（头 + 体）和返回的响应（SSE 帧）记录到桌面，
用于观察 fast-agent 真实发出的报文长什么样。
"""
import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DESKTOP = os.path.join(os.path.expanduser("~"), "Desktop")
LOG = os.path.join(DESKTOP, "模型API请求响应.txt")
PORT = 18080

REPLY = "你好！我是本地 Mock 模型服务，本次回答用于验证请求/响应链路。"

_records = []


def write_log():
    with open(LOG, "w", encoding="utf-8") as f:
        f.write("\n".join(_records))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n).decode("utf-8", "replace")
        try:
            req = json.loads(raw)
        except Exception:
            req = {}

        t = time.strftime("%Y-%m-%d %H:%M:%S")
        head = ["=" * 78,
                f"#{len(_records) // 2 + 1}  {t}  {self.command} {self.path}",
                "=" * 78,
                "---- 请求头 ----"]
        for k, v in self.headers.items():
            if k.lower() == "authorization":
                v = v[:12] + "****(脱敏)"
            head.append(f"{k}: {v}")
        head.append("")
        head.append("---- 请求体（格式化 JSON）----")
        head.append(json.dumps(req, ensure_ascii=False, indent=2))
        head.append("")

        stream = bool(req.get("stream"))
        model = req.get("model", "mock-model")

        resp_lines = []

        if stream:
            chunks = [
                {"id": "chatcmpl-mock-1", "object": "chat.completion.chunk",
                 "created": int(time.time()), "model": model,
                 "choices": [{"index": 0, "delta": {"role": "assistant", "content": REPLY},
                              "finish_reason": None}]},
                {"id": "chatcmpl-mock-1", "object": "chat.completion.chunk",
                 "created": int(time.time()), "model": model,
                 "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                 "usage": {"prompt_tokens": 12, "completion_tokens": 20, "total_tokens": 32}},
            ]
            body = "".join(f"data: {json.dumps(c, ensure_ascii=False)}\n\n" for c in chunks)
            body += "data: [DONE]\n\n"
            ct = "text/event-stream; charset=utf-8"
        else:
            body = json.dumps({
                "id": "chatcmpl-mock-1", "object": "chat.completion",
                "created": int(time.time()), "model": model,
                "choices": [{"index": 0, "message": {"role": "assistant", "content": REPLY},
                             "finish_reason": "stop"}],
                "usage": {"prompt_tokens": 12, "completion_tokens": 20, "total_tokens": 32},
            }, ensure_ascii=False)
            ct = "application/json; charset=utf-8"

        b = body.encode("utf-8")
        resp_lines.append(f"---- 响应 ---------------- 状态 200  Content-Type: {ct}")
        if stream:
            resp_lines.extend(body.splitlines())
        else:
            resp_lines.append(json.dumps(json.loads(body), ensure_ascii=False, indent=2))
        resp_lines.append("")

        _records.extend(head)
        _records.extend(resp_lines)
        write_log()

        self.send_response(200)
        self.send_header("Content-Type", ct)
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)


if __name__ == "__main__":
    _records.append(f"# Mock 模型服务启动于 {time.strftime('%Y-%m-%d %H:%M:%S')}，端口 {PORT}\n\n")
    write_log()
    srv = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    print(f"Mock 模型 API 已启动: http://127.0.0.1:{PORT}/v1/chat/completions", flush=True)
    sys.stdout.flush()
    srv.serve_forever()
