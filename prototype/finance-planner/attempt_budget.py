"""Persistent attempt admission for an isolated planner (no question storage)."""
import sqlite3
from datetime import datetime, timezone
from pathlib import Path


class AttemptBudget:
    def __init__(self, path: Path, limit: int = 20):
        if type(limit) is not int or not 1 <= limit <= 20:
            raise ValueError("invalid attempt limit")
        if not path.is_absolute():
            raise ValueError("absolute state path required")
        self.path = path
        self.limit = limit

    def reserve(self) -> bool:
        # The operator must provision a private persistent directory.
        # Any storage error propagates; callers must fail closed.
        with sqlite3.connect(self.path, timeout=0.25, isolation_level=None) as db:
            try:
                db.execute("PRAGMA synchronous=FULL")
                db.execute("BEGIN IMMEDIATE")
                db.execute("CREATE TABLE IF NOT EXISTS budget (id INTEGER PRIMARY KEY CHECK(id=1), day TEXT NOT NULL, attempts INTEGER NOT NULL CHECK(attempts BETWEEN 0 AND 20))")
                day = datetime.now(timezone.utc).date().isoformat()
                row = db.execute("SELECT day, attempts FROM budget WHERE id=1").fetchone()
                if row and row[0] > day:
                    db.rollback()
                    return False
                count = row[1] if row and row[0] == day else 0
                if count >= self.limit:
                    db.rollback()
                    return False
                db.execute("INSERT INTO budget VALUES (1, ?, ?) ON CONFLICT(id) DO UPDATE SET day=excluded.day, attempts=excluded.attempts", (day, count + 1))
                db.commit()
                return True
            finally:
                db.close()
