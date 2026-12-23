import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from dependency_pool import Pool, digest, encode, inventory, runner_digest


class PoolTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.pool = Pool(self.root / "pool", create=True)
        self.src = self.root / "reviewed"
        self.src.mkdir()
        (self.src / "bin").mkdir()
        self.node = self.src / "bin/node"
        self.node.write_bytes(b"binary")
        self.node.chmod(0o755)
        (self.src / "empty").touch()
        self.pin = digest(encode(inventory(self.src)))
        self.pool.put(self.src, self.pin)

    def test_two_projects_and_repeated_import(self):
        old = list(self.pool.store.root.iterdir())
        self.pool.put(self.src, self.pin)
        self.assertCountEqual(old, self.pool.store.root.iterdir())
        for name in ("one", "two"):
            self.pool.seed(self.pin, self.root / name)
        first, second = [self.root / n / "bin/node" for n in ("one", "two")]
        self.assertFalse(first.samefile(second))
        self.assertFalse(first.samefile(self.pool.store.root / digest(b"binary")))
        first.write_bytes(b"modified")
        self.assertEqual(second.read_bytes(), b"binary")
        self.assertEqual(runner_digest(inventory(self.root / "two")), runner_digest(inventory(self.src)))
        self.assertTrue(os.access(second, os.X_OK))
        with self.assertRaises(ValueError):
            self.pool.seed(self.pin, self.root / "one")

    def test_reject_links_and_credentials(self):
        for name in ("settings.xml", ".npmrc", "gradle.properties"):
            file = self.src / name
            file.touch()
            with self.assertRaises(ValueError):
                inventory(self.src)
            file.unlink()
        (self.src / "link").symlink_to(self.node)
        with self.assertRaises(ValueError):
            inventory(self.src)
        (self.src / "link").unlink()
        os.link(self.node, self.root / "shared")
        with self.assertRaises(ValueError):
            inventory(self.src)

    def test_bad_source_and_damaged_blob(self):
        self.node.chmod(0o600)
        with self.assertRaises(ValueError):
            self.pool.put(self.src, self.pin)
        (self.pool.store.root / digest(b"binary")).write_bytes(b"changed")
        with self.assertRaises(ValueError):
            self.pool.seed(self.pin, self.root / "out")
        self.assertFalse((self.root / "out").exists())

    def test_managed_job(self):
        cmd = [sys.executable, "-B", Path(__file__).with_name("workdir.py"),
               "--seed", self.pool.store.root, self.pin, "test", "--", "bash", "-ec",
               'cd "$AI_TEAM_EVIDENCE"; cp "$AI_TEAM_SCRATCH/dependencies/bin/node" result; '
               'sha256sum result > SHA256SUMS']
        subprocess.run(cmd, env=dict(os.environ, HOME=str(self.root)), check=True)
        job = next((self.root / ".ai-team-jobs").iterdir())
        self.assertFalse((job / "work").exists())
        self.assertEqual((job / "evidence/result").read_bytes(), b"binary")
