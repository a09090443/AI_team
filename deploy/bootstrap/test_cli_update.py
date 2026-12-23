import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from types import SimpleNamespace

from cli_update import Manager, fingerprint


def binary(version):
    return f"#!/bin/sh\necho {version}\n".encode()


class Download(io.BytesIO):
    def geturl(self):
        return "https://example.invalid/agy"


class UpdateTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        env = patch.dict(os.environ, HOME=tmp.name)
        env.start()
        self.addCleanup(env.stop)
        exe = self.home / ".local/bin/agy"
        exe.parent.mkdir(parents=True)
        exe.write_bytes(binary("1.0.0"))
        exe.chmod(0o755)
        self.m = Manager("agy")
        self.args = SimpleNamespace(action="prepare", version="2.0.0",
                                    url="https://example.invalid/agy", drained=True,
                                    sha512=hashlib.sha512(binary("2.0.0")).hexdigest())

    def prepare(self):
        with patch("urllib.request.urlopen", return_value=Download(binary("2.0.0"))) as download:
            self.m.manage(self.args)
            self.m.manage(self.args)
            download.assert_called_once()
        self.slot = next(self.m.root.glob("slot-*"))
        self.args.action = "switch"
        self.args.current = fingerprint(self.m.live)
        self.args.reviewed = fingerprint(self.slot)

    def test_cached_switch_and_rollback(self):
        self.prepare()
        self.m.manage(self.args)
        self.assertEqual(self.m.version(self.m.live), "2.0.0")
        self.args.version = "1.0.0"
        self.args.sha512 = ""
        self.args.current, self.args.reviewed = self.args.reviewed, self.args.current
        self.m.manage(self.args)
        self.assertEqual(self.m.version(self.m.live), "1.0.0")

    def test_automatic_revert(self):
        self.prepare()
        with patch.object(self.m, "version", side_effect=["1.0.0","2.0.0","bad","1.0.0"]):
            with self.assertRaises(ValueError):
                self.m.manage(self.args)
        self.assertEqual(fingerprint(self.m.live), self.args.current)
        self.assertEqual(json.loads(self.m.log.read_text().splitlines()[-1])["action"], "reverted")

    def test_reject_bad_download(self):
        with patch("urllib.request.urlopen", return_value=Download(b"bad")):
            with self.assertRaises(ValueError):
                self.m.manage(self.args)
        self.assertFalse(list(self.m.root.glob("slot-*")))

    def test_no_switch_on_stale_review_or_tampering(self):
        self.prepare()
        self.args.reviewed = "wrong"
        with self.assertRaises(ValueError):
            self.m.manage(self.args)
        self.slot.write_bytes(binary("9.0.0"))
        with self.assertRaises(ValueError):
            self.m.manage(self.args)
        self.assertEqual(fingerprint(self.m.live), self.args.current)

    def test_npm_noop_and_cached(self):
        prefix = self.home / ".local/node"
        def package(base, version):
            pkg = base / "lib/node_modules/@openai/codex"
            pkg.mkdir(parents=True)
            (pkg / "package.json").write_text(json.dumps({"name":"@openai/codex","version":version}))
            exe = pkg / "run"
            exe.write_bytes(binary(version))
            exe.chmod(0o755)
            (base / "bin").mkdir()
            (base / "bin/codex").symlink_to("../lib/node_modules/@openai/codex/run")
        package(prefix, "2.0.0")
        m = Manager("codex")
        import subprocess
        original = subprocess.run
        installs = []
        def npm(cmd, **kw):
            if cmd[0] == "npm":
                installs.append(cmd[-1])
                package(Path(cmd[cmd.index("--prefix")+1]), "3.0.0")
                return
            return original(cmd, **kw)
        with patch("subprocess.run", side_effect=npm):
            m.manage(self.args)
            self.assertFalse(installs)
            self.args.version = "3.0.0"
            m.manage(self.args)
            m.manage(self.args)
            self.assertEqual(installs, ["@openai/codex@3.0.0"])
            self.args.action = "switch"
            self.args.current = fingerprint(m.live)
            self.args.reviewed = fingerprint(next(m.root.glob("slot-*")))
            m.manage(self.args)
            self.assertEqual(m.version(m.live), "3.0.0")
