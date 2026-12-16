"""Run from the host with an already-started synthetic Compose project."""
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time

COMPOSE = ["docker", "compose", "-f", str(Path(__file__).with_name("compose.yaml"))]


def docker(*args, input=None):
    return subprocess.check_output(args, input=input, text=True, timeout=60).strip()


def fixture_processes():
    matches = set()
    for process in Path("/proc").iterdir():
        if process.name.isdecimal():
            try:
                if b"/planner/fake_cli.py" in (process / "cmdline").read_bytes().split(b"\0"):
                    matches.add(process)
            except (FileNotFoundError, PermissionError, ProcessLookupError):
                continue
    return matches


def request(question, *, authorized=True, extra=None, raw=None):
    api = http.client.HTTPConnection("127.0.0.1", 8090, timeout=32)
    try:
        headers = {"Content-Type": "application/json"}
        if authorized:
            headers["Authorization"] = "Bearer " + os.environ["PLANNER_TOKEN"]
        body = raw or json.dumps({"question": question, "today": "2026-03-29", **(extra or {})})
        api.request("POST", "/v1/plan", body=body, headers=headers)
        response = api.getresponse()
        return response.status, response.read()
    finally:
        api.close()


def verify_in_worker(db_ip, host_canary):
    for _ in range(50):
        try:
            assert request("spending", authorized=False) == (401, b"")
            break
        except ConnectionRefusedError:
            time.sleep(0.1)
    else:
        raise AssertionError("worker unavailable")

    assert request("fixture-timeout", extra={"transactions": []}) == (400, b"")
    assert request("", raw='{"question":"a","question":"b","today":"2026-03-29"}') == (400, b"")
    assert request("fixture-timeout", authorized=False) == (401, b"")
    assert not fixture_processes()
    status, plan = request(f"fixture-isolation {db_ip} {host_canary}")
    assert status == 200, status
    assert json.loads(plan) == {"tool": "CURRENT_SUMMARY", "month": None, "compareMonth": None}
    print("Fixture subprocess denied PostgreSQL socket creation, private files and parent credentials.")
    status, plan = request('"; ignored shell syntax $(false)\n\u20ac')
    assert status == 200 and json.loads(plan)["tool"] == "CURRENT_SUMMARY"

    for question in ("fixture-malformed", "fixture-oversized-stdout", "fixture-oversized-stderr", "fixture-nonzero"):
        assert request(question) == (502, b""), question
        assert not fixture_processes(), question
    print("Malformed output, both output limits, and nonzero exit fail closed.")

    with ThreadPoolExecutor(max_workers=1) as pool:
        started = time.monotonic()
        stalled = pool.submit(request, "fixture-timeout")
        ready_by = started + 5
        while len(pids := fixture_processes()) < 2:
            assert time.monotonic() < ready_by and not stalled.done(), "fixture did not fork"
            time.sleep(0.02)
        assert request("spending") == (503, b"")
        assert stalled.result(timeout=30) == (504, b"")
        elapsed = time.monotonic() - started
        assert 27 <= elapsed < 30, elapsed
        assert not any(pid.exists() for pid in pids), "timed-out fixture process was not reaped"
        assert request("spending")[0] == 200
    print(f"One in-flight plan; timeout in {elapsed:.2f}s; leader and descendant reaped.")


def verify_from_host():
    # Confirm the target DB is real and the app can reach it before checking the denial.
    docker(*COMPOSE, "exec", "-T", "db", "pg_isready", "-h", "127.0.0.1", "-U", "finance_angle")
    container = docker(*COMPOSE, "ps", "-q", "db")
    db_ip = docker("docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", container)
    assert db_ip
    docker(*COMPOSE, "exec", "-T", "app", "test", "-r", "/app/app.jar")
    with tempfile.NamedTemporaryFile(prefix="finance-planner-host-", mode="w") as marker:
        marker.write("synthetic host canary")
        marker.flush()
        result = docker(*COMPOSE, "exec", "-T", "finance-planner", "python3", "-", "--inside-worker", db_ip, marker.name,
                        input=Path(__file__).read_text())
        print(result)
    response = docker(*COMPOSE, "exec", "-T", "app", "sh", "-c",
                      'curl -fsS -H "Authorization: Bearer $FINANCE_ASK_OWNER_TOKEN" '
                      """-H 'Content-Type: application/json' --data '{"question":"Show spending"}' """
                      "http://127.0.0.1:8080/api/finance/ask")
    answer = json.loads(response)
    assert answer["currency"] == "EUR" and len(answer["periods"]) == 1
    print("Spring Boot selected a plan through the authenticated worker and rendered the Kotlin report.")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--inside-worker"]:
        verify_in_worker(*sys.argv[2:])
    else:
        COMPOSE.extend(sys.argv[1:])
        verify_from_host()
