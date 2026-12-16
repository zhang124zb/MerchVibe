#!/usr/bin/env python3
"""Serve the native frontend and forward verified same-origin API requests."""
import argparse
import http.client
from ipaddress import ip_address
import mimetypes
import re
import socket
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote, urlsplit

from access import frontend_access

HOP = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade"}
MAX_BODY = 150 * 1024 * 1024


class Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class DualStackServer(Server):
    address_family = socket.AF_INET6

    def server_bind(self):
        self.socket.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
        super().server_bind()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "MerchVibeNative/1"

    def log_message(self, *_):
        # Never log URLs containing query strings, cookie headers or request bodies.
        pass

    def reply(self, status, message):
        body = message.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        if self.command != "HEAD":
            self.wfile.write(body)

    def dispatch(self):
        try:
            parsed = urlsplit(self.path)
            hosts = self.headers.get_all("Host") or []
            origin = self.server.origins.get(hosts[0].lower()) if len(hosts) == 1 else None
            peer = ip_address(self.client_address[0])
            if peer.version == 6 and peer.ipv4_mapped:
                peer = peer.ipv4_mapped
            if (parsed.scheme or parsed.netloc or origin is None
                    or (origin == self.server.local_origin and not peer.is_loopback)):
                return self.reply(421, "Use the configured application URL.")
            request_path = unquote(parsed.path, errors="strict")
            if "\\" in request_path or "\x00" in request_path:
                return self.reply(400, "Invalid path.")
            if request_path.startswith("/api/"):
                if not request_path.startswith(self.server.api_prefix):
                    return self.reply(404, "API not found.")
                return self.proxy(origin, peer)
            if self.command not in {"GET", "HEAD"}:
                return self.reply(405, "Method not allowed.")
            return self.static(request_path)
        except (BrokenPipeError, ConnectionResetError, socket.timeout):
            self.close_connection = True
        except (ValueError, UnicodeError):
            self.reply(400, "Invalid request.")

    def proxy(self, expected_origin, peer):
        if self.headers.get("Transfer-Encoding"):
            self.close_connection = True
            return self.reply(411, "Send a Content-Length header.")
        lengths = self.headers.get_all("Content-Length") or ["0"]
        if len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,12}", lengths[0]):
            return self.reply(400, "Invalid content length.")
        length = int(lengths[0])
        if length > MAX_BODY:
            self.close_connection = True
            return self.reply(413, "Request body exceeds the upload limit.")
        origins = self.headers.get_all("Origin") or []
        sandbox_callback = self.command == "POST" and self.path == "/api/v1/billing/sandbox/callback"
        if ((origins and origins != [expected_origin]) or self.headers.get("Sec-Fetch-Site") == "cross-site"
                or (self.command not in {"GET", "HEAD"} and not origins and not sandbox_callback)):
            return self.reply(403, "Use the corresponding application origin.")
        scheme = urlsplit(expected_origin).scheme
        if scheme == "https" and peer.is_loopback:
            # The loopback TLS proxy replaces this header with its own validated peer address.
            try:
                peer = ip_address(self.headers.get("X-Real-IP", ""))
            except ValueError:
                pass
        connection = http.client.HTTPConnection("127.0.0.1", self.server.api_port, timeout=120)
        response_started = False
        try:
            connection.putrequest(self.command, self.path, skip_host=True, skip_accept_encoding=True)
            connection.putheader("Host", "127.0.0.1:" + str(self.server.api_port))
            connection.putheader("X-Real-IP", str(peer))
            connection.putheader("X-Forwarded-Proto", scheme)
            if origins:
                connection.putheader("Origin", self.server.local_origin)
            for name, value in self.headers.items():
                lower = name.lower()
                if lower in HOP or lower in {"host", "origin", "expect", "x-real-ip", "forwarded", "x-studio-gateway-assertion"} or lower.startswith("x-forwarded-"):
                    continue
                connection.putheader(name, value)
            connection.putheader("Connection", "close")
            connection.endheaders()
            remaining = length
            while remaining:
                data = self.rfile.read(min(64 * 1024, remaining))
                if not data:
                    self.close_connection = True
                    return self.reply(400, "Incomplete request body.")
                connection.send(data)
                remaining -= len(data)
            upstream = connection.getresponse()
            self.send_response(upstream.status, upstream.reason)
            response_started = True
            for name, value in upstream.getheaders():
                if name.lower() not in HOP:
                    self.send_header(name, value)
            # Closing also safely delimits a dechunked upstream response without Content-Length.
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True
            if self.command != "HEAD":
                while True:
                    chunk = upstream.read(64 * 1024)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
        except (OSError, http.client.HTTPException):
            if not response_started:
                self.reply(502, "The local backend is not ready. Check the service status.")
            self.close_connection = True
        finally:
            connection.close()

    def static(self, request_path):
        parts = Path(request_path.lstrip("/")).parts
        if any(part.startswith(".") for part in parts):
            return self.reply(404, "File not found.")
        root = self.server.asset_root
        target = (root / (request_path.lstrip("/") or "index.html")).resolve()
        if not target.is_relative_to(root) or not target.is_file():
            return self.reply(404, "File not found.")
        size = target.stat().st_size
        content_type = mimetypes.guess_type(target.name)[0] or "application/octet-stream"
        if target.suffix in {".js", ".mjs"}:
            content_type = "text/javascript"
        if content_type.startswith("text/") or content_type in {"application/json", "image/svg+xml"}:
            content_type += "; charset=utf-8"
        start, end = 0, size - 1
        status = 200
        requested = self.headers.get("Range")
        if requested:
            match = re.fullmatch(r"bytes=(\d*)-(\d*)", requested)
            if not match or not any(match.groups()) or size == 0:
                return self.reply(416, "Unsupported range.")
            if match.group(1):
                start = int(match.group(1))
                end = min(size - 1, int(match.group(2))) if match.group(2) else size - 1
            else:
                start = max(0, size - int(match.group(2)))
            if start >= size or end < start:
                return self.reply(416, "Range exceeds file length.")
            status = 206
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(max(0, end - start + 1)))
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Cache-Control", "no-cache" if target.name == "index.html" else "public, max-age=3600")
        if status == 206:
            self.send_header("Content-Range", "bytes " + str(start) + "-" + str(end) + "/" + str(size))
        self.end_headers()
        if self.command == "HEAD":
            return
        with target.open("rb") as stream:
            stream.seek(start)
            remaining = end - start + 1
            while remaining > 0:
                chunk = stream.read(min(64 * 1024, remaining))
                if not chunk:
                    break
                self.wfile.write(chunk)
                remaining -= len(chunk)

    do_GET = dispatch
    do_HEAD = dispatch
    do_POST = dispatch
    do_PUT = dispatch
    do_PATCH = dispatch
    do_DELETE = dispatch
    do_OPTIONS = dispatch


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--app", choices=["web", "admin"], required=True)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--api-port", type=int, required=True)
    parser.add_argument("--public-url", default="")
    args = parser.parse_args()
    for port in (args.port, args.api_port):
        if not 1024 <= port <= 65535:
            parser.error("Use ports between 1024 and 65535")
    assets = (args.root.resolve() / "artifacts" / args.app).resolve()
    if not (assets / "index.html").is_file():
        parser.error("Compiled frontend is missing")
    if args.app == "admin" and args.public_url:
        parser.error("The admin frontend uses loopback.")
    try:
        access = frontend_access(args.port, args.public_url)
    except ValueError as error:
        parser.error(str(error))
    server_type = DualStackServer if access.bind == "::" else Server
    server = server_type((access.bind, args.port), Handler)
    server.asset_root = assets
    server.local_origin = access.local_origin
    server.origins = {urlsplit(origin).netloc: origin
                      for origin in (access.local_origin, access.public_origin) if origin}
    server.api_port = args.api_port
    server.api_prefix = "/api/admin/v1/" if args.app == "admin" else "/api/v1/"
    try:
        server.serve_forever(poll_interval=.25)
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
