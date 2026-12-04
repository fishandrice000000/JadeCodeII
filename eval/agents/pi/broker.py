"""隔离 Pi 的模型凭据，并为每次供应商尝试留存请求与用量。"""

import http.client
import json
import socketserver
import threading
import time
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler

from eval.engine.files import write_json


MODEL = "deepseek-v4.1-flash"
PROVIDER = "opencode-go"
WINDOW = 384 * 1024
OUTPUT = 32_768
MODEL_PATH = "/v1/messages"
TOKEN_FIELDS = {"input_tokens": "input_tokens", "cache_read_input_tokens": "cache_read_tokens",
                "cache_creation_input_tokens": "cache_write_tokens", "output_tokens": "output_tokens"}


def upstream_request(body, headers, key):
    upstream = http.client.HTTPSConnection("opencode.ai", timeout=600)
    forwarded = {name: headers[name] for name in ("anthropic-version", "anthropic-beta", "x-opencode-session")
                 if name in headers}
    forwarded.update({"Authorization": f"Bearer {key}", "Content-Type": "application/json",
                      "Accept": "text/event-stream", "User-Agent": "pi/1.6.1", "x-opencode-client": "pi"})
    try:
        upstream.request("POST", "/inference/go/anthropic" + MODEL_PATH, body, forwarded)
        reply = upstream.getresponse()
        return reply.status, reply.headers, reply, upstream
    except BaseException:
        upstream.close()
        raise


def request_body(handler):
    if length := handler.headers.get("Content-Length"):
        size = int(length)
        if not 0 < size <= 64 * 1024 * 1024:
            raise ValueError("模型请求长度超出范围")
        return handler.rfile.read(size)
    if handler.headers.get("Transfer-Encoding", "").lower() != "chunked":
        raise ValueError("模型请求缺少长度")
    body = bytearray()
    while size := int(handler.rfile.readline(128).split(b";", 1)[0].strip(), 16):
        if size < 0 or len(body) + size > 64 * 1024 * 1024:
            raise ValueError("模型请求长度超出范围")
        body.extend(handler.rfile.read(size))
        if handler.rfile.read(2) != b"\r\n":
            raise ValueError("模型请求的分块无效")
    return bytes(body)


class Handler(BaseHTTPRequestHandler):
    def address_string(self):
        return "pi-loopback"

    def log_message(self, *_args):
        pass

    def send_failure(self, status, reason):
        payload = json.dumps({"type": "error", "error": {"type": "api_error", "message": reason}}).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_POST(self):
        if self.path not in {MODEL_PATH, MODEL_PATH + "?beta=true"}:
            self.send_failure(404, "No active benchmark model request")
            return
        try:
            body = request_body(self)
            request = json.loads(body)
            if (request.get("model") != MODEL or type(request.get("max_tokens")) is not int
                    or not 0 < request["max_tokens"] <= OUTPUT or request.get("stream") is not True):
                raise ValueError("模型、输出额度或流式设置不符合对照配置")
        except (ValueError, AttributeError, OSError):
            self.send_failure(400, "Invalid benchmark model request")
            return
        with self.server.guard:
            run = self.server.current
            if run is not None:
                self.server.sequence += 1
                number = self.server.sequence
        if run is None:
            self.send_failure(404, "No active benchmark model request")
            return
        attempt = {"number": number, **run, "startedAtMs": time.time_ns() // 1_000_000,
                   "providerSessionId": self.headers.get("x-opencode-session")}
        directory = self.server.archive / f"{number:06d}"
        directory.mkdir()
        write_json(directory / "request.json", request)
        write_json(directory / "attempt.json", attempt)
        connection = None
        started_reply = False
        usage = {}
        completed = False
        final_output_reported = False
        try:
            status, headers, stream, connection = self.server.upstream(body, self.headers)
            attempt["httpStatus"] = status
            self.send_response(status)
            for key in ("content-type", "retry-after", "request-id", "x-request-id"):
                if value := headers.get(key):
                    self.send_header(key, value)
            self.end_headers()
            started_reply = True
            for line in stream:
                if line.startswith(b"data:"):
                    try:
                        event = json.loads(line[5:])
                    except ValueError:
                        event = {}
                    if event.get("type") == "message_stop":
                        completed = True
                    fields = event.get("usage") or (event.get("message") or {}).get("usage") or {}
                    if event.get("type") == "message_delta" and type(fields.get("output_tokens")) is int:
                        final_output_reported = True
                    usage.update({target: fields[key] for key, target in TOKEN_FIELDS.items()
                                  if type(fields.get(key)) is int})
                self.wfile.write(line)
                self.wfile.flush()
        except (OSError, http.client.HTTPException) as error:
            attempt["transportError"] = type(error).__name__
            if not started_reply:
                try:
                    self.send_failure(502, "Benchmark model upstream disconnected")
                except OSError:
                    pass
        finally:
            if connection:
                connection.close()
            attempt.update(finishedAtMs=time.time_ns() // 1_000_000, usage=usage, completed=completed,
                           finalUsage=completed and final_output_reported and "input_tokens" in usage)
            write_json(directory / "attempt.json", attempt)


class Broker(socketserver.ThreadingUnixStreamServer):
    daemon_threads = True


@contextmanager
def model_broker(socket_dir, archive, upstream):
    archive.mkdir()
    with Broker(str(socket_dir / "model.sock"), Handler) as server:
        server.archive = archive
        server.upstream = upstream
        server.sequence = 0
        server.guard = threading.Lock()
        server.current = None
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()
