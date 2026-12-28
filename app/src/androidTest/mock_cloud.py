"""模拟百炼的流式接口，供 DeviceTest 的 cloud 模式使用。只监听本机。"""
import json
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

count = 0


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, body, kind="application/json"):
        data = body.encode()
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.reply(200, str(count), "text/plain")

    def do_POST(self):
        global count
        count += 1
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        messages = body["messages"]
        last = messages[-1]["content"]
        text = last if isinstance(last, str) else next(p["text"] for p in last if p["type"] == "text")
        if text == "额度用完":
            return self.reply(403, json.dumps({"error": {"code": "AllocationQuota.FreeTierOnly", "message": "The free tier of the model has been exhausted."}}))
        if text == "钥匙不对":
            return self.reply(401, json.dumps({"error": {"code": "invalid_api_key", "message": "Incorrect API key provided."}}))
        everything = json.dumps(messages, ensure_ascii=False)
        key = "ok" if self.headers["Authorization"] == "Bearer test-key-123" else "bad"
        name = "，你叫小刚" if "小刚" in everything else ""
        answer = f"{body['model']} 收到 {len(messages)} 条，图片 {everything.count('data:image/jpeg;base64,')} 张，key={key}{name}。"
        pieces = [answer[i:i + 4] for i in range(0, len(answer), 4)]
        if text == "慢慢说":
            pieces = ["慢"] * 200
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        try:
            for piece in pieces:
                self.event({"choices": [{"delta": {"content": piece}, "finish_reason": None}]})
                time.sleep(0.2 if text == "慢慢说" else 0.02)
                if text == "断开":
                    return
            self.event({"choices": [{"delta": {"content": ""}, "finish_reason": "stop"}]})
            self.event({"choices": [], "usage": {"prompt_tokens": len(everything), "completion_tokens": len(answer)}})
            self.wfile.write(b"data: [DONE]\n\n")
        except OSError:
            pass

    def event(self, data):
        self.wfile.write(f"data: {json.dumps(data, ensure_ascii=False)}\n\n".encode())
        self.wfile.flush()


ThreadingHTTPServer(("127.0.0.1", 18080), Handler).serve_forever()
