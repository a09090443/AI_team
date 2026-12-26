#!/usr/bin/env python3
"""Service request entry; fixed execution runs on the Agent VM and uses SSH to the target."""
import json
import os
from pathlib import Path
import re
import subprocess
import sqlite3
from contextlib import closing
import sys
import time
import uuid

ACTIONS = {"prepare", "start", "health", "diagnose"}
# Only targets the administrator declared sandbox accept exec; the target VM enforces that, not this client.
SANDBOX_ACTIONS = {"exec"}
SCRIPT_LIMIT = 256 * 1024
# One call stays under every runtime's default command timeout (Claude Code Bash: 120 s).
WAIT_PER_CALL = 100
# Repeat calls for the same job may keep waiting this long after the request was created; after that
# the role hands back BLOCKED so a slow job never pins a model turn. Most build/start jobs finish within it.
WAIT_PER_JOB = 300


def pending_view(request):
    """OPERATION_PENDING output; next says whether calling the same command again may still wait."""
    view = dict(status="OPERATION_PENDING", execution_state="RUNNING", id=request["id"],
                action=request["action"], task=request["task"])
    if request.get("script"):
        view["script"] = request["script"]
    created = request.get("created")
    view["next"] = "call_again" if isinstance(created, int) and time.time() < created + WAIT_PER_JOB else "handback"
    return view


def workspace():
    root = Path(subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip())
    if not re.fullmatch(r"task-[0-9]+", root.name) or root.resolve() != root.absolute():
        raise ValueError("service tool requires a real task workspace")
    return root


def relative_path(value):
    parts = value.split("/") if isinstance(value, str) and len(value) <= 200 else []
    if not parts or any(not re.fullmatch(r"[A-Za-z0-9_.][A-Za-z0-9_.-]*", p) or p in {".", ".."} for p in parts):
        return None
    return Path(*parts)


def task_flow(root):
    with closing(sqlite3.connect((root.parent.parent / "ai-team.db").as_uri()+"?mode=ro",uri=True)) as db:
        row = db.execute("select data from flow_run where task_id=?",(root.name[5:],)).fetchone()
    try:
        return mapping(json.loads(row[0])) if row else {}
    except (ValueError,TypeError):
        return {}


def request_directory(flow):
    """Request queue in the task workspace: the single writes entry of the serviceTarget.checks.start operation."""
    definition,_,target = service_parts(flow)
    operations = mapping(mapping(definition.get("project")).get("operations"))
    start = mapping(target.get("checks")).get("start")
    writes = mapping(operations.get(start)).get("writes") if isinstance(start,str) else None
    path = relative_path(writes[0]) if isinstance(writes,list) and len(writes) == 1 else None
    if path is None:
        raise ValueError("SERVICE_CONFIG_REQUIRED: the serviceTarget.checks.start operation must declare "
                         "exactly one writes directory for service requests")
    return path


def sandbox_script(root, value):
    path = relative_path(value)
    if path is None or any(part.startswith(".") for part in path.parts):
        raise ValueError("exec needs a workspace-relative script path outside hidden directories")
    full = root / path
    for ancestor in [full, *full.parents]:
        if ancestor == root:
            break
        if ancestor.is_symlink():
            raise ValueError("exec script cannot be reached through a symlink")
    if not full.is_file() or full.stat().st_size > SCRIPT_LIMIT:
        raise ValueError("exec script must be an existing file of at most 256 KiB")
    return path.as_posix()


def directory(root, relative):
    path = root / relative
    for ancestor in [path, *path.parents]:
        if ancestor == root:
            break
        if ancestor.is_symlink():
            raise ValueError("service queue cannot contain symlinks")
    path.mkdir(parents=True, exist_ok=True)
    (path / ".gitignore").write_text("*\n", encoding="utf-8")
    return path


def source_head(root):
    return subprocess.check_output(["git", "-C", str(root), "rev-parse", "HEAD"], text=True).strip()


def atomic_json(path, data):
    import tempfile
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    if path.is_symlink() or path.parent.resolve() != path.parent.absolute():
        raise ValueError("unsafe operation path")
    fd, name = tempfile.mkstemp(dir=path.parent, prefix=".operation-")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as out:
            json.dump(data, out)
            out.flush()
            os.fsync(out.fileno())
        os.replace(name, path)
    finally:
        if os.path.exists(name):
            os.unlink(name)


def mapping(value):
    return value if isinstance(value,dict) else {}


