"""Cross-platform checks for the Linux web proxy and portable setup."""
import base64
import http.client
import importlib.util
import json
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPTS = ROOT / "deploy/linux/bin"
sys.path.insert(0, str(SCRIPTS))
from access import frontend_access
from setup import SetupError, portable_service_environment, state_path

spec = importlib.util.spec_from_file_location("native_frontend", SCRIPTS / "web-server.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
calls = []


class Upstream(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        calls.append((self.command, self.path, dict(self.headers)))
        if self.path.startswith("/api/v1/video"):
            data = b"0123456789"
            ranged = self.headers.get("Range")
            if ranged:
                assert ranged == "bytes=2-5"
                data = data[2:6]
            self.send_response(206 if ranged else 200)
            if ranged:
                self.send_header("Content-Range", "bytes 2-5/10")
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        data = b'{"ok":true}'
        self.send_response(200)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Content-Type", "application/json")
        self.send_header("Set-Cookie", "a=1; HttpOnly; SameSite=Strict")
        self.send_header("Set-Cookie", "b=2; HttpOnly; SameSite=Strict")
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        data = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        calls.append((self.command, self.path, dict(self.headers)))
        self.send_response(201)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def request(server, method, path, body=None, **headers):
    connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=3)
    connection.request(method, path, body=body, headers=headers)
    response = connection.getresponse()
    result = response.status, response.getheaders(), response.read()
    connection.close()
    return result


def verify_setup(directory):
    path = Path(directory).resolve()
    assert state_path(path, "state/postgres/data") == path / "state/postgres/data"
    assert state_path(path / "另一个目录", "state/postgres/data") == path / "另一个目录/state/postgres/data"
    for invalid in (str(path / "state/postgres"), "../state/postgres", r"D:\\original\\db", "artifacts/web"):
        try:
            state_path(path, invalid)
        except SetupError:
            continue
        raise AssertionError("Expected a nonportable path to be rejected")
    settings = portable_service_environment({"serviceEnv": {
        "STUDIO_MAIL_HOST": "smtp.example.test", "STUDIO_MAIL_PASSWORD": "fixture-mail",
        "STUDIO_EMAIL_VERIFICATION_KEY": "old-workstation-key", "DEEPSEEK_API_KEY": "fixture-api",
        "STUDIO_JDBC_URL": "jdbc:reject", "STUDIO_MEDIA_DIR": r"D:\\original\\media",
    }})
    assert settings["STUDIO_MAIL_PASSWORD"] == "fixture-mail"
    assert settings["DEEPSEEK_API_KEY"] == "fixture-api"
    assert len(base64.b64decode(settings["STUDIO_EMAIL_VERIFICATION_KEY"], validate=True)) == 32
    assert "STUDIO_JDBC_URL" not in settings and "STUDIO_MEDIA_DIR" not in settings
    assert frontend_access(5173).bind == "127.0.0.1"
    assert frontend_access(5173, "http://192.0.2.16:5173").bind == "0.0.0.0"
    assert frontend_access(5173, "http://[2001:db8::1]:5173").bind == "::"
    domain = frontend_access(5173, "https://Studio.EXAMPLE.test:443/")
    assert domain.bind == "127.0.0.1" and domain.public_origin == "https://studio.example.test"
    for invalid in ("https://example.test/admin", "https://example.test?", "ftp://example.test", "http://a@b.test"):
        try:
            frontend_access(5173, invalid)
        except ValueError:
            continue
        raise AssertionError("Expected a malformed external origin to be rejected")


def main():
    upstream = ThreadingHTTPServer(("127.0.0.1", 0), Upstream)
    upstream.daemon_threads = True
    threading.Thread(target=upstream.serve_forever, daemon=True).start()
    with tempfile.TemporaryDirectory(prefix="native-proxy-") as temporary:
        verify_setup(temporary)
        assets = Path(temporary) / "artifacts/web"
        assets.mkdir(parents=True)
        (assets / "index.html").write_text("<h1>前端就绪</h1>", encoding="utf-8")
        (assets / "bundle.js").write_text("console.log('ready')", encoding="utf-8")
        (Path(temporary) / "state").mkdir()
        (Path(temporary) / "state/runtime.json").write_text('{"secret":"not served"}')
        front = module.Server(("127.0.0.1", 0), module.Handler)
        front.asset_root = assets.resolve()
        loopback = "127.0.0.1:" + str(front.server_port)
        external = "192.0.2.16:" + str(front.server_port)
        domain = "studio.example.test"
        front.local_origin = "http://" + loopback
        front.origins = {loopback: front.local_origin, external: "http://" + external, domain: "https://" + domain}
        front.api_port = upstream.server_port
        front.api_prefix = "/api/v1/"
        threading.Thread(target=front.serve_forever, daemon=True).start()
        try:
            status, headers, body = request(front, "GET", "/")
            assert status == 200 and "前端就绪" in body.decode()
            assert ("X-Content-Type-Options", "nosniff") in headers
            assert request(front, "HEAD", "/")[2] == b""
            assert request(front, "GET", "/", Host="external.example")[0] == 421
            assert request(front, "GET", "/%2e%2e/state/runtime.json")[0] == 404
            assert request(front, "GET", "/.env.local")[0] == 404
            assert request(front, "GET", "/actuator/health")[0] == 404
            assert request(front, "GET", "/api/admin/v1/me")[0] == 404
            assert request(front, "POST", "/", body="x")[0] == 405
            count = len(calls)
            assert request(front, "POST", "/api/v1/test", body="x")[0] == 403
            assert request(front, "POST", "/api/v1/test", body="x", Origin="https://other.example")[0] == 403
            assert request(front, "GET", "/api/v1/test", **{"Sec-Fetch-Site": "cross-site"})[0] == 403
            assert len(calls) == count
            status, headers, body = request(front, "GET", "/api/v1/test?cursor=a%2Fb", Cookie="a=1")
            assert status == 200 and json.loads(body)["ok"]
            assert len([value for name, value in headers if name.lower() == "set-cookie"]) == 2
            assert calls[-1][1] == "/api/v1/test?cursor=a%2Fb" and calls[-1][2]["Cookie"] == "a=1"
            status, _, body = request(front, "POST", "/api/v1/test", body="测试".encode(), Origin=front.local_origin,
                **{"Content-Type": "application/json", "X-Real-IP": "1.2.3.4", "X-Forwarded-Host": "evil.example", "X-Studio-Gateway-Assertion": "untrusted"})
            assert status == 201 and body.decode() == "测试"
            assert all(name not in calls[-1][2] for name in ["X-Forwarded-Host", "X-Studio-Gateway-Assertion"])
            assert calls[-1][2]["X-Real-IP"] == "127.0.0.1"
            assert calls[-1][2]["Origin"] == front.local_origin
            for host, scheme in ((external, "http"), (domain, "https")):
                assert request(front, "GET", "/", Host=host)[0] == 200
                assert request(front, "POST", "/api/v1/test", body="x", Host=host, Origin=front.local_origin)[0] == 403
                forwarded = {"X-Real-IP": "192.0.2.100", "X-Forwarded-Proto": "ftp"}
                assert request(front, "POST", "/api/v1/test", body="x", Host=host, Origin=scheme + "://" + host, **forwarded)[0] == 201
                assert calls[-1][2]["Origin"] == front.local_origin
                assert calls[-1][2]["X-Forwarded-Proto"] == scheme
                assert calls[-1][2]["X-Real-IP"] == ("192.0.2.100" if scheme == "https" else "127.0.0.1")
            status, headers, body = request(front, "GET", "/api/v1/video", Range="bytes=2-5")
            assert status == 206 and body == b"2345" and ("Content-Range", "bytes 2-5/10") in headers
            status, _, body = request(front, "GET", "/bundle.js", Range="bytes=0-6")
            assert status == 206 and body == b"console"
            upstream.shutdown()
            upstream.server_close()
            assert request(front, "GET", "/api/v1/test")[0] == 502
        finally:
            front.shutdown()
            front.server_close()
            upstream.shutdown()
            upstream.server_close()
    print("PASS Linux proxy and setup: local/IP/domain routes, same-origin API, cookies, range requests, private data and portable paths")


if __name__ == "__main__":
    main()
