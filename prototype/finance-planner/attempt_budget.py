"""Persistent attempt admission for an isolated planner (no question storage)."""
import sqlite3
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path

STATE_PATH = Path("/var/lib/finance-planner/attempts.db")
SCHEMA = """
    CREATE TABLE budget (
        id INTEGER PRIMARY KEY CHECK(id = 1),
        day TEXT NOT NULL,
        attempts INTEGER NOT NULL CHECK(attempts BETWEEN 0 AND 20)
    ) STRICT
"""


def provision(path: Path):
    """Seed the image's empty database so the worker can require an existing file."""
    with closing(sqlite3.connect(path)) as db:
        db.execute(SCHEMA)


class AttemptBudget:
    def __init__(self, path: Path, limit: int = 20):
        if type(limit) is not int or not 1 <= limit <= 20:
            raise ValueError("invalid attempt limit")
        if not path.is_absolute():
            raise ValueError("absolute state path required")
        self.uri = path.as_uri() + "?mode=rw"
        self.limit = limit

    def reserve(self) -> bool:
        with closing(sqlite3.connect(self.uri, uri=True, timeout=0.25, isolation_level=None)) as db:
            db.execute("PRAGMA synchronous=FULL")
            db.execute("BEGIN IMMEDIATE")
            day = datetime.now(timezone.utc).date().isoformat()
            row = db.execute("SELECT day, attempts FROM budget WHERE id = 1").fetchone()
            if row and row[0] > day:
                return False
            count = row[1] if row and row[0] == day else 0
            if count >= self.limit:
                return False
            db.execute(
                """INSERT INTO budget (id, day, attempts) VALUES (1, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET day = excluded.day, attempts = excluded.attempts""",
                (day, count + 1),
            )
            db.commit()
            return True