def service_parts(flow):
    flow=mapping(flow)
    definition=mapping(mapping(flow.get("snapshot")).get("definition"))
    nodes=mapping(definition.get("nodes"))
    name=flow.get("node")
    node=mapping(nodes.get(name)) if isinstance(name,str) else {}
    target=mapping(mapping(definition.get("project")).get("serviceTarget"))
    return definition,node,target


def sandbox_e2e(flow, action, script):
    """Return the deployment generation for the already configured QA operation."""
    definition,node,target = service_parts(flow)
    project = mapping(definition.get("project"))
    operation = mapping(mapping(project.get("operations")).get("sandbox-e2e"))
    argv = operation.get("argv")
    qa = flow.get("node")
    if (action != "exec" or not isinstance(script,str) or node.get("gate") != "VERIFICATION"
            or flow.get("activeNode") != qa or not target.get("name")
            or operation.get("nodes") != [qa] or not isinstance(argv,list)
            or len(argv) != 4 or argv[2:] != ["exec",script]):
        return None
    nodes = mapping(definition.get("nodes"))
    deploys = [name for name in node.get("requires",[]) if mapping(nodes.get(name)).get("gate") == "SERVICE"
               and mapping(nodes.get(name)).get("next") == qa]
    if len(deploys) != 1:
        return None
    generation = mapping(mapping(flow.get("receipts")).get(deploys[0])).get("_sandbox_e2e_deployment")
    return generation if isinstance(generation,str) and re.fullmatch(r"[0-9a-f-]{36}", generation) else None


def cancellation_requested(home, job):
    path = home / "operation-cancellations" / job["task"] / (job["id"]+".json")
    if not path.exists():
        return False
    if path.is_symlink() or path.resolve()!=path.absolute() or path.stat().st_size>4096:
        return False
    try:
        marker=json.loads(path.read_text())
        return (type(marker.get("version")) is int and marker["version"]==1
                and marker.get("id")==job["id"] and marker.get("task")==job["task"]
                and marker.get("node")==job.get("node") and marker.get("reason")=="user_interrupt"
                and type(marker.get("requested_at")) is int)
    except (ValueError,OSError,AttributeError):
        return False


def prior_effect(root, flow, operation, head, current_id=None):
    """Only the fixed side effect is single-use. Its independent probe stays repeatable."""
    definition, _, target = service_parts(flow)
    operations = mapping(mapping(definition.get("project")).get("operations"))
    if not operation or operation is not operations.get("service-stop"):
        return None
    task = root.name[5:]
    prior = None
    for path in (root.parent.parent / "operation-jobs" / task).glob("*.json"):
        job = json.loads(path.read_text())
        if (job.get("task") != task or job.get("node") != flow.get("activeNode")
                or job.get("target") != target.get("name") or job.get("action") != "exec"
                or job.get("script") != operation["argv"][3] or path.stem == current_id):
            continue
        if job.get("state") == "FAILED" and not job.get("launched"):
            continue  # Local preflight failure, no remote attempt.
        if current_id and not job.get("launched") and job.get("state") == "QUEUED":
            continue  # Single executor serializes launch. Other queued jobs have not run yet.
        if (prior or job.get("source_head") != head or job.get("id") != path.stem
                or not re.fullmatch(r"[0-9a-f]{32}", path.stem) or job.get("version") != 1):
            raise ValueError("Conflicting operation history; reconcile before continuing")
        if job.get("state") == "SUCCEEDED":
            result = mapping(job.get("result"))
            if (job.get("verified") is not True or job.get("runner_sha256") != operation["scriptSha256"]
                    or not job.get("source_sha256") or result.get("exit_code") != 0
                    or any(result.get(k) != job[k] for k in ("id", "action", "target", "source_sha256"))):
                raise ValueError("Unverified operation receipt; reconcile before continuing")
        elif job.get("state") not in {"RUNNING", "QUEUED", "UNCERTAIN"}:
            raise ValueError("Operation already attempted; reconcile job " + path.stem)
        prior = job
    return prior


def deployment_replaced(home, own):
    """Another task has since changed the same target. Matches DeploymentLedger.replacedBy in the orchestrator."""
    for path in (home / "operation-jobs").glob("*/*.json"):
        if path.parent.name == own.get("task") or path.is_symlink() or not re.fullmatch(r"[0-9a-f]{32}", path.stem):
            continue
        try:
            job = mapping(json.loads(path.read_text()))
        except (ValueError,OSError):
            continue
        updated = job.get("updated")
        if (job.get("target") == own.get("target") and isinstance(updated,(int,float))
                and updated > (own.get("updated") or 0) and not job.get("deployment_generation")
                and job.get("action") not in {"prepare", "health", "diagnose"}):
            return True
    return False


