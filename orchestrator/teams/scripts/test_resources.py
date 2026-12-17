import hashlib
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from import_artifact import transfer
from share_methods import publish
from probe_resource import check


class Resources(unittest.TestCase):
    def test_probe_distinguishes_empty_from_inconsistent(self):
        from contextlib import chdir
        with TemporaryDirectory() as directory, chdir(directory):
            Path("lock").write_text("locked")
            self.assertEqual(check("lock","deps/marker"),17)
            Path("deps").mkdir()
            Path("deps/other").touch()
            self.assertEqual(check("lock","deps/marker"),18)
            Path("deps/marker").write_text("ok")
            self.assertEqual(check("lock","deps/marker"),0)
            self.assertEqual(check("lock","../marker"),18)

    def test_checked_transfer(self):
        with TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            work = root / "work"
            work.mkdir()
            data = b"approved"
            digest = hashlib.sha256(data).hexdigest()
            (root / "out.txt").write_bytes(data)
            meta = dict(reviewed=True, sensitive=False, destination="doc.txt", kind="text/plain",
                        file="out.txt", sha256=digest, size=len(data))
            receipt = root / "receipt.json"
            with patch("import_artifact.Path.cwd", return_value=work):
                receipt.write_text(json.dumps(meta))
                transfer(receipt, "doc.txt", digest, "text/plain", 10)
                self.assertEqual((work / "doc.txt").read_bytes(), data)
                for key, val in [("sensitive", True), ("reviewed", False), ("size", 5),
                                 ("file", "../out.txt"), ("kind", "other"), ("sha256", "0"*64)]:
                    receipt.write_text(json.dumps(dict(meta, **{key: val})))
                    with self.assertRaises(ValueError):
                        transfer(receipt, "doc.txt", digest, "text/plain", 10)

    def test_only_reviewed_templates_cross_boundary(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            db = root / "experience.db"
            with sqlite3.connect(db) as con:
                con.executescript("""
                    CREATE TABLE experience(id,revision,state,content,created);
                    CREATE TABLE experience_source(experience_id);
                    CREATE TABLE experience_usage(experience_id,revision,decision);
                    INSERT INTO experience VALUES ('local',1,'VERIFIED','private data',unixepoch());
                    INSERT INTO experience_source VALUES ('local');
                """)
            src, dst, methods = [root / name for name in ("src", "dst", "methods")]
            src.write_text(json.dumps(dict(resources=dict(enabled=True,publishedMethods={"local@1":"reuse"}))))
            dst.write_text(json.dumps(dict(resources=dict(enabled=True,acceptedMethods=["reuse"]))))
            methods.write_text(json.dumps(dict(reuse=dict(approved=True,method="check local wrapper"))))
            args = (db, src, dst, methods, root)
            self.assertEqual(publish(*args), 1)
            result = (root / "resource-methods.json").read_text()
            self.assertNotIn("private data", result)
            self.assertIn("check local wrapper", result)
            with sqlite3.connect(db) as con:
                con.execute("INSERT INTO experience_usage VALUES ('local',1,'CONTRADICTED')")
            self.assertEqual(publish(*args), 0)
            self.assertEqual((root / "resource-methods.json").read_text(), "{}")
