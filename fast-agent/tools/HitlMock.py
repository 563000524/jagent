"""验证 HITL：第一次请求返回 ask_user 工具调用，收到带 ConfirmResult 的恢复请求后返回正文。"""
import json
import os
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DESKTOP = os.path.join(os.path.expanduser("~"), "Desktop")
LOG = os.path.join(DESKTOP, "HITL抓包.txt")
PORT = 18080
_seen = []


def log(s):
    _seen.append(s)
    with open(LOG, "w", encoding="utf-8") as f:
        f.write("\n".join(_seen))


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        req = json.loads(self.rfile.read(n).decode("utf-8", "replace"))
        msgs = req.get("messages", [])
        has_confirm = any(m.get("role") == "tool" for m in msgs)
        log("=" * 70)
        log("REQ " + time.strftime("%H:%M:%S") + " has_confirm=" + str(has_confirm))
        for m in msgs:
            log(f"  role={m.get('role')} content={json.dumps(m.get('content'), ensure_ascii=False)[:300]}")

        ts = int(time.time())
        if has_confirm:
            chunks = [{"id": "c1", "object": "chat.completion.chunk", "created": ts, "model": "m",
                       "choices": [{"index": 0, "delta": {"content": "好的，按你的回答继续。"}, "finish_reason": None}]},
                      {"id": "c1", "object": "chat.completion.chunk", "created": ts, "model": "m",
                       "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]}]
        else:
            chunks = [{"id": "c0", "object": "chat.completion.chunk", "created": ts, "model": "m",
                       "choices": [{"index": 0, "delta": {"tool_calls": [{"index": 0, "id": "call_ask_1",
                           "type": "function", "function": {"name": "ask_user",
                           "arguments": json.dumps({"title": "确认细节", "questions": "[{\"id\":\"p\",\"question\":\"目标平台？\",\"type\":\"single\",\"options\":[\"Windows\",\"Linux\"]}]"}, ensure_ascii=False)}}]},
                           "finish_reason": None}]},
                      {"id": "c0", "object": "chat.completion.chunk", "created": ts, "model": "m",
                       "choices": [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}]}]
        body = "".join("data: " + json.dumps(c, ensure_ascii=False) + "\n\n" for c in chunks) + "data: [DONE]\n\n"
        b = body.encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)


if __name__ == "__main__":
    log("HITL mock start " + time.strftime("%H:%M:%S"))
    ThreadingHTTPServer(("127.0.0.1", PORT), H).serve_forever()