def submit(action, timeout=WAIT_PER_CALL, script=None):
    if action not in ACTIONS | SANDBOX_ACTIONS or (action in SANDBOX_ACTIONS) != (script is not None):
        raise ValueError("unsupported service action")
    root = workspace()
    if script is not None:
        script = sandbox_script(root, script)
    flow = task_flow(root)
    attempt = {"action": action, "script": script}
    if flow.get("finalDelivery"):
        attempt["source_head"] = source_head(root)
    operation = stop_operation(flow, attempt)
    if operation is False:
        raise ValueError("operation does not match the authorized service goal")
    generation = sandbox_e2e(flow, action, script)
    if service_parts(flow)[1].get("gate") == "VERIFICATION" and not generation:
        print("TASK_NOT_ACTIVE: no authorized sandbox E2E operation")
        return 75
    try:
        relative = request_directory(flow)
    except ValueError:
        # A task that is not an active service stage is reported as such, not as a configuration gap.
        if not authorized(root):
            print("TASK_NOT_ACTIVE: no service request created")
            return 75
        raise
    queue = directory(root, relative)
    pending = queue / "request.json"
    head = None
    if pending.exists():
        request = json.loads(pending.read_text())
        if generation and request.get("deployment_generation") != generation:
            pending.unlink()
        elif request.get("action") != action or request.get("script") != script:
            old = queue / (request["id"] + ".json")
            if not old.exists() or json.loads(old.read_text()).get("exit_code") == 75:
                print(json.dumps(pending_view(request)))
                return 0
            pending.unlink()
    if not pending.exists():
        head = source_head(root)
        if operation:
            if not authorized(root, request=attempt):
                print("TASK_NOT_ACTIVE: no service request created")
                return 75
            previous = prior_effect(root, flow, operation, head)
            if previous:
                print(json.dumps(previous["result"] if previous["state"] == "SUCCEEDED"
                                 else pending_view(previous), ensure_ascii=False))
                return 0
        # Only trusted executor receipts can be reused as checkpoints.
        jobs = root.parent.parent / "operation-jobs" / root.name[5:]
        if action in {"prepare", "start"}:
            for path in sorted(jobs.glob("*.json"), key=lambda p: p.stat().st_mtime, reverse=True):
                try:
                    job = mapping(json.loads(path.read_text()))
                except (ValueError,OSError):
                    continue
                if (job.get("source_head") == head and job.get("action") == action
                        and job.get("verified") is True and job.get("state") == "SUCCEEDED" and job.get("result")
                        and job.get("task") == root.name[5:] and job["result"].get("exit_code") == 0):
                    target = service_parts(flow)[2].get("name")
                    if job.get("target") != target or job.get("node") != flow.get("activeNode"):
                        continue
                    if action == "start" and deployment_replaced(root.parent.parent, job):
                        break
                    print(json.dumps(job["result"], ensure_ascii=False))
                    return 0
        request = {"id": uuid.uuid4().hex, "action": action, "task": root.name[5:],
                   "created": int(time.time()), "source_head": head}
        if script is not None:
            request["script"] = script
        if generation:
            request["deployment_generation"] = generation
        atomic_json(pending, request)
    created = request.get("created") if isinstance(request.get("created"), int) else int(time.time())
    deadline = time.monotonic() + max(0, min(timeout, created + WAIT_PER_JOB - time.time()))
    while True:
        result = queue / (request["id"] + ".json")
        if result.exists():
            data = json.loads(result.read_text())
            if data.get("id") != request["id"] or data.get("action") != action:
                raise ValueError("service receipt mismatch")
            if data["exit_code"] != 75:
                print(json.dumps(data, ensure_ascii=False))
                pending.unlink(missing_ok=True)
                return int(data["exit_code"])
        if result.exists() and data["exit_code"] == 75:
            print(json.dumps(pending_view(request)))
            return 0
        accepted = queue / (request["id"] + ".accepted")
        trusted_job = root.parent.parent / "operation-jobs" / request["task"] / (request["id"]+".json")
        if not accepted.exists() and not trusted_job.exists():
            if not launch_allowed(root, None, request):
                print("TASK_NOT_ACTIVE: request retained")
                return 75
            heartbeat = root.parent.parent / "operation-executor-heartbeat"
            if not heartbeat.exists() or time.time() - heartbeat.stat().st_mtime > 30:
                print("SERVICE_EXECUTOR_OFFLINE: request retained")
                return 75
        if time.monotonic() >= deadline:
            print(json.dumps(pending_view(request)))
            return 0
        time.sleep(min(2, max(0, deadline - time.monotonic())))


