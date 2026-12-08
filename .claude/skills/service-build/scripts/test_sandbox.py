import hashlib
import io
import json
import subprocess
import tarfile
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import client
import guest
import service_fixture as fx
import ssh_client as direct
import ssh_executor as executor
import ssh_target as target

try:
    import fcntl
except ImportError:
    fcntl = SimpleNamespace(LOCK_EX=2, LOCK_NB=4, flock=lambda *args: None)


def payload(entries):
    return direct.pack([(name, content, False) for name, content in entries])


class DeclaredEvidenceTests(unittest.TestCase):
    def log(self, tmp, text):
        path = Path(tmp) / "run.log"
        path.write_bytes(text.encode("utf-8"))
        return path

    def test_collects_only_declared_lines_from_the_whole_log_and_redacts(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = self.log(tmp, "AI_TEAM_EVIDENCE: jar entry ok\n" + "x" * 200000 + "\n"
                            + "\x1b[32mAI_TEAM_EVIDENCE: url=https://u:secret@host/x\x1b[0m\nplain\n")
            self.assertEqual(["EXEC_EVIDENCE: jar entry ok", "EXEC_EVIDENCE: url=[REDACTED]@host/x"],
                             guest.declared_evidence(path))

    def test_keeps_the_latest_lines_and_reports_how_many_were_omitted(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = self.log(tmp, "".join("AI_TEAM_EVIDENCE: %d\n" % i for i in range(130)))
            lines = guest.declared_evidence(path)
            self.assertEqual("EXEC_EVIDENCE_OMITTED: 10 earlier lines", lines[0])
            self.assertEqual(["EXEC_EVIDENCE: 10", "EXEC_EVIDENCE: 129"], [lines[1], lines[-1]])
            self.assertEqual(121, len(lines))

    def test_no_declared_lines_changes_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual([], guest.declared_evidence(self.log(tmp, "hello\nEXEC_OUTPUT: x\n")))


class TargetModeTests(unittest.TestCase):
    def test_install_config_sandbox_service_is_optional(self):
        self.assertEqual({"mode": "sandbox"}, guest.install_config({"mode": "sandbox"}))
        self.assertEqual({"mode": "sandbox", "service": fx.SERVICE}, guest.install_config(dict(fx.SERVICE, mode="sandbox")))
        self.assertEqual({"mode": "restricted", "service": fx.SERVICE}, guest.install_config(fx.SERVICE))
        for bad in ({}, {"mode": "root"}, {"mode": "restricted"}, [], {"mode": "sandbox", "root": "/opt/x"}):
            with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, "SERVICE_CONFIG_REQUIRED"):
                guest.install_config(bad)

    def test_exec_payload_structure_is_validated(self):
        self.assertEqual(2, len(guest.validate_exec_archive(payload([("run.sh", b"true"), ("source/a.txt", b"x")])).getmembers()))
        for entries in ([("source/a.txt", b"x")], [("run.sh", b"true"), ("other/a", b"x")],
                        [("run.sh", b"true"), ("source/../../etc/passwd", b"x")],
                        [("run.sh", b"true"), ("source/.env", b"x")], [("run.sh", b"true"), ("source/.git/config", b"x")]):
            with self.subTest(entries=entries), self.assertRaises(ValueError):
                guest.validate_exec_archive(payload(entries))


class GuestExecTests(unittest.TestCase):
    def run_exec(self, tmp, code, lines, socket=None):
        def script(argv, cwd, env, stdin, stdout, stderr, timeout):
            self.assertEqual("bash", argv[0])
            self.assertTrue(str(cwd).endswith("source"))
            self.assertTrue(env["AI_TEAM_SANDBOX_HOME"].endswith("example-dev/home"))
            self.env = env
            stdout.write(("\n".join(lines) + "\n").encode())
            return SimpleNamespace(returncode=code)
        archive = Path(tmp) / "payload.tar"
        archive.write_bytes(payload([("run.sh", b"echo hi"), ("source/app/a.txt", b"x")]))
        with patch.object(guest, "SANDBOX_BASE", Path(tmp) / "sandbox"), patch.object(guest, "ROOT", None), \
                patch.object(guest, "rootless_socket", return_value=socket), \
                patch.object(guest.subprocess, "run", side_effect=script), patch("builtins.print") as output:
            try:
                guest.sandbox_exec(archive, "example-dev")
            finally:
                printed = self.printed = [call.args[0] for call in output.call_args_list]
        return printed

    def test_success_reports_redacted_tail_and_pass_marker(self):
        with tempfile.TemporaryDirectory() as tmp:
            printed = self.run_exec(tmp, 0, ["installed docker", "password=hunter2-secret"])
            self.assertIn("EXEC_OUTPUT: installed docker", printed)
            self.assertNotIn("hunter2-secret", " ".join(printed))
            self.assertTrue(printed[-1].startswith("EXEC_PASS: exit=0"))
            run = next((Path(tmp) / "sandbox/example-dev/runs").iterdir())
            self.assertEqual(b"x", (run / "source/app/a.txt").read_bytes())

    def test_scripts_use_rootless_docker_once_prepared(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.run_exec(tmp, 0, ["ok"], socket="/run/user/1001/docker.sock")
            self.assertEqual("unix:///run/user/1001/docker.sock", self.env["DOCKER_HOST"])
        with tempfile.TemporaryDirectory() as tmp:
            self.run_exec(tmp, 0, ["ok"])
            self.assertNotIn("DOCKER_HOST", self.env)

    def test_prepare_rootless_stops_rootful_before_setup_and_counts_old_containers(self):
        calls = []
        def fake_run(argv, **kwargs):
            calls.append(argv)
        def fake_subprocess(argv, **kwargs):
            if argv[:1] == ["id"]:
                return SimpleNamespace(returncode=1)
            if argv[:2] == ["systemctl", "is-active"]:
                return SimpleNamespace(returncode=0)
            return SimpleNamespace(returncode=0, stdout="aaa\nbbb\n")
        user = SimpleNamespace(pw_uid=1001, pw_dir="/home/aiteam-docker")
        with tempfile.TemporaryDirectory() as tmp, patch.object(guest, "run", side_effect=fake_run), \
                patch.object(guest.subprocess, "run", side_effect=fake_subprocess), \
                patch.object(guest, "ROOTLESS_APPARMOR", Path(tmp) / "apparmor/usr.bin.rootlesskit"), \
                patch.object(guest, "ROOTLESS_SYSCTL", Path(tmp) / "rootless.conf"), \
                patch.object(guest, "rootless_socket", return_value=None), patch.object(guest.time, "sleep"), \
                patch.dict("sys.modules", pwd=SimpleNamespace(getpwnam=lambda name: user)):
            (Path(tmp) / "apparmor").mkdir()
            self.assertEqual(2, guest.prepare_rootless())
            self.assertIn("userns", (Path(tmp) / "apparmor/usr.bin.rootlesskit").read_text())
            self.assertIn("ip_unprivileged_port_start=0", (Path(tmp) / "rootless.conf").read_text())
        names = [" ".join(c) for c in calls]
        disable = names.index("systemctl disable --now docker.service docker.socket containerd.service")
        setup = next(i for i, c in enumerate(names) if "dockerd-rootless-setuptool.sh" in c)
        self.assertLess(disable, setup)
        self.assertIn("useradd --create-home --shell /usr/sbin/nologin aiteam-docker", names)
        self.assertEqual("docker --host unix:///run/user/1001/docker.sock info", names[-1])

    def test_failure_is_reported_and_raises(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(ValueError, "sandbox script failed"):
                self.run_exec(tmp, 3, ["apt failed"])

    def test_old_runs_are_pruned(self):
        with tempfile.TemporaryDirectory() as tmp:
            runs = Path(tmp) / "sandbox/example-dev/runs"
            for index in range(8):
                (runs / ("old%d" % index)).mkdir(parents=True)
            self.run_exec(tmp, 0, ["ok"])
            self.assertEqual(5, len(list(runs.iterdir())))


class TargetEntryTests(unittest.TestCase):
    def context(self, tmp, mode=None):
        base = Path(tmp)
        state, lib = base / "state", base / "lib"
        state.mkdir(); lib.mkdir()
        config = base / "target.json"
        data = {"target": "sit", "service": fx.SERVICE}
        if mode:
            data["mode"] = mode
        config.write_text(json.dumps(data))
        return state, lib, config

    def submit(self, tmp, action, data, mode=None, worker_output="", returncode=0):
        state, lib, config = self.context(tmp, mode)
        digest = hashlib.sha256(data).hexdigest()
        def completed(argv, stdout, **kwargs):
            stdout.write(worker_output)
            return SimpleNamespace(returncode=returncode)
        with patch.dict("sys.modules", fcntl=fcntl), patch.object(target, "STATE", state), patch.object(target, "CONFIG", config), \
                patch.object(target, "LIB", lib), patch.object(target, "ENTRY", lib / "entry"), \
                patch.object(target.os, "geteuid", return_value=0, create=True), \
                patch.object(target.sys, "stdin", SimpleNamespace(buffer=io.BytesIO(data))), \
                patch.object(target, "spawn_worker", side_effect=lambda text, job: target.worker(text)), \
                patch.object(target.subprocess, "run", side_effect=completed):
            result = target.execute("ai-team-service sit " + action + " " + "a" * 32 + " " + digest)
            if result["exit_code"] == 75 and action == "exec":
                result = target.execute("ai-team-service sit result " + "a" * 32)
        return result, lib

    def test_restricted_target_rejects_exec_and_upgrade(self):
        for action in ("exec", "upgrade"):
            with self.subTest(action=action), tempfile.TemporaryDirectory() as tmp:
                data = payload([("run.sh", b"true")]) if action == "exec" else payload([("ssh_target.py", b"x=1"), ("guest.py", b"y=2")])
                result, _ = self.submit(tmp, action, data)
                self.assertEqual(1, result["exit_code"])
                self.assertTrue(result["evidence"][0].startswith("SANDBOX_NOT_ENABLED"))

    def test_sandbox_exec_runs_through_worker_with_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            result, _ = self.submit(tmp, "exec", payload([("run.sh", b"true")]), "sandbox",
                                    "noise\nEXEC_OUTPUT: hello\nEXEC_PASS: exit=0; run=x\n")
            self.assertEqual(0, result["exit_code"])
            self.assertEqual(["EXEC_OUTPUT: hello", "EXEC_PASS: exit=0; run=x"], result["evidence"])

    def test_declared_evidence_survives_long_output_and_is_kept_apart_from_tail(self):
        # #1073：前段證據被長輸出擠出最後 30 行，審查讀不到。
        early = "EXEC_EVIDENCE: JAR entry=com.example.Order exit=0"
        noise = "".join("EXEC_OUTPUT: line %d\n" % i for i in range(200))
        with tempfile.TemporaryDirectory() as tmp:
            result, _ = self.submit(tmp, "exec", payload([("run.sh", b"true")]), "sandbox",
                                    early + "\n" + noise + "EXEC_PASS: exit=0; run=x\n")
            self.assertEqual(0, result["exit_code"])
            self.assertEqual(early, result["evidence"][0])
            self.assertEqual("EXEC_PASS: exit=0; run=x", result["evidence"][-1])
            self.assertEqual(41, len(result["evidence"]))

    def test_declared_evidence_is_trimmed_to_fit_the_reply_budget(self):
        declared = "".join("EXEC_EVIDENCE: 案例%03d %s\n" % (i, "結" * 280) for i in range(120))
        with tempfile.TemporaryDirectory() as tmp:
            result, _ = self.submit(tmp, "exec", payload([("run.sh", b"true")]), "sandbox",
                                    declared + "EXEC_OUTPUT: tail\nEXEC_PASS: exit=0; run=x\n")
            self.assertLessEqual(len(json.dumps(result)), target.REPLY_BUDGET)
            self.assertTrue(result["evidence"][0].startswith("EXEC_EVIDENCE_OMITTED: "))
            self.assertIn("案例119", result["evidence"][-3])
            self.assertEqual(["EXEC_OUTPUT: tail", "EXEC_PASS: exit=0; run=x"], result["evidence"][-2:])

    def test_failed_exec_keeps_declared_evidence_after_the_failure_line(self):
        with tempfile.TemporaryDirectory() as tmp:
            result, _ = self.submit(tmp, "exec", payload([("run.sh", b"false")]), "sandbox",
                                    "EXEC_EVIDENCE: case=a exit=16\nEXEC_FAILED: exit=1\n", returncode=1)
            self.assertTrue(result["evidence"][0].startswith("Target operation failed"))
            self.assertEqual("EXEC_EVIDENCE: case=a exit=16", result["evidence"][1])

    def test_sandbox_exec_failure_keeps_output_for_diagnosis(self):
        with tempfile.TemporaryDirectory() as tmp:
            result, _ = self.submit(tmp, "exec", payload([("run.sh", b"false")]), "sandbox",
                                    "EXEC_OUTPUT: E: Unable to locate package\nEXEC_FAILED: exit=100\n", returncode=1)
            self.assertEqual(1, result["exit_code"])
            self.assertIn("EXEC_OUTPUT: E: Unable to locate package", result["evidence"])
            self.assertIn("EXEC_FAILED: exit=100", result["evidence"])

    def test_upgrade_replaces_then_reports_unchanged(self):
        with tempfile.TemporaryDirectory() as tmp:
            data = payload([("ssh_target.py", b"VERSION = 2\n"), ("guest.py", b"VERSION = 2\n")])
            result, lib = self.submit(tmp, "upgrade", data, "sandbox")
            self.assertEqual("UPGRADE_PASS", result["evidence"][0].split(":")[0])
            self.assertEqual(b"VERSION = 2\n", (lib / "entry").read_bytes())
            self.assertEqual(b"VERSION = 2\n", (lib / "guest.py").read_bytes())

    def test_upgrade_is_unchanged_deferred_or_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            state, lib, config = self.context(tmp, "sandbox")
            same = payload([("ssh_target.py", b"A = 1\n"), ("guest.py", b"B = 1\n")])
            (lib / "entry").write_bytes(b"A = 1\n"); (lib / "guest.py").write_bytes(b"B = 1\n")
            c = json.loads(config.read_text())
            with patch.object(target, "STATE", state), patch.object(target, "LIB", lib), patch.object(target, "ENTRY", lib / "entry"), \
                    patch.object(target, "unit_status", return_value={"LoadState": "loaded", "ActiveState": "active"}):
                result = target.upgrade_entry("a" * 32, hashlib.sha256(same).hexdigest(), same, c)
                self.assertTrue(result["evidence"][0].startswith("UPGRADE_UNCHANGED"))
                newer = payload([("ssh_target.py", b"A = 2\n"), ("guest.py", b"B = 2\n")])
                (state / ("b" * 32 + ".running")).write_text("start")
                result = target.upgrade_entry("a" * 32, hashlib.sha256(newer).hexdigest(), newer, c)
                self.assertEqual(75, result["exit_code"]); self.assertEqual(b"A = 1\n", (lib / "entry").read_bytes())
                (state / ("b" * 32 + ".running")).unlink()
                broken = payload([("ssh_target.py", b"def broken(:\n"), ("guest.py", b"B = 2\n")])
                with self.assertRaises(SyntaxError):
                    target.upgrade_entry("a" * 32, hashlib.sha256(broken).hexdigest(), broken, c)
                self.assertEqual(b"A = 1\n", (lib / "entry").read_bytes())
                extra = payload([("ssh_target.py", b"A = 2\n"), ("guest.py", b"B = 2\n"), ("evil.py", b"x")])
                self.assertEqual(1, target.upgrade_entry("a" * 32, hashlib.sha256(extra).hexdigest(), extra, c)["exit_code"])
                crlf = payload([("ssh_target.py", b"#!/usr/bin/python3\r\nA = 2\r\n"), ("guest.py", b"B = 2\n")])
                result = target.upgrade_entry("a" * 32, hashlib.sha256(crlf).hexdigest(), crlf, c)
                self.assertEqual(1, result["exit_code"]); self.assertIn("CR line endings", result["evidence"][0])
                self.assertEqual(b"A = 1\n", (lib / "entry").read_bytes())

    def test_client_never_sends_crlf_entry(self):
        with tempfile.TemporaryDirectory() as tmp:
            here = Path(tmp)
            (here / "ssh_target.py").write_bytes(b"#!/usr/bin/python3\r\nA = 1\r\n"); (here / "guest.py").write_bytes(b"B = 1\n")
            with patch.object(executor.ssh_client.subprocess, "run") as run:
                with self.assertRaisesRegex(ValueError, "ENTRY_CRLF"):
                    executor.ssh_client.upgrade_entry({"target": "sit"}, here)
                run.assert_not_called()


class AgentSideTests(unittest.TestCase):
    def test_exec_payload_is_deterministic_and_skips_secrets(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = fx.workspace(tmp)
            for name, content in (("app-service/a.txt", "a"), ("deploy/sit/.env.sit", "SECRET"),
                                  ("deploy/sit/sandbox/start.sh", "echo start")):
                (root / name).parent.mkdir(parents=True, exist_ok=True)
                (root / name).write_text(content)
            listing = b"app-service/a.txt\0deploy/sit/.env.sit\0deploy/sit/sandbox/start.sh\0deploy/sql/deleted.sql\0"
            c = {"source_paths": fx.SOURCE_PATHS}
            with patch.object(direct.subprocess, "check_output", return_value=listing):
                first = direct.exec_payload(root, c, "deploy/sit/sandbox/start.sh")
                second = direct.exec_payload(root, c, "deploy/sit/sandbox/start.sh")
            self.assertEqual(hashlib.sha256(first).hexdigest(), hashlib.sha256(second).hexdigest())
            with tarfile.open(fileobj=io.BytesIO(first)) as archive:
                names = archive.getnames()
                self.assertEqual(b"echo start", archive.extractfile("run.sh").read())
            self.assertEqual(["run.sh", "source/app-service/a.txt", "source/deploy/sit/sandbox/start.sh"], names)
            guest.validate_exec_archive(first).close()

    def test_source_paths_file_only_narrows_what_is_sent(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = fx.workspace(tmp)
            (root / "deploy/sit/sandbox").mkdir(parents=True)
            (root / "deploy/sit/sandbox/start.sh").write_text("echo start")
            script = "deploy/sit/sandbox/start.sh"
            self.assertEqual(["."], direct.payload_paths(root, {"source_paths": ["."]}, script))
            (root / "deploy/sit/sandbox/source-paths").write_text("# backend only\napp-service\n\n")
            self.assertEqual(["app-service", "deploy/sit/sandbox"], direct.payload_paths(root, {"source_paths": ["."]}, script))
            self.assertEqual(["app-service", "deploy/sit/sandbox"],
                             direct.payload_paths(root, {"source_paths": ["app-service", "deploy/sit"]}, script))
            with patch.object(direct.subprocess, "check_output", return_value=b"") as listing:
                direct.exec_payload(root, {"source_paths": ["."]}, script)
            self.assertEqual(["app-service", "deploy/sit/sandbox"], listing.call_args.args[0][-2:])
            for bad, kind in (("docs\n", "SOURCE_PATHS_OUTSIDE"), ("../etc\n", "SOURCE_PATHS_INVALID"),
                              (".git\n", "SOURCE_PATHS_INVALID"), ("\n", "SOURCE_PATHS_INVALID")):
                (root / "deploy/sit/sandbox/source-paths").write_text(bad)
                with self.subTest(bad=bad), self.assertRaisesRegex(direct.SourcePreflightError, kind):
                    direct.payload_paths(root, {"source_paths": ["app-service", "deploy/sit"]}, script)

    def test_exec_script_path_is_validated(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = fx.workspace(tmp)
            (root / ".hidden").mkdir(); (root / ".hidden/run.sh").write_text("x")
            for bad in ("../outside.sh", ".hidden/run.sh", "missing.sh", "/etc/passwd"):
                with self.subTest(bad=bad), self.assertRaises(ValueError):
                    client.sandbox_script(root, bad)

    def test_different_exec_script_waits_for_pending_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = fx.workspace(tmp)
            queue = fx.queue(root)
            for name in ("deploy/sit/a.sh", "deploy/sit/b.sh"):
                (root / name).write_text("true")
            request = dict(id="a" * 32, action="exec", task="123", created=1, script="deploy/sit/a.sh")
            (queue / "request.json").write_text(json.dumps(request))
            with patch.object(client, "workspace", return_value=root), patch("builtins.print") as output:
                self.assertEqual(0, client.submit("exec", timeout=0, script="deploy/sit/b.sh"))
            shown = json.loads(output.call_args[0][0])
            self.assertEqual(("OPERATION_PENDING", "deploy/sit/a.sh"), (shown["status"], shown["script"]))
            self.assertEqual(request, json.loads((queue / "request.json").read_text()))
            self.assertEqual("handback", shown["next"])  # created long ago: the per-job wait is used up

    def test_same_job_may_wait_again_only_within_job_window(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = fx.workspace(tmp)
            queue = fx.queue(root)
            (root / "deploy/sit/a.sh").write_text("true")
            (queue / ("a" * 32 + ".accepted")).touch()
            for age, expected in ((10, "call_again"), (client.WAIT_PER_JOB + 1, "handback")):
                request = dict(id="a" * 32, action="exec", task="123", created=int(time.time()) - age,
                               script="deploy/sit/a.sh")
                (queue / "request.json").write_text(json.dumps(request))
                started = time.monotonic()
                with self.subTest(age=age), patch.object(client, "workspace", return_value=root), \
                        patch("builtins.print") as output:
                    self.assertEqual(0, client.submit("exec", timeout=0, script="deploy/sit/a.sh"))
                    shown = json.loads(output.call_args[0][0])
                    self.assertEqual(("a" * 32, expected), (shown["id"], shown["next"]))
                self.assertLess(time.monotonic() - started, 5)
                self.assertTrue((queue / "request.json").exists())

    def test_wait_never_exceeds_job_window(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = fx.workspace(tmp)
            queue = fx.queue(root)
            (root / "deploy/sit/a.sh").write_text("true")
            (queue / ("a" * 32 + ".accepted")).touch()
            request = dict(id="a" * 32, action="exec", task="123", created=int(time.time()) - client.WAIT_PER_JOB,
                           script="deploy/sit/a.sh")
            (queue / "request.json").write_text(json.dumps(request))
            started = time.monotonic()
            with patch.object(client, "workspace", return_value=root), patch("builtins.print") as output:
                self.assertEqual(0, client.submit("exec", script="deploy/sit/a.sh"))
            self.assertLess(time.monotonic() - started, 5)
            self.assertEqual("handback", json.loads(output.call_args[0][0])["next"])

    def test_new_exec_request_records_script(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = fx.workspace(tmp)
            (root / "deploy/sit").mkdir(parents=True, exist_ok=True)
            (root / "deploy/sit/start.sh").write_text("true")
            with patch.object(client, "workspace", return_value=root), patch.object(client, "source_head", return_value="head"), \
                    patch.object(client, "authorized", return_value=True), patch("builtins.print"):
                client.submit("exec", timeout=0, script="deploy/sit/start.sh")
            saved = json.loads((root / fx.QUEUE / "request.json").read_text())
            self.assertEqual(("exec", "deploy/sit/start.sh"), (saved["action"], saved["script"]))
            with self.assertRaises(ValueError):
                client.submit("exec", timeout=0)


class ExecutorIntakeTests(unittest.TestCase):
    def intake(self, request):
        with tempfile.TemporaryDirectory() as tmp:
            root = fx.workspace(tmp)
            home = root.parent.parent
            (fx.queue(root) / "request.json").write_text(json.dumps(request))
            with patch.object(executor.ssh_client, "config", return_value={"target": "sit"}), \
                    patch.object(executor.client, "source_head", return_value="head"), \
                    patch.object(executor.ssh_client, "execute_job", return_value=None):
                executor.poll(home, None)
            job_file = home / "operation-jobs" / "123" / (request["id"] + ".json")
            accepted = (root / fx.QUEUE / (request["id"] + ".accepted")).exists()
            return (json.loads(job_file.read_text()) if job_file.exists() else None), accepted

    def test_new_request_is_accepted_into_a_journal(self):
        job, accepted = self.intake(dict(id="a" * 32, action="health", task="123", created=int(time.time())))
        self.assertEqual(("health", "service"), (job["action"], job["node"]))
        self.assertTrue(accepted)

    def test_exec_request_keeps_script_and_rejects_bad_path(self):
        job, _ = self.intake(dict(id="a" * 32, action="exec", task="123", created=1, script="deploy/sit/start.sh"))
        self.assertEqual("deploy/sit/start.sh", job["script"])
        job, accepted = self.intake(dict(id="b" * 32, action="exec", task="123", created=1, script="../escape.sh"))
        self.assertIsNone(job); self.assertFalse(accepted)

    def test_entry_upgrade_only_for_sandbox_and_at_most_every_ten_minutes(self):
        state = {}
        with patch.object(executor.ssh_client, "config", return_value={"target": "sit"}), \
                patch.object(executor.ssh_client, "upgrade_entry") as upgrade:
            executor.maybe_upgrade(None, state)
            upgrade.assert_not_called()
        state = {}
        with patch.object(executor.ssh_client, "config", return_value={"target": "sit", "mode": "sandbox"}), \
                patch.object(executor.ssh_client, "upgrade_entry", return_value=dict(evidence=["UPGRADE_UNCHANGED: ok"])) as upgrade, \
                patch("builtins.print"):
            executor.maybe_upgrade(None, state)
            executor.maybe_upgrade(None, state)
            upgrade.assert_called_once()


class DeadWorkerTests(unittest.TestCase):
    """A unit killed without a receipt (e.g. OOM) must become a definite failure, not an endless wait."""
    def context(self, tmp):
        state, lib, config = TargetEntryTests().context(tmp, "sandbox")
        job = "a" * 32
        text = "ai-team-service sit exec " + job + " " + "b" * 64
        (state / (job + ".request")).write_text(text)
        (state / (job + ".running")).write_text("exec")
        log = Path(tmp) / "sandbox/sit/runs" / job / "run.log"
        log.parent.mkdir(parents=True)
        log.write_text("BUILD started\nGradle daemon killed\n")
        return state, lib, config, job

    def query(self, tmp, unit):
        state, lib, config, job = self.context(tmp)
        with patch.dict("sys.modules", fcntl=fcntl), patch.object(target, "STATE", state), patch.object(target, "CONFIG", config), \
                patch.object(target, "LIB", lib), patch.object(target.os, "geteuid", return_value=0, create=True), \
                patch.object(guest, "SANDBOX_BASE", Path(tmp) / "sandbox"), patch.object(target, "unit_status", return_value=unit):
            return target.execute("ai-team-service sit result " + job), state, job

    def test_stopped_unit_without_receipt_reports_failure_with_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            result, state, job = self.query(tmp, {"LoadState": "loaded", "ActiveState": "failed", "Result": "oom-kill"})
            self.assertEqual((1, "FAILED", "WORKER_DIED"), (result["exit_code"], result["state"], result["error_kind"]))
            self.assertIn("systemd result=oom-kill", result["evidence"][0])
            self.assertIn("EXEC_OUTPUT: Gradle daemon killed", result["evidence"])
            self.assertEqual(("exec", "b" * 64), (result["action"], result["source_sha256"]))
            self.assertFalse((state / (job + ".running")).exists())
            self.assertEqual(result, json.loads((state / (job + ".json")).read_text()))
            direct.validate_receipt(result, {"target": "sit"}, "exec", job, "b" * 64)

    def test_running_or_unknown_unit_is_never_declared_dead(self):
        for unit in ({"LoadState": "loaded", "ActiveState": "active"}, None, {"LoadState": "not-found"}):
            with self.subTest(unit=unit), tempfile.TemporaryDirectory() as tmp:
                result, state, job = self.query(tmp, unit)
                self.assertEqual(75, result["exit_code"])
                self.assertTrue((state / (job + ".running")).exists())

    def test_stale_marker_does_not_block_entry_upgrade(self):
        with tempfile.TemporaryDirectory() as tmp:
            state, lib, config, job = self.context(tmp)
            newer = payload([("ssh_target.py", b"A = 2\n"), ("guest.py", b"B = 2\n")])
            with patch.object(target, "STATE", state), patch.object(target, "LIB", lib), patch.object(target, "ENTRY", lib / "entry"):
                with patch.object(target, "unit_status", return_value={"LoadState": "loaded", "ActiveState": "failed"}):
                    result = target.upgrade_entry("c" * 32, hashlib.sha256(newer).hexdigest(), newer, json.loads(config.read_text()))
                    self.assertTrue(result["evidence"][0].startswith("UPGRADE_PASS"))
                (lib / "entry").write_bytes(b"old")
                with patch.object(target, "unit_status", return_value={"LoadState": "loaded", "ActiveState": "active"}):
                    result = target.upgrade_entry("c" * 32, hashlib.sha256(newer).hexdigest(), newer, json.loads(config.read_text()))
                    self.assertEqual(75, result["exit_code"])


class OomHintTests(unittest.TestCase):
    def test_killed_script_explains_memory(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = GuestExecTests()
            with self.assertRaises(ValueError):
                runner.run_exec(tmp, 137, ["Starting Gradle"])
            hint = [x for x in runner.printed if "likely out of memory" in x]
            self.assertEqual(1, len(hint))
            self.assertTrue(runner.printed[-1].startswith("EXEC_FAILED: exit=137"))


PNG = b"\x89PNG\r\n\x1a\n" + b"image"
WEBM = b"\x1a\x45\xdf\xa3" + b"video"


class ArtifactTests(unittest.TestCase):
    """Screenshots and recordings of a sandbox E2E run travel back to people, never into verdicts."""

    def test_runner_gets_an_artifact_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            runner = GuestExecTests()
            runner.run_exec(tmp, 0, ["ok"])
            artifacts = Path(runner.env["AI_TEAM_E2E_ARTIFACTS"])
            self.assertEqual("artifacts", artifacts.name)
            self.assertTrue(artifacts.is_dir())

    def test_manifest_keeps_only_checked_regular_media(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "artifacts"
            (root / "list-chromium").mkdir(parents=True)
            (root / "list-chromium/test-finished-1.png").write_bytes(PNG)
            (root / "list-chromium/video.webm").write_bytes(WEBM)
            (root / "fake.png").write_bytes(b"not a png")
            (root / ".hidden.png").write_bytes(PNG)
            (root / "notes.txt").write_bytes(b"x")
            (root / "empty.webm").write_bytes(b"")
            outside = Path(tmp) / "secret.png"
            outside.write_bytes(PNG)
            (root / "linked.png").symlink_to(outside)
            (root / "linked-dir").symlink_to(Path(tmp))
            manifest = guest.artifact_manifest(root)
            self.assertEqual(["list-chromium/test-finished-1.png", "list-chromium/video.webm"], [x["name"] for x in manifest])
            self.assertEqual(hashlib.sha256(WEBM).hexdigest(), manifest[1]["sha256"])
            self.assertEqual(WEBM, guest.read_artifact(root, manifest, manifest[1]["sha256"]))
            with self.assertRaises(ValueError):
                guest.read_artifact(root, manifest, hashlib.sha256(PNG + b"x").hexdigest())
            (root / "list-chromium/video.webm").write_bytes(WEBM + b"changed")
            with self.assertRaises(ValueError):
                guest.read_artifact(root, manifest, manifest[1]["sha256"])

    def test_manifest_limits_count_and_size(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for i in range(12):
                (root / ("shot-%02d.png" % i)).write_bytes(PNG)
            with patch.dict(guest.ARTIFACT_LIMITS, {".webm": (10, 8, 200)}):
                (root / "big.webm").write_bytes(WEBM + b"0123456789")
                manifest = guest.artifact_manifest(root)
            self.assertEqual(10, len(manifest))
            self.assertTrue(all(x["name"].endswith(".png") for x in manifest))

    def test_target_lists_artifacts_and_serves_only_manifest_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp) / "sandbox"
            artifacts = base / "sit/runs" / ("a" * 32) / "artifacts/list-chromium"
            artifacts.mkdir(parents=True)
            (artifacts / "video.webm").write_bytes(WEBM)
            (artifacts.parent / "other.bin").write_bytes(b"x")
            entry = TargetEntryTests()
            with patch.object(guest, "SANDBOX_BASE", base):
                result, _ = entry.submit(tmp, "exec", payload([("run.sh", b"true")]), "sandbox", "EXEC_PASS: exit=0; run=x\n")
                self.assertEqual([dict(name="list-chromium/video.webm", size=len(WEBM), sha256=hashlib.sha256(WEBM).hexdigest())],
                                 result["artifacts"])
                state, lib, config = Path(tmp) / "state", Path(tmp) / "lib", Path(tmp) / "target.json"
                with patch.dict("sys.modules", fcntl=fcntl), patch.object(target, "STATE", state), \
                        patch.object(target, "CONFIG", config), patch.object(target, "LIB", lib), \
                        patch.object(target.os, "geteuid", return_value=0, create=True):
                    served = target.execute("ai-team-service sit artifact " + "a" * 32 + " " + hashlib.sha256(WEBM).hexdigest())
                    self.assertEqual(WEBM, served)
                    for job, digest in (("a" * 32, hashlib.sha256(b"x").hexdigest()),
                                        ("b" * 32, hashlib.sha256(WEBM).hexdigest())):
                        with self.assertRaises((ValueError, OSError)):
                            target.execute("ai-team-service sit artifact " + job + " " + digest)
                    with self.assertRaises(ValueError):
                        target.request("ai-team-service sit artifact " + "a" * 32, "sit")

    def test_restricted_target_serves_no_artifacts(self):
        with tempfile.TemporaryDirectory() as tmp:
            state, lib, config = TargetEntryTests().context(tmp)
            (state / ("a" * 32 + ".json")).write_text(json.dumps(dict(action="exec", target="sit", exit_code=0, artifacts=[])))
            with patch.dict("sys.modules", fcntl=fcntl), patch.object(target, "STATE", state), \
                    patch.object(target, "CONFIG", config), patch.object(target, "LIB", lib), \
                    patch.object(target.os, "geteuid", return_value=0, create=True):
                with self.assertRaises(ValueError):
                    target.execute("ai-team-service sit artifact " + "a" * 32 + " " + "c" * 64)

    def test_client_rejects_unsafe_manifests(self):
        good = dict(name="t/video.webm", size=5, sha256="c" * 64)
        self.assertEqual([good], direct.artifact_manifest(dict(artifacts=[good])))
        for bad in (dict(good, name="../x.webm"), dict(good, name="/x.webm"), dict(good, name="t/.x.webm"),
                    dict(good, name="x.txt"), dict(good, size=0), dict(good, size=60 * 1024 * 1024), dict(good, sha256="zz")):
            with self.subTest(bad=bad):
                self.assertEqual([], direct.artifact_manifest(dict(artifacts=[good, bad])))
        self.assertEqual([], direct.artifact_manifest(dict(artifacts=[good, dict(good, name="u/video.webm")])))

    def test_executor_fetches_verified_files_once_for_sandbox_qa_jobs(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            (home / "operation-jobs/42").mkdir(parents=True)
            files = {hashlib.sha256(PNG).hexdigest(): PNG, hashlib.sha256(WEBM).hexdigest(): WEBM}
            manifest = [dict(name="t/test-finished-1.png", size=len(PNG), sha256=hashlib.sha256(PNG).hexdigest()),
                        dict(name="t/video.webm", size=len(WEBM), sha256=hashlib.sha256(WEBM).hexdigest())]
            job = dict(id="a" * 32, task="42", action="exec", state="SUCCEEDED", verified=True, deployment_generation="g",
                       result=dict(exit_code=0, evidence=["EXEC_PASS: exit=0"], artifacts=manifest))
            calls = []
            def ssh(argv, **kwargs):
                calls.append(argv[-1])
                digest = argv[-1].split()[-1]
                return SimpleNamespace(returncode=0, stdout=files.get(digest, b"tampered"), stderr=b"")
            c = dict(target="sit", known_hosts_file="k", identity_file="i", port=22, destination="u@h")
            with patch.object(direct.subprocess, "run", side_effect=ssh):
                executor.collect_artifacts(home, c, job)
                executor.collect_artifacts(home, c, job)
                self.assertEqual("DONE", job["artifacts"]["state"])
                self.assertEqual(2, len(calls))
                self.assertTrue(calls[0].startswith("ai-team-service sit artifact " + "a" * 32 + " "))
                self.assertEqual(WEBM, (home / "operation-artifacts/42" / ("a" * 32) / "t/video.webm").read_bytes())
                files[hashlib.sha256(WEBM).hexdigest()] = b"tampered"
                retry = dict(job, id="b" * 32, artifacts=None)
                for _ in range(5):
                    executor.collect_artifacts(home, c, retry)
                self.assertEqual("FAILED", retry["artifacts"]["state"])
                self.assertEqual(3, retry["artifacts"]["attempts"])
                self.assertFalse((home / "operation-artifacts/42" / ("b" * 32) / "t/video.webm").exists())
                plain = dict(job, id="c" * 32, deployment_generation=None, artifacts=None)
                executor.collect_artifacts(home, c, plain)
                self.assertIsNone(plain["artifacts"])
                self.assertEqual("SUCCEEDED", retry["state"])


if __name__ == "__main__":
    unittest.main()
