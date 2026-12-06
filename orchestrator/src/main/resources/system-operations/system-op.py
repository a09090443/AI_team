#!/usr/bin/env python3
"""Ask the orchestrator to run one configured fixed operation outside the model runtime's own sandbox.

The model passes only an operation ID. The orchestrator reads argv, directory and writes from the task's
configuration snapshot and runs it inside the outer sandbox. This client is a convenience: the trusted
receipt lives in AI_TEAM_HOME, outside the workspace, and the gate reads that copy, not this output.
"""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import uuid

QUEUE = ".ai-team-ops"
# One call stays under every runtime's default command timeout (Claude Code Bash: 120 s).
WAIT_PER_CALL = 100
HEARTBEAT_STALE = 30
TAIL_BYTES = 20000
OPERATION_ID = re.compile(r"[a-z][a-z0-9-]{0,63}")


def workspace():
    root = Path(subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip())
    if not re.fullmatch(r"task-[0-9]+", root.name) or root.resolve() != root.absolute():
        raise ValueError("system operations require a real task workspace")
    return root


def atomic_json(path, data):
    temporary = path.with_name("." + path.name + "." + uuid.uuid4().hex + ".tmp")
    temporary.write_text(json.dumps(data))
    os.replace(temporary, path)


def queue_directory(root):
    queue = root / QUEUE
    if queue.is_symlink():
        raise ValueError("unsafe queue")
    queue.mkdir(exist_ok=True)
    if queue.resolve() != queue.absolute():
        raise ValueError("unsafe queue")
    return queue


def pending_view(request):
    return dict(status="OPERATION_PENDING", execution_state="RUNNING", id=request["id"],
                operation=request["operation"], next="call_again",
                note="The orchestrator is still running this operation. Run the same command again to keep waiting.")


def tail(path):
    try:
        with open(path, "rb") as handle:
            handle.seek(0, os.SEEK_END)
            size = handle.tell()
            handle.seek(max(0, size - TAIL_BYTES))
            return handle.read().decode("utf-8", "replace")
    except OSError:
        return ""


def run(operation, timeout=WAIT_PER_CALL, root=None, now=time.time, sleep=time.sleep):
    if not OPERATION_ID.fullmatch(operation):
        print("INVALID_OPERATION_ID: " + operation)
        return 2
    root = root or workspace()
    queue = queue_directory(root)
    pending = queue / (operation + ".pending.json")
    request = None
    if pending.exists():
        if pending.is_symlink() or pending.stat().st_size > 2048:
            raise ValueError("unsafe pending request")
        try:
            request = json.loads(pending.read_text())
        except ValueError:
            request = None
        if not isinstance(request, dict) or not re.fullmatch(r"[0-9a-f]{32}", str(request.get("id", ""))) \
                or request.get("operation") != operation:
            pending.unlink()
            request = None
    if request is None:
        request = {"id": uuid.uuid4().hex, "operation": operation, "task": root.name[5:], "created": int(now())}
        atomic_json(pending, request)
        atomic_json(queue / (request["id"] + ".request.json"), request)
    deadline = now() + max(0, timeout)
    result_path = queue / (request["id"] + ".result.json")
    while True:
        if result_path.exists():
            data = json.loads(result_path.read_text())
            if data.get("id") != request["id"] or data.get("operation") != operation \
                    or not isinstance(data.get("exit_code"), int):
                raise ValueError("system operation receipt mismatch")
            pending.unlink(missing_ok=True)
            output = tail(queue / (request["id"] + ".log"))
            if output:
                print(output, end="" if output.endswith("\n") else "\n")
            summary = {k: data.get(k) for k in ("status", "id", "operation", "exit_code", "reason", "receipt")}
            print(json.dumps(summary, ensure_ascii=False))
            return int(data["exit_code"])
        heartbeat = queue / "runner-heartbeat"
        if not heartbeat.exists() or now() - heartbeat.stat().st_mtime > HEARTBEAT_STALE:
            print("SYSTEM_OPERATION_RUNNER_OFFLINE: this node does not run system operations right now; request retained")
            return 75
        if now() >= deadline:
            print(json.dumps(pending_view(request), ensure_ascii=False))
            return 0
        sleep(min(2, max(0, deadline - now())))


def main(argv):
    if len(argv) != 3 or argv[1] != "run":
        print("usage: system-op.py run <operation-id>")
        return 2
    return run(argv[2])


if __name__ == "__main__":
    sys.exit(main(sys.argv))