def broker_read(root, relative):
    queue = root / relative
    if queue.is_symlink() or queue.resolve() != queue.absolute():
        raise ValueError("unsafe queue")
    pending = queue / "request.json"
    if not pending.exists():
        return None
    if pending.is_symlink() or pending.stat().st_size > 2048:
        raise ValueError("unsafe request")
    request = json.loads(pending.read_text())
    if (not {"id", "action", "task", "created"} <= set(request)
            or not re.fullmatch(r"[0-9a-f]{32}", request["id"])
            or request["action"] not in ACTIONS or request["task"] != root.name[5:]
            or not isinstance(request["created"], int)
            or not 0 <= time.time() - request["created"] <= 7200):
        raise ValueError("invalid or expired request")
    return request


def authorized(root, target_name=None, request=None):
    """Active SERVICE stage; without target_name any administrator-configured target qualifies."""
    database = root.parent.parent / "ai-team.db"
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as conn:
        row = conn.execute("select task.state,flow_run.data from task join flow_run on task.id=flow_run.task_id where task.id=?",
                           (root.name[5:],)).fetchone()
    if row is None or row[0] != "STAGE_RUNNING":
        return False
    try:
        flow = mapping(json.loads(row[1]))
    except (ValueError,TypeError):
        return False
    _,node,target = service_parts(flow)
    name = target.get("name")
    return bool(node.get("gate") == "SERVICE" and isinstance(flow.get("node"),str)
                and flow.get("activeNode") == flow.get("node") and isinstance(name,str) and name
                and (target_name is None or name == target_name)
                and (request is None or stop_operation(flow, request) is not False))


def staged_stop(flow, request, nodes, receipts):
    """Recheck the orchestrator's grant against the approved plan and QA for this commit."""
    ticket = mapping(flow.get("finalDelivery"))
    head, revision = ticket.get("head"), ticket.get("planRevision")
    if (not head or not revision or request.get("source_head") != head
            or ticket.get("node") != flow.get("node") or flow.get("activeNode") != flow.get("node")
            or mapping(nodes.get(ticket.get("review"))).get("gate") != "REVIEW"):
        return False
    for key, spec in nodes.items():
        if mapping(spec).get("gate") != "VERIFICATION" or spec.get("next") != ticket["review"]:
            continue
        plan = spec.get("plan")
        approval = mapping(mapping(flow.get("planApprovals")).get(plan))
        qa = mapping(receipts.get(key))
        if (mapping(nodes.get(plan)).get("gate") == "TEST_PLAN"
                and mapping(receipts.get(plan)).get("remaining_delivery")
                and approval.get("plan") == plan and approval.get("planRevision") == revision
                and approval.get("baseline") == qa.get("baseline_revision") == flow.get("baselineRevision")
                and flow.get("baselineRevision") and flow.get("acceptanceOwner")
                and approval.get("user") == flow["acceptanceOwner"]
                and approval.get("configuration") == mapping(flow.get("snapshot")).get("revision")
                and approval.get("configuration") and qa.get("plan_revision") == revision
                and qa.get("verdict") == "PASS" and mapping(flow.get("heads")).get(key) == head):
            return True
    return False


def stop_operation(flow, request):
    """None for ordinary jobs, False for forbidden jobs, the pinned operation for stop."""
    definition, node, _ = service_parts(flow)
    operations = mapping(mapping(definition.get("project")).get("operations"))
    nodes = mapping(definition.get("nodes"))
    receipts = mapping(flow.get("receipts"))
    staged = mapping(flow.get("finalDelivery")).get("node") == flow.get("node") and bool(flow.get("node"))
    if staged and not staged_stop(flow, request, nodes, receipts):
        return False
    stopping = node.get("next") == "end" and any(
        mapping(n).get("gate") == "REQUIREMENTS" and (staged or mapping(receipts.get(key)).get("route") == "stop")
        and mapping(n.get("routes")).get("stop") == flow.get("node") for key, n in nodes.items())
    if staged and not stopping:
        return False
    for key in ("service-stop", "service-stopped"):
        op = mapping(operations.get(key))
        if (op and request.get("action") == "exec"
                and op.get("argv", [])[2:] == ["exec", request.get("script")]):
            return op if stopping and op.get("nodes") == [flow.get("node")] and op.get("scriptSha256") else False
    return False if stopping else None


