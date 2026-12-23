import contextlib
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

import portable as p
from database import schema


class PortableTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()
        self.home = self.root / "station"
        self.home.mkdir()
        self.vault = self.root / "vault"
        self.db = self.home / "ai-team.db"
        with contextlib.closing(sqlite3.connect(self.db)) as db, db:
            db.executescript(schema())
            db.execute("INSERT INTO experience(id,project,state,content) VALUES(?,?,?,?)",
                       (p.digest(b"key\n{}"), "key", "VERIFIED", "{}"))
        self.pin = p.backup(self.home, self.vault, "alpha")["pin"]

    def test_duplicate_is_free_and_restore_is_separate(self):
        files = set(self.vault.iterdir())
        self.assertEqual(p.backup(self.home, self.vault, "alpha")["pin"], self.pin)
        self.assertEqual(files, set(self.vault.iterdir()))
        before = p.checksum(self.db)
        a, result = p.restore(self.vault, "alpha", self.pin, self.home)
        b, _ = p.restore(self.vault, "alpha", self.pin, self.home)
        self.assertNotEqual(a, b)
        self.assertEqual(result["experience"][0]["status"], "NO_TARGET")
        self.assertEqual(p.checksum(self.db), before)

    def test_prior_snapshot_and_conflict(self):
        with contextlib.closing(sqlite3.connect(self.db)) as db, db:
            db.execute("""INSERT INTO experience_usage(project,task_id,node,experience_id,revision,decision)
                          SELECT project,'1','qa',id,revision,'CONTRADICTED' FROM experience""")
        current = p.backup(self.home, self.vault, "alpha")["pin"]
        self.assertNotEqual(current, self.pin)
        for pin, expected in [(current, "CONFLICT"), (self.pin, "NO_TARGET")]:
            _, report = p.restore(self.vault, "alpha", pin, self.root)
            self.assertEqual(report["experience"][0]["status"], expected)

    def test_cross_project_and_corruption(self):
        with self.assertRaises(ValueError):
            p.restore(self.vault, "beta", self.pin, self.root)
        manifest = json.loads((self.vault / (self.pin + ".json")).read_text())
        (self.vault / manifest["database"]["parts"][0]).write_bytes(b"corrupt")
        with self.assertRaises(ValueError):
            p.restore(self.vault, "alpha", self.pin, self.root)
        self.assertFalse(list(self.root.glob("restore-*")))

    def test_policy(self):
        old = dict(enabled=True, retrieval=True, projectId="web")
        self.assertTrue(p.compatible(old, dict(old, autoLearningRounds=2)))
        self.assertFalse(p.compatible(old, dict(old, projectId="library")))
        self.assertFalse(p.compatible(old, dict(old, retrieval=False)))
        self.assertFalse(p.compatible(dict(old, autoLearningRounds=1), old))

    def test_no_source(self):
        _, result = p.restore(self.vault, "alpha", self.pin, self.root, {})
        self.assertEqual(result["experience"][0]["status"], "NO_SOURCE")
