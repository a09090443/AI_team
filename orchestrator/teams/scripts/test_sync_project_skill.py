import os
from pathlib import Path
import tempfile
import unittest

from sync_project_skill import git, sync


class SkillSyncTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(temp.name)
        git("init", "-q")
        git("config", "core.autocrlf", "false")
        self.source = Path("custom/source/web-test/SKILL.md")
        self.copy = Path("custom/consumer/web-test/SKILL.md")
        self.source.parent.mkdir(parents=True)
        self.source.write_bytes(b"one")
        self.commit()

    def commit(self):
        git("add", ".")
        git("-c", "user.email=test@example.invalid", "-c", "user.name=test",
            "commit", "-qm", "baseline")
        git("config", "ai-team.base-sha", git("rev-parse", "HEAD").decode().strip())

    def apply(self):
        sync("custom/source", "custom/consumer", "web-test")

    def test_create_update_and_replay(self):
        self.apply()
        self.assertEqual(self.copy.read_bytes(), b"one")
        self.commit()
        self.source.write_bytes(b"two")
        self.apply()
        self.apply()
        self.assertEqual(self.copy.read_bytes(), b"two")

    def test_conflict(self):
        self.apply()
        self.copy.write_bytes(b"other")
        self.assertRaises(ValueError, self.apply)
        self.commit()
        self.assertRaises(ValueError, self.apply)
        self.assertEqual(self.copy.read_bytes(), b"other")

    def test_link_and_paths(self):
        Path("custom/consumer").symlink_to("source", target_is_directory=True)
        self.assertRaises(ValueError, self.apply)
        for path in ("../out", "/tmp/out", "custom/.git", "custom/source/sub"):
            self.assertRaises(ValueError, sync, "custom/source", path, "web-test")
