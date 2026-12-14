import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import recommend_models as advisor


HERE = Path(__file__).resolve().parent
TEAMS = HERE.parents[1] / "orchestrator/teams"


class Recommendations(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.catalog = advisor.load(HERE / "model-catalog.json")
        self.web = advisor.load(TEAMS / "node-web.json")
        found = patch("shutil.which", return_value="/bin/fake")
        found.start()
        self.addCleanup(found.stop)

    def test_offline(self):
        (self.root / "package.json").touch()
        with patch.object(advisor, "probe") as call:
            report = advisor.recommend(self.web, self.catalog, self.root, "cost", 0)
            call.assert_not_called()
        plans = report["roles"]["tester"]["plans"]
        self.assertEqual(["sonnet", "opus", "sonnet"], [plans[p][0]["model"] for p in advisor.POLICIES])
        self.assertEqual(1, len(report["roles"]["coordinator"]["plans"]["cost"]))
        (self.root / "pom.xml").touch()
        report = advisor.recommend(self.web, self.catalog, self.root, "balanced", 0)
        self.assertEqual("opus", report["roles"]["tester"]["plans"]["balanced"][0]["model"])

    def test_runtime_and_budget(self):
        team = advisor.load(TEAMS / "maven-library.json")
        with patch.object(advisor, "probe", return_value=True) as call:
            report = advisor.recommend(team, self.catalog, self.root, "quality", 1)
            self.assertEqual(1, call.call_count)
        self.assertIsNone(report["roles"]["tester"]["selected"])
        self.assertEqual("gpt-5.6-sol", report["roles"]["tester"]["plans"]["quality"][0]["model"])

    def test_missing_profile_and_cli(self):
        self.web["roles"]["new"] = {"runtime": "codex"}
        with patch("shutil.which", return_value=None), patch.object(advisor, "probe") as call:
            report = advisor.recommend(self.web, self.catalog, self.root, "cost", 5)
            call.assert_not_called()
        self.assertEqual("缺角色需求", report["roles"]["new"]["status"])
        self.assertFalse(any(r["selected"] for r in report["roles"].values()))

    def test_fallback_and_overlay(self):
        output = self.root / "new.json"
        argv = ["advisor", str(self.root), str(TEAMS / "node-web.json"), "--verify", "2",
                "--policy", "cost", "--output", str(output)]
        with patch("sys.argv", argv), patch("sys.stdout", io.StringIO()), patch("sys.stderr", io.StringIO()):
            with patch.object(advisor, "probe", return_value=False):
                self.assertEqual(1, advisor.main())
                self.assertFalse(output.exists())
            with patch.object(advisor, "probe", side_effect=[True, False]) as call:
                self.assertEqual(0, advisor.main())
                self.assertEqual(2, call.call_count)
            for role in self.web["roles"].values():
                role["model"] = "opus"
            self.assertEqual(self.web, advisor.load(output))
            with self.assertRaises(SystemExit):
                advisor.main()

    def test_cli_contract(self):
        def fake(cmd, cwd, input, **kwargs):
            answer = (cwd / "challenge.txt").read_text()
            self.assertNotIn(answer.encode(), input)
            if cmd[0] == "codex":
                self.assertIn("read-only", cmd)
                (cwd / "result.json").write_text(json.dumps({"answer": answer}))
            data = {"is_error": False, "structured_output": {"answer": answer}}
            return subprocess.CompletedProcess(cmd, 0, json.dumps(data))
        with patch("subprocess.run", side_effect=fake):
            self.assertTrue(advisor.probe("claude-code", "opus", None))
            self.assertTrue(advisor.probe("codex", "example", "medium"))
        with patch("subprocess.run", return_value=subprocess.CompletedProcess([], 0, b"{}")):
            self.assertFalse(advisor.probe("claude-code", "opus", None))
            self.assertFalse(advisor.probe("codex", "example", None))

    @unittest.skipUnless(os.name == "posix", "Linux 安裝入口")
    def test_install_preview_uses_overlay(self):
        bootstrap = self.root / "deploy/bootstrap"
        bootstrap.mkdir(parents=True)
        for filename in ["recommend_models.py", "model-catalog.json"]:
            shutil.copy(HERE / filename, bootstrap)
        # Stop at the next bootstrap step. Never install during this test.
        (bootstrap / "check-source.sh").write_text("exit 42\n")
        overlay = self.root / "overlay"
        overlay.mkdir()
        shutil.copy(TEAMS / "node-web.json", overlay / "example.json")
        cmd = ["bash", str(HERE / "install-app.sh"), str(self.root), str(self.root / "new"),
               str(overlay), str(self.root), "example.json"]
        result = subprocess.run(cmd, capture_output=True, encoding="utf-8")
        self.assertEqual(42, result.returncode, result.stderr)
        self.assertIn("security_auditor", result.stdout)
        self.assertFalse((self.root / "new").exists())
