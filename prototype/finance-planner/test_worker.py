import http.client
import json
import sqlite3
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from attempt_budget import AttemptBudget, provision
from worker import PlannerHandler, PlannerServer


class WorkerAdmissionTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "attempts.db"
        provision(self.path)
        self.server = PlannerServer(("127.0.0.1", 0), PlannerHandler)
        self.addCleanup(self.server.server_close)
        self.server.authorization = b"Bearer synthetic-worker"
        self.server.deadline = 5
        self.server.attempt_budget = AttemptBudget(self.path, 2)
        thread = threading.Thread(target=self.server.serve_forever)
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(self.server.shutdown)

    def request(self, *, question="synthetic", authorized=True):
        headers = {"Content-Type": "application/json"}
        if authorized:
            headers["Authorization"] = "Bearer synthetic-worker"
        body = json.dumps({"question": question, "today": "2026-12-17"})
        with closing(http.client.HTTPConnection(*self.server.server_address, timeout=5)) as api:
            api.request("POST", "/v1/plan", body=body, headers=headers)
            with api.getresponse() as response:
                return response.status, response.read()

    def test_reserves_before_launch_and_counts_failure_and_timeout(self):
        def launch(payload, deadline):
            with closing(sqlite3.connect(self.path)) as db:
                count, = db.execute("SELECT attempts FROM budget").fetchone()
            if count == 1:
                raise OSError("fixture spawn failed")
            self.assertEqual(count, 2)
            raise TimeoutError

        with patch("worker.plan_with_fixture", side_effect=launch) as fixture:
            self.assertEqual(self.request(authorized=False), (401, b""))
            self.assertEqual(self.request(question=" "), (400, b""))
            self.assertEqual(self.request(), (502, b""))
            self.assertEqual(self.request(), (504, b""))
            self.assertEqual(self.request(), (429, b""))
            self.assertEqual(fixture.call_count, 2)

    def test_storage_errors_prevent_launch(self):
        with patch("worker.plan_with_fixture") as fixture:
            with closing(sqlite3.connect(self.path, isolation_level=None)) as db:
                db.execute("BEGIN IMMEDIATE")
                self.assertEqual(self.request(), (503, b""))
            self.path.write_bytes(b"corrupt")
            self.assertEqual(self.request(), (503, b""))
            self.path.write_bytes(b"")
            self.assertEqual(self.request(), (503, b""))
            self.path.unlink()
            self.assertEqual(self.request(), (503, b""))
            fixture.assert_not_called()
        self.assertFalse(self.path.exists())

    def test_busy_request_does_not_spend_an_attempt(self):
        entered = threading.Event()
        release = threading.Event()

        def launch(payload, deadline):
            entered.set()
            if not release.wait(5):
                raise TimeoutError
            return {"tool": "CURRENT_SUMMARY", "month": None, "compareMonth": None}

        with patch("worker.plan_with_fixture", side_effect=launch):
            with ThreadPoolExecutor(max_workers=1) as pool:
                first = pool.submit(self.request)
                try:
                    self.assertTrue(entered.wait(2))
                    self.assertEqual(self.request(), (503, b""))
                finally:
                    release.set()
                self.assertEqual(first.result()[0], 200)
            self.assertEqual(self.request()[0], 200)
            self.assertEqual(self.request(), (429, b""))

    def test_failed_auth_preflight_does_not_spend_an_attempt(self):
        def check_auth(deadline):
            raise ValueError("synthetic authentication failure")

        self.server.check_planner = check_auth
        with patch("worker.plan_with_fixture") as fixture:
            self.assertEqual(self.request(authorized=False), (401, b""))
            self.assertEqual(self.request(question=" "), (400, b""))
            self.assertEqual(self.request(), (503, b""))
            fixture.assert_not_called()
        with closing(sqlite3.connect(self.path)) as db:
            self.assertIsNone(db.execute("SELECT attempts FROM budget").fetchone())
