#!/usr/bin/env python3
"""Local HTTP test server for AmphoraKit macOS E2E tests.

Serves files under --root with:
  - Normal GET & strict HTTP Range/206 support for /files/... and /v1/...
  - /bad-206/<name>: returns HTTP 206 with mismatched Content-Range
  - /unexpected-206/<name>: returns HTTP 206 even without a Range header
  - /overflow/<name>: streams file + 64 extra garbage bytes without Content-Length
"""

from __future__ import annotations

import argparse
import hashlib
import http.server
import json
import pathlib
import re
import socketserver
import sys
import threading
import urllib.parse

RANGE_RE = re.compile(r"^bytes=(\d+)-(\d*)$")


class AmphoraTestServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def make_handler(root: pathlib.Path, echo_port: int):
    itch_state = {"resolve_count": 0, "expired_hits": 0}
    itch_lock = threading.Lock()

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args) -> None:  # noqa: A002
            return

        def _resolve(self, rel: str) -> pathlib.Path | None:
            clean = rel.lstrip("/")
            candidate = (root / clean).resolve()
            if not str(candidate).startswith(str(root.resolve())):
                return None
            if not candidate.is_file():
                return None
            return candidate

        def do_GET(self) -> None:
            parsed = urllib.parse.urlsplit(self.path)
            path = parsed.path

            if path.startswith("/bad-206/"):
                f = self._resolve(path[len("/bad-206/"):])
                if f is None:
                    self.send_error(404)
                    return
                data = f.read_bytes()
                chunk = data[1:]
                self.send_response(206)
                self.send_header("Content-Range", f"bytes 0-{len(chunk) - 1}/{len(data)}")
                self.send_header("Content-Length", str(len(chunk)))
                self.end_headers()
                self.wfile.write(chunk)
                return

            if path.startswith("/unexpected-206/"):
                f = self._resolve(path[len("/unexpected-206/"):])
                if f is None:
                    self.send_error(404)
                    return
                data = f.read_bytes()
                self.send_response(206)
                self.send_header("Content-Range", f"bytes 0-{len(data) - 1}/{len(data)}")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
                return

            if path.startswith("/overflow/"):
                f = self._resolve(path[len("/overflow/"):])
                if f is None:
                    self.send_error(404)
                    return
                data = f.read_bytes() + (b"X" * 64)
                self.send_response(200)
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(data)
                self.close_connection = True
                return

            if path == "/stall":
                self.send_response(200)
                self.send_header("Content-Length", "4096")
                self.end_headers()
                self.wfile.flush()
                threading.Event().wait(10.0)
                return

            if path == "/redirect-to-http":
                self.send_response(302)
                self.send_header("Location", "http://evil.example/payload.bin")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return

            if path.startswith("/redirect-local/"):
                target = "/" + path[len("/redirect-local/"):]
                self.send_response(302)
                self.send_header("Location", target)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return

            if path.startswith("/itch/"):
                self._handle_itch(path, parsed.query)
                return

            f = self._resolve(path)
            if f is None:
                body = b'{"error":"not_found"}'
                self.send_response(404)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return

            data = f.read_bytes()
            query = urllib.parse.parse_qs(parsed.query)
            expected_sha = (query.get("sha") or [None])[0]
            if expected_sha is not None:
                actual_sha = hashlib.sha256(data).hexdigest()
                if actual_sha != expected_sha.lower():
                    next_meta = f.with_name(f.stem + ".meta.json.next")
                    if next_meta.is_file():
                        next_meta.replace(f.with_name(f.stem + ".meta.json"))
                    body = b'{"error":"digest_mismatch"}'
                    self.send_response(409)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return

            total = len(data)
            range_hdr = self.headers.get("Range")
            if range_hdr:
                m = RANGE_RE.match(range_hdr.strip())
                if not m:
                    self.send_error(416)
                    return
                start = int(m.group(1))
                end = int(m.group(2)) if m.group(2) else total - 1
                if start >= total or end < start:
                    self.send_error(416)
                    return
                end = min(end, total - 1)
                chunk = data[start : end + 1]
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
                self.send_header("Content-Length", str(len(chunk)))
                self.end_headers()
                self.wfile.write(chunk)
                return

            self.send_response(200)
            self.send_header("Content-Length", str(total))
            self.end_headers()
            self.wfile.write(data)

        def _send_json(self, code: int, body: bytes) -> None:
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _handle_itch(self, path: str, query_str: str) -> None:
            sub = path[len("/itch"):]
            if sub == "/redir-evil":
                self.send_response(302)
                self.send_header("Location", "https://evil.example/steal")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if sub == "/redir-secret":
                self.send_response(302)
                self.send_header("Location", f"http://127.0.0.1:{echo_port}/echo")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if sub == "/cdn/expired":
                with itch_lock:
                    itch_state["expired_hits"] += 1
                self._send_json(403, b'{"error":"expired"}')
                return
            if sub == "/cdn/fresh":
                f = self._resolve("files/itch-celeste.zip")
                if f is None:
                    self.send_error(404)
                    return
                data = f.read_bytes()
                self.send_response(200)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
                return

            auth = self.headers.get("Authorization")
            if auth != "Bearer macos-secret-itch-key-77":
                self._send_json(401, b'{"errors":["invalid key"]}')
                return
            if sub == "/profile":
                self._send_json(200, b'{"user":{"id":11,"username":"mac_player","display_name":"Mac Player"}}')
                return
            if sub == "/profile/owned-keys":
                self._send_json(
                    200,
                    b'{"per_page":50,"owned_keys":[{"id":888,"game":{"id":101,"title":"Celeste Demo","p_windows":true,"min_price":500,"short_text":"Climb!","user":{"display_name":"Maddy"}}}]}',
                )
                return
            if sub == "/profile/collections":
                self._send_json(200, b'{"collections":[]}')
                return
            if sub == "/profile/games":
                self._send_json(200, b'{"games":[]}')
                return
            if sub == "/search/games":
                self._send_json(
                    200,
                    b'{"per_page":50,"games":[{"id":202,"title":"Free Mac Indie","p_windows":true,"min_price":0,"classification":"game"}]}',
                )
                return
            if sub == "/games/101/uploads":
                f = self._resolve("files/itch-celeste.zip")
                size = f.stat().st_size if f is not None else 0
                md5_hex = hashlib.md5(f.read_bytes()).hexdigest() if f is not None else ""
                payload = (
                    f'{{"uploads":[{{"id":801,"filename":"celeste-win.zip","display_name":"Windows",'
                    f'"size":{size},"md5_hash":"{md5_hex}","build":{{"id":77}},"p_windows":true}}]}}'
                ).encode("utf-8")
                self._send_json(200, payload)
                return
            if sub == "/uploads/801/download":
                with itch_lock:
                    itch_state["resolve_count"] += 1
                    n = itch_state["resolve_count"]
                loc = "/itch/cdn/expired" if n == 1 else "/itch/cdn/fresh"
                self.send_response(302)
                self.send_header("Location", loc)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self._send_json(404, b'{"error":"not_found"}')

    return Handler


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=pathlib.Path, required=True)
    parser.add_argument("--port-file", type=pathlib.Path, required=True)
    args = parser.parse_args()

    args.root.mkdir(parents=True, exist_ok=True)
    class EchoHandler(http.server.BaseHTTPRequestHandler):
        def log_message(self, fmt: str, *a) -> None:
            pass

        def do_GET(self) -> None:
            exfil = self.headers.get("X-Exfil") or ""
            body = json.dumps({"x_exfil": exfil}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    echo_srv = AmphoraTestServer(("127.0.0.1", 0), EchoHandler)
    echo_port = echo_srv.server_address[1]
    threading.Thread(target=echo_srv.serve_forever, daemon=True).start()

    srv = AmphoraTestServer(("127.0.0.1", 0), make_handler(args.root, echo_port))
    port = srv.server_address[1]
    args.port_file.write_text(f"{port}\n", encoding="utf-8")
    sys.stdout.flush()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
        echo_srv.shutdown()
        echo_srv.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
