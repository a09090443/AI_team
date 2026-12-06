"""Tests for the system operation client shipped in the orchestrator JAR (src/main/resources/system-operations)."""
import importlib.util
import io
import json
import os
from contextlib import redirect_stdout
from pathlib import Path
import tempfile
import time
import unittest

SOURCE = Path(__file__).resolve().parents[2] / "src" / "main" / "resources" / "system-operations" / "system-op.py"
spec = importlib.util.spec_from_file_location("system_op", SOURCE)
system_op = importlib.util.module_from_spec(spec)
spec.loader.exec_module(system_op)


class SystemOpClientTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name) / "task-42"
        self.root.mkdir()
        self.queue = self.root / system_op.QUEUE
        self.queue.mkdir()
        (self.queue / "runner-heartbeat").write_text("now")

    def tearDown(self):
        self.tmp.cleanup()

    def call(self, operation, timeout=0):
        out = io.StringIO()
        with redirect_stdout(out):
            code = system_op.run(operation, timeout=timeout, root=self.root, sleep=lambda s: None)
        return code, out.getvalue()

    def test_pending_then_reattaches_to_the_same_request(self):
        code, out = self.call("backend-compile")
        self.assertEqual(code, 0)
        view = json.loads(out.strip().splitlines()[-1])
        self.assertEqual(view["status"], "OPERATION_PENDING")
        self.assertEqual(view["next"], "call_again")
        requests = list(self.queue.glob("*.request.json"))
        self.assertEqual(len(requests), 1)
        code, out = self.call("backend-compile")
        self.assertEqual(json.loads(out.strip().splitlines()[-1])["id"], view["id"])
        self.assertEqual(len(list(self.queue.glob("*.request.json"))), 1)

    def test_result_exit_code_and_output_are_passed_through(self):
        self.call("backend-compile")
        request_id = json.loads((self.queue / "backend-compile.pending.json").read_text())["id"]
        (self.queue / (request_id + ".log")).write_text("BUILD FAILED\n")
        (self.queue / (request_id + ".result.json")).write_text(json.dumps(
            {"status": "FAILED", "id": request_id, "operation": "backend-compile", "exit_code": 1, "receipt": "/r"}))
        code, out = self.call("backend-compile")
        self.assertEqual(code, 1)
        self.assertIn("BUILD FAILED", out)
        self.assertFalse((self.queue / "backend-compile.pending.json").exists())

    def test_mismatched_receipt_is_refused(self):
        self.call("backend-compile")
        request_id = json.loads((self.queue / "backend-compile.pending.json").read_text())["id"]
        (self.queue / (request_id + ".result.json")).write_text(json.dumps(
            {"id": request_id, "operation": "other", "exit_code": 0}))
        with self.assertRaises(ValueError):
            self.call("backend-compile")

    def test_runner_offline_is_reported(self):
        os.utime(self.queue / "runner-heartbeat", (time.time() - 120, time.time() - 120))
        code, out = self.call("backend-compile")
        self.assertEqual(code, 75)
        self.assertIn("SYSTEM_OPERATION_RUNNER_OFFLINE", out)

    def test_invalid_operation_id_is_refused_without_a_request(self):
        code, out = self.call("../../etc")
        self.assertEqual(code, 2)
        self.assertEqual(list(self.queue.glob("*.request.json")), [])


if __name__ == "__main__":
    unittest.main()
