"""Measure request fan-out from the pinned CLI in a loopback-only Linux container."""
import base64
from collections import Counter
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import resource
import socket
import ssl
import subprocess
import tempfile
import threading
import time

from worker import CODEX, CODEX_AUTH, CODEX_EXEC, planner_input


FIXTURE = Path("/fixtures")
REQUEST_PATH = "/backend-api/codex/responses"
REPLY = b'{"error":{"message":"synthetic upstream unavailable","type":"server_error"}}'


class MockUpstream(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 5

    def log_message(self, *_):
        pass

    def send_fixture(self):
        method = self.command
        if method == "POST":
            self.rfile.read(int(self.headers.get("Content-Length", "0")))
        upgraded = self.headers.get("Upgrade", "").lower() == "websocket"
        self.server.record_request(method, self.path.split("?", 1)[0], upgraded, self.client_address)
        if self.path.startswith("/backend-api/wham/accounts/check"):
            status = 200
            reply = json.dumps({"accounts": [{
                "id": "synthetic-account",
                "workspace_backend_origin": "https://chatgpt.com",
                "account_routing_override": "NO_CONSTRAINT",
            }]}).encode()
        elif self.path.startswith("/backend-api/codex/models"):
            status = 200
            reply = b'{"models":[]}'
        elif self.path == "/oauth/token":
            status = 200
            reply = json.dumps({"access_token": synthetic_token("rotated")}).encode()
        elif self.server.reject_auth and method == "POST" and self.path == REQUEST_PATH:
            status = 401
            reply = b'{"error":{"message":"synthetic unauthorized","type":"invalid_request_error"}}'
        else:
            status = 426 if upgraded else 500
            reply = REPLY
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(reply)))
        self.end_headers()
        self.wfile.write(reply)

    do_GET = send_fixture
    do_POST = send_fixture


class MockServer(ThreadingHTTPServer):
    daemon_threads = False
    allow_reuse_port = False

    def __init__(self, context, reject_auth):
        self.reject_auth = reject_auth
        self._stats_lock = threading.Lock()
        self._requests = Counter()
        self._post_connections = set()
        super().__init__(("127.0.0.1", 443), MockUpstream)
        try:
            self.socket = context.wrap_socket(
                self.socket, server_side=True, do_handshake_on_connect=False,
            )
        except (OSError, ValueError):
            self.server_close()
            raise

    def record_request(self, method, path, upgraded, address):
        with self._stats_lock:
            self._requests[method, path, upgraded] += 1
            if (method, path, upgraded) == ("POST", REQUEST_PATH, False):
                self._post_connections.add(address)

    def stats(self):
        with self._stats_lock:
            return self._requests.copy(), len(self._post_connections)


def synthetic_token(signature="initial"):
    now = datetime.now(timezone.utc)
    claims = {
        "exp": int((now + timedelta(hours=1)).timestamp()),
        "https://api.openai.com/auth": {
            "chatgpt_account_id": "synthetic-account",
            "chatgpt_plan_type": "plus",
        },
    }
    encoded = base64.urlsafe_b64encode(json.dumps(claims).encode()).decode().rstrip("=")
    return f"e30.{encoded}.synthetic-{signature}"


def write_auth(home):
    now = datetime.now(timezone.utc)
    token = synthetic_token()
    auth = home / "auth.json"
    auth.write_text(json.dumps({
        "auth_mode": "chatgpt",
        "OPENAI_API_KEY": None,
        "tokens": {
            "access_token": token,
            "id_token": token,
            "refresh_token": "synthetic-unused",
            "account_id": "synthetic-account",
        },
        "last_refresh": now.isoformat(),
    }))
    auth.chmod(0o600)


def run_case(context, label, extra_args, reject_auth=False):
    with tempfile.TemporaryDirectory(dir="/run/planner") as workdir:
        home = Path(workdir) / "codex"
        home.mkdir(mode=0o700)
        write_auth(home)
        env = {
            "HOME": workdir,
            "CODEX_HOME": str(home),
            "CODEX_CA_CERTIFICATE": str(FIXTURE / "ca.pem"),
            "PATH": "/nonexistent",
            "LC_ALL": "C.UTF-8",
        }
        version = subprocess.run([CODEX, "--version"], env=env, capture_output=True, check=True, timeout=5)
        assert version.stdout == b"codex-cli 0.178.0\n"
        login = subprocess.run([CODEX, *CODEX_AUTH, "login", "status"], env=env, capture_output=True,
                               check=True, timeout=5)
        assert not login.stdout and login.stderr.strip() == b"Logged in using ChatGPT"
        command = (*CODEX_EXEC[:-1], *extra_args, "-")
        with MockServer(context, reject_auth) as server:
            listener = threading.Thread(target=server.serve_forever)
            listener.start()
            started = time.monotonic()
            try:
                result = subprocess.run(
                    command, env=env, cwd=workdir, capture_output=True,
                    input=planner_input({"question": "Synthetic summary", "today": "2026-12-17"}),
                    timeout=29,
                )
                elapsed = time.monotonic() - started
            finally:
                server.shutdown()
                listener.join()
        # server_close has joined the non-daemon handlers, including keep-alive connections.
        if b"reserved built-in provider IDs" in result.stderr:
            print("CLI rejected the built-in provider override")
        requests, post_connections = server.stats()
        print(label, "status", result.returncode, "elapsed_s", round(elapsed, 2),
              "requests", dict(requests), "post_connections", post_connections)
        return requests["POST", REQUEST_PATH, False]


def main():
    if {name for _, name in socket.if_nameindex()} != {"lo"}:
        raise SystemExit("Run this probe with Docker --network none.")
    if any(socket.gethostbyname(host) != "127.0.0.1" for host in ("chatgpt.com", "auth.openai.com")):
        raise SystemExit("Both mock hosts must resolve to loopback.")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(FIXTURE / "synthetic.pem", FIXTURE / "synthetic.key")
    baseline = run_case(context, "PR #23 flags", ())
    override = run_case(context, "zero retry override", (
        "-c", "model_providers.openai.name='OpenAI'",
        "-c", "model_providers.openai.wire_api='responses'",
        "-c", "model_providers.openai.request_max_retries=0",
        "-c", "model_providers.openai.stream_max_retries=0",
        "-c", "model_providers.openai.supports_websockets=false",
    ))
    alias = (
        "-c", "model_provider='finance-synthetic'",
        "-c", "model_providers.finance-synthetic.name='OpenAI'",
        "-c", "model_providers.finance-synthetic.requires_openai_auth=true",
        "-c", "model_providers.finance-synthetic.wire_api='responses'",
        "-c", "model_providers.finance-synthetic.request_max_retries=0",
        "-c", "model_providers.finance-synthetic.stream_max_retries=0",
        "-c", "model_providers.finance-synthetic.supports_websockets=false",
    )
    alias_500 = run_case(context, "custom alias with zero retries", alias)
    alias_401 = run_case(context, "custom alias with zero retries and 401/refresh",
                         (*alias, "-c", "analytics.enabled=false"), reject_auth=True)
    print("peak_child_rss_kib", resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss)
    assert baseline > 1 and override == 0 and alias_500 == 1 and alias_401 > 1


if __name__ == "__main__":
    main()
