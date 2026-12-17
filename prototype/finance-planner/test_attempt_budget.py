from contextlib import closing
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from unittest.mock import patch
from attempt_budget import AttemptBudget, provision


class AttemptBudgetTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.path = Path(self.directory.name) / "attempts.db"
        provision(self.path)

    def test_restart_preserves_reservations(self):
        self.assertTrue(AttemptBudget(self.path, 2).reserve())
        self.assertEqual(self.reserve_in_new_process(2), "True")
        self.assertEqual(self.reserve_in_new_process(2), "False")

    def reserve_in_new_process(self, limit):
        return subprocess.check_output(
            [sys.executable, "-c",
             "import sys; from pathlib import Path; from attempt_budget import AttemptBudget; "
             "print(AttemptBudget(Path(sys.argv[1]), int(sys.argv[2])).reserve())",
             str(self.path), str(limit)],
            cwd=Path(__file__).resolve().parent, text=True, timeout=5,
        ).strip()

    def test_concurrent_reservations(self):
        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(self.reserve_in_new_process, [3] * 8))
        self.assertEqual(results.count("True"), 3)

    def test_utc_reset_and_clock_rollback(self):
        budget = AttemptBudget(self.path, 1)
        before_midnight = datetime(2026, 12, 17, 23, 59, 59, tzinfo=timezone.utc)
        after_midnight = datetime(2026, 12, 18, tzinfo=timezone.utc)
        with patch("attempt_budget.datetime") as clock:
            clock.now.side_effect = [before_midnight, before_midnight, after_midnight, before_midnight]
            self.assertTrue(budget.reserve())
            self.assertFalse(budget.reserve())
            self.assertTrue(budget.reserve())
            self.assertFalse(budget.reserve())
            clock.now.assert_called_with(timezone.utc)
        with closing(sqlite3.connect(self.path)) as db:
            self.assertEqual(db.execute("SELECT day, attempts FROM budget").fetchone(), ("2026-12-18", 1))

    def test_invalid_limit_and_storage_failure(self):
        with self.assertRaises(ValueError):
            AttemptBudget(self.path, 21)
        with self.assertRaises(sqlite3.Error):
            AttemptBudget(self.path.with_name("missing.db")).reserve()
        self.assertFalse(self.path.with_name("missing.db").exists())
