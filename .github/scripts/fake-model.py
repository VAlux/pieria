"""A deterministic OpenAI-compatible model endpoint for the release smoke tests."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import sys


MODELS = ["qwen3.5:9b-mlx", "gemma4:12b-mlx", "mxbai-embed-large"]


class Handler(BaseHTTPRequestHandler):
    def send(self, content_type, body):
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def json(self, body):
        self.send("application/json", json.dumps(body).encode())

    def do_GET(self):
        if self.path == "/v1/models":
            self.json({"object": "list", "data": [{"id": name, "object": "model"} for name in MODELS]})
        elif self.path == "/api/tags":
            self.json({"models": [{"name": name, "model": name} for name in MODELS]})
        elif self.path == "/":
            self.send("text/plain", b"model fixture is running")
        elif self.path == "/fixture":
            self.send("text/html", b"<html><body><main><h1>Fixture</h1><p>Release smoke test page.</p></main></body></html>")
        else:
            self.send_error(404)

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        model = request.get("model")
        usage = {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
        if self.path == "/v1/embeddings":
            items = request.get("input", [""])
            count = len(items) if isinstance(items, list) else 1
            self.json({"object": "list", "model": model, "usage": usage, "data": [
                {"object": "embedding", "index": i, "embedding": [1.0] + [0.0] * 1023}
                for i in range(count)]})
        elif self.path == "/v1/chat/completions":
            self.json({"id": "fixture", "object": "chat.completion", "model": model, "usage": usage,
                       "choices": [{"index": 0, "finish_reason": "stop",
                                    "message": {"role": "assistant", "content": "[]"}}]})
        else:
            self.send_error(404)


if __name__ == "__main__":
    ThreadingHTTPServer((sys.argv[1], int(sys.argv[2])), Handler).serve_forever()
