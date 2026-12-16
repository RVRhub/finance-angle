import sqlite3
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from attempt_budget import AttemptBudget


class AttemptBudgetTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.path = Path(self.directory.name) / "attempts.db"

    def test_restart_and_failed_attempts(self):
        self.assertTrue(AttemptBudget(self.path, 2).reserve())
        self.assertTrue(AttemptBudget(self.path, 2).reserve())
        self.assertFalse(AttemptBudget(self.path, 2).reserve())

    def test_concurrent_reservations(self):
        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(lambda _: AttemptBudget(self.path, 3).reserve(), range(8)))
        self.assertEqual(sum(results), 3)

    def test_utc_reset_and_clock_rollback(self):
        budget = AttemptBudget(self.path, 1)
        self.assertTrue(budget.reserve())
        with sqlite3.connect(self.path) as db:
            db.execute("UPDATE budget SET day='2000-01-01'")
        self.assertTrue(budget.reserve())
        with sqlite3.connect(self.path) as db:
            db.execute("UPDATE budget SET day='9999-12-31'")
        self.assertFalse(budget.reserve())

    def test_invalid_limit_and_storage_failure(self):
        with self.assertRaises(ValueError):
            AttemptBudget(self.path, 21)
        with self.assertRaises(sqlite3.Error):
            AttemptBudget(self.path / "missing" / "budget.db").reserve()
