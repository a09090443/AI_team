import fcntl
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import disk_guard as guard


class GuardTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name).resolve()
        self.jobs = self.home / ".ai-team-jobs"
        self.other = self.home / "project"
        self.other.write_text("protected")

    def job(self):
        out = subprocess.check_output([
            sys.executable, "-B", str(Path(guard.__file__).with_name("workdir.py")),
            "--defer-cleanup", "test", "--", "bash", "-ec",
            'echo tmp > "$AI_TEAM_SCRATCH/data"; cd "$AI_TEAM_EVIDENCE"; '
            'echo ok > result; sha256sum result > SHA256SUMS'],
            env=dict(os.environ, HOME=str(self.home)), text=True)
        return Path(out.strip()[4:])

    def sweep(self, apply=True, hours=25):
        with patch.object(guard.time, "time", return_value=guard.time.time() + hours * 3600):
            return guard.sample(self.home, apply)

    def test_reclaim_once(self):
        root = self.job()
        self.assertEqual(self.sweep(False)["eligible"], 1)
        self.assertEqual(self.sweep()["reclaimed"], 1)
        self.assertEqual(self.sweep()["reclaimed"], 0)
        self.assertFalse((root / "work").exists())
        self.assertTrue((root / "evidence/result").exists())
        self.assertEqual(self.other.read_text(), "protected")

    def test_wait_and_pressure(self):
        self.job()
        with patch.object(guard.os, "statvfs", return_value=os.statvfs(self.home)):
            self.assertEqual(self.sweep(hours=0)["waiting"], 1)
        with patch.object(guard.time, "time", return_value=guard.time.time() + 4000):
            self.assertEqual(guard.sample(self.home, False, 1)["eligible"], 1)

    def test_changed_and_corrupt(self):
        (self.job() / "evidence/result").write_text("changed")
        (self.job() / "work/link").symlink_to(self.other)
        (self.job() / "events.jsonl").write_text("broken")
        (self.job() / "work/data").write_text("new")
        self.assertEqual(self.sweep()["blocked"], 4)
        self.assertEqual(self.other.read_text(), "protected")

    def test_busy_and_failed(self):
        root = self.job()
        with (root / "events.jsonl").open() as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertEqual(self.sweep()["busy"], 1)
        with patch.object(guard, "check_references"), (root / "work/data").open():
            self.assertEqual(self.sweep()["blocked"], 1)
        with (root / "events.jsonl").open("a") as log:
            log.write(json.dumps(dict(state="RETAINED")) + "\n")
        self.assertEqual(self.sweep()["retained"], 1)

    def test_history(self):
        self.job()
        cmd = [sys.executable, "-B", guard.__file__]
        env = dict(os.environ, HOME=str(self.home))
        history = self.jobs / "capacity.json"
        subprocess.check_output(cmd, env=env)
        self.assertFalse(history.exists())
        history.write_text(json.dumps([dict(available_after=0)] * 720))
        subprocess.check_output(cmd + ["--apply"], env=env)
        rows = json.loads(history.read_text())
        self.assertEqual(len(rows), 720)
        self.assertEqual(rows[-1]["waiting"], 1)