def launch_allowed(root, target_name, request):
    generation = request.get("deployment_generation")
    if not generation:
        return authorized(root, target_name, request)
    database = root.parent.parent / "ai-team.db"
    with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as conn:
        row = conn.execute("select task.state,flow_run.data from task join flow_run on task.id=flow_run.task_id where task.id=?",
                           (root.name[5:],)).fetchone()
    if row is None or row[0] != "STAGE_RUNNING":
        return False
    try:
        flow = mapping(json.loads(row[1]))
    except (ValueError,TypeError):
        return False
    _, node, target = service_parts(flow)
    head = request.get("source_head")
    return (generation == sandbox_e2e(flow, request.get("action"), request.get("script"))
            and (target_name is None or target.get("name") == target_name)
            and isinstance(head,str) and head == source_head(root)
            and any(mapping(flow.get("heads")).get(deploy) == head
                    and mapping(mapping(flow.get("receipts")).get(deploy)).get("_sandbox_e2e_deployment") == generation
                    for deploy in node.get("requires",[])))



def main():
    if len(sys.argv) == 2:
        return submit(sys.argv[1])
    if len(sys.argv) == 3 and sys.argv[1] in SANDBOX_ACTIONS:
        return submit(sys.argv[1], script=sys.argv[2])
    # Host-side transport entry: root is chosen from the administrator's task allowlist.
    if len(sys.argv) < 4:
        raise ValueError("usage: client.py prepare|start|health|diagnose (broker modes require the target name)")
    mode, path, target_name = sys.argv[1:4]
    paths = sys.argv[4:]
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,63}", target_name) or (paths and mode != "broker-source"):
        raise ValueError("invalid broker arguments")
    root = Path(path)
    if mode == "broker-tasks":
        if root.resolve() != root.absolute() or not root.is_dir():
            raise ValueError("invalid agent home")
        with closing(sqlite3.connect((root / "ai-team.db").as_uri() + "?mode=ro", uri=True)) as conn:
            tasks = [r[0] for r in conn.execute("select id from task where state='STAGE_RUNNING'")]
        print(json.dumps([t for t in tasks if re.fullmatch(r"[0-9]+", t)
                          and authorized(root / "workspaces" / ("task-" + t), target_name)]))
        return 0
    if not root.is_dir() or root.resolve() != root.absolute() or not re.fullmatch(r"task-[0-9]+", root.name):
        raise ValueError("invalid broker workspace")
    relative = request_directory(task_flow(root))
    if mode == "broker-read":
        queue = directory(root, relative)
        (queue / "broker-heartbeat").touch()
        print(json.dumps(broker_read(root, relative) if authorized(root, target_name) else None))
    elif mode == "broker-accepted":
        request = broker_read(root, relative)
        if not request or not authorized(root, target_name):
            raise ValueError("service stage is no longer active")
        with (root / relative / (request["id"] + ".accepted")).open("x") as out:
            out.write(str(int(time.time())))
    elif mode == "broker-result":
        data = json.load(sys.stdin)
        request = broker_read(root, relative)
        if not request or data.get("id") != request["id"] or data.get("action") != request["action"]:
            raise ValueError("stale result")
        queue = root / relative
        destination = queue / (request["id"] + ".json")
        temp = queue / (request["id"] + ".tmp")
        with temp.open("x", encoding="utf-8") as out:
            json.dump(data, out)
        os.replace(temp, destination)
    elif mode == "broker-source":
        if not authorized(root, target_name):
            raise ValueError("service stage is no longer active")
        request = broker_read(root, relative)
        if not request or request["action"] != "start":
            raise ValueError("no authorized start request")
        if not paths or any(relative_path(p) is None or "/." in "/" + p for p in paths):
            raise ValueError("SERVICE_CONFIG_REQUIRED: broker-source needs the configured source paths")
        # Only committed, reviewed product files. Agent changes are delivered after system commit.
        result = subprocess.run(["git", "-C", str(root), "archive", "HEAD", *paths], stdout=sys.stdout.buffer)
        return result.returncode
    else:
        raise ValueError("unknown broker mode")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, OSError, subprocess.SubprocessError, KeyError) as exc:
        print("Service tool stopped: " + str(exc), file=sys.stderr)
        sys.exit(1)
