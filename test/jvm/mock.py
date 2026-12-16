import http.server, json
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def _models(self, names):
        b = json.dumps({"data": [{"id": n} for n in names]}).encode()
        self.send_response(200); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        if self.path.endswith("/models"):
            self._models(["m1", "m2", "m3"] if "/bad/" in self.path else ["g1"])
    def do_POST(self):
        ln = int(self.headers.get("Content-Length", 0)); self.rfile.read(ln)
        open("/tmp/mockcount", "a").write(("bad" if "/bad/" in self.path else "good") + "\n")
        if "/bad/" in self.path:
            b = json.dumps({"error": {"message": "Your authentication token is invalid. Please sign in again."}}).encode()
            self.send_response(401); self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
        elif "/slow/" in self.path:
            import time; time.sleep(3)
            self.send_response(200); self.send_header("Content-Type", "text/event-stream"); self.end_headers()
            self.wfile.write(("data: " + json.dumps({"choices": [{"delta": {"content": "late"}}]}) + "\n\n").encode()); self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n"); self.wfile.flush()
        elif "/tool/" in self.path:
            c1 = {"choices": [{"delta": {"tool_calls": [{"index": 0, "id": "c1", "type": "function", "function": {"name": "web_search", "arguments": "{\"query\":\"cats\"}"}}]}}]}
            c2 = {"choices": [{"delta": {}, "finish_reason": "tool_calls"}], "usage": {"total_tokens": 42}}
            self.send_response(200); self.send_header("Content-Type", "text/event-stream"); self.end_headers()
            self.wfile.write(("data: " + json.dumps(c1) + "\n\n").encode()); self.wfile.flush()
            self.wfile.write(("data: " + json.dumps(c2) + "\n\n").encode()); self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n"); self.wfile.flush()
        elif "/jsontool/" in self.path:
            b = json.dumps({"choices": [{"message": {"role": "assistant", "content": "", "tool_calls": [{"id": "c2", "type": "function", "function": {"name": "web_search", "arguments": "{\"query\":\"dogs\"}"}}]}}]}).encode()
            self.send_response(200); self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
        elif "/rjtool/" in self.path:
            marker = json.dumps({"tool": "web_search", "args": {"query": "cats"}})
            b = json.dumps({"status": "completed", "output": [{"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": marker}]}], "usage": {"total_tokens": 77}}).encode()
            self.send_response(200); self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
        elif "/json/" in self.path:
            b = json.dumps({"choices": [{"message": {"role": "assistant", "content": "hello"}}], "usage": {"prompt_tokens": 2, "completion_tokens": 1}}).encode()
            self.send_response(200); self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
        else:
            self.send_response(200); self.send_header("Content-Type", "text/event-stream"); self.end_headers()
            for piece in ["hel", "lo"]:
                self.wfile.write(("data: " + json.dumps({"choices": [{"delta": {"content": piece}}]}) + "\n\n").encode()); self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n"); self.wfile.flush()
http.server.HTTPServer(("127.0.0.1", 8931), H).serve_forever()
