#!/usr/bin/env python3
"""Synchronous Agent VM -> target VM SSH deployment. No Windows worker."""
import hashlib
import io
import json
import re
import subprocess
import sys
import tarfile
import time
import uuid
from pathlib import Path
import client

ACTIONS = {"prepare", "start", "health", "diagnose"}
MAX_ARCHIVE = 128 * 1024 * 1024
PAYLOAD_ACTIONS = {"start", "exec", "upgrade"}
MARKERS = {"prepare":"PREPARED:", "start":"START_PASS:", "health":"HEALTH_PASS:", "diagnose":"DIAGNOSIS:",
           "repair":"REPAIR_PASS:", "exec":"EXEC_PASS:", "upgrade":"UPGRADE_"}

def config(path):
    p = Path(path)
    if p.is_symlink() or not p.is_file() or p.stat().st_size > 16384:
        raise ValueError("SSH_CONFIG_REQUIRED: administrator target configuration is missing or invalid")
    c = json.loads(p.read_text(encoding="utf-8"))
    if c.get("transport") != "direct-ssh" or not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,63}", c.get("target", "")):
        raise ValueError("direct-ssh target required; Windows broker fallback is not allowed")
    if not re.fullmatch(r"[a-z_][a-z0-9_-]*@[A-Za-z0-9][A-Za-z0-9.-]*", c.get("destination", "")):
        raise ValueError("invalid SSH destination")
    if type(c.get("port")) is not int or not 1 <= c["port"] <= 65535:
        raise ValueError("invalid SSH port")
    for key in ("identity_file", "known_hosts_file"):
        f = Path(c[key])
        if not f.is_absolute() or f.is_symlink() or not f.is_file():
            raise ValueError("SSH_ENROLLMENT_REQUIRED: missing enrolled key or host fingerprint")
    paths = c.get("source_paths")
    # A sandbox target may receive the whole working tree ["."]; exec still drops .git, .ssh, .secrets and .env*.
    whole = paths == ["."] and c.get("mode") == "sandbox"
    if (not isinstance(paths, list) or not 1 <= len(paths) <= 16 or len(set(map(str, paths))) != len(paths)
            or (not whole and any(client.relative_path(p) is None or "/." in "/" + p for p in paths))):
        raise ValueError("SSH_CONFIG_REQUIRED: source_paths must list the committed repository paths to deploy")
    if c.get("mode", "restricted") not in {"restricted", "sandbox"}:
        raise ValueError("SSH_CONFIG_REQUIRED: mode must be restricted or sandbox")
    return c

def command(c, action, request_id, digest=None):
    if action not in ACTIONS | {"result", "status", "cancel", "repair", "exec", "upgrade", "artifact"} or not re.fullmatch(r"[0-9a-f]{32}", request_id):
        raise ValueError("invalid fixed operation")
    remote = "ai-team-service " + c["target"] + " " + action + " " + request_id
    if action in PAYLOAD_ACTIONS | {"artifact"}:
        if not digest or not re.fullmatch(r"[0-9a-f]{64}", digest):
            raise ValueError("archive digest required")
        remote += " " + digest
    return ["ssh", "-T", "-o", "BatchMode=yes", "-o", "PasswordAuthentication=no", "-o", "KbdInteractiveAuthentication=no",
            "-o", "StrictHostKeyChecking=yes", "-o", "IdentitiesOnly=yes", "-o", "ConnectTimeout=10",
            "-o", "UserKnownHostsFile=" + c["known_hosts_file"], "-i", c["identity_file"],
            "-p", str(c["port"]), c["destination"], remote]

class SourcePreflightError(ValueError):
    pass

class EntryUnavailable(ValueError):
    """SSH reached the target but its fixed entry produced no receipt (missing, unreadable, bad interpreter)."""

def entry_reply(proc):
    """Return the parsed receipt, None for an unconfirmed exchange, or raise when the entry itself cannot run.
    ssh uses 255 for its own failures; any other exit without a JSON receipt came from the target side."""
    if proc.stdout and len(proc.stdout) <= 65536:
        try:
            data = json.loads(proc.stdout)
        except ValueError:
            data = None
        if isinstance(data, dict):
            return data if proc.returncode == 0 else None
    if proc.returncode not in (0, 255):
        detail = (proc.stderr or b"").decode("utf-8", "replace").strip().splitlines()
        raise EntryUnavailable("TARGET_ENTRY_UNAVAILABLE: exit=" + str(proc.returncode)
                               + ("; " + detail[0][:200] if detail else "") + "; the target entry needs administrator repair")
    return None

def entry_files(here):
    files = [(name, (here / name).read_bytes()) for name in ("ssh_target.py", "guest.py")]
    for name, content in files:
        if b"\r" in content:
            # A CR after the shebang makes sudo report "No such file or directory" for every later call.
            raise ValueError("ENTRY_CRLF: " + name + " has CR line endings; repackage with LF before upgrading")
    return files

def archive_source(root, c):
    if subprocess.check_output(["git", "-C", str(root), "status", "--porcelain"]).strip():
        raise SourcePreflightError("SOURCE_WORKSPACE_DIRTY: commit the approved deployment changes before start; SSH was not attempted")
    paths = c["source_paths"]
    existing = subprocess.check_output(["git", "-C", str(root), "ls-tree", "-z", "--name-only", "HEAD", "--", *paths]).decode("utf-8").split("\0")
    missing = [path for path in paths if path not in existing]
    if missing:
        raise SourcePreflightError("SOURCE_MISSING_PATHS: committed deployment source lacks " + ", ".join(missing) + "; add the missing deployment files and commit them; SSH was not attempted")
    data = subprocess.check_output(["git", "-C", str(root), "archive", "HEAD", *paths])
    if len(data) > MAX_ARCHIVE:
        raise SourcePreflightError("SOURCE_TOO_LARGE: deployment archive exceeds approved size; SSH was not attempted")
    return data

def pack(entries):
    """Deterministic tar: the same files always give the same SHA256, so a same-ID resend can be verified."""
    stream = io.BytesIO()
    with tarfile.open(fileobj=stream, mode="w", format=tarfile.PAX_FORMAT) as archive:
        for name, content, executable in sorted(entries):
            item = tarfile.TarInfo(name)
            item.size, item.mtime, item.mode = len(content), 0, 0o755 if executable else 0o644
            archive.addfile(item, io.BytesIO(content))
    return stream.getvalue()


def hidden(path):
    return any(part in {".git", ".ssh", ".secrets"} or part.startswith(".env") for part in path.split("/"))


SOURCE_PATHS_FILE = "source-paths"


def payload_paths(root, c, relative):
    """Paths to send for an exec. A source-paths file next to the agent's script (one path per line) narrows the
    administrator's source_paths, so the agent can fix an oversized payload itself; it can never widen them."""
    allowed = c["source_paths"]
    folder = Path(relative).parent.as_posix()
    listing = root / folder / SOURCE_PATHS_FILE
    if listing.is_symlink() or not listing.is_file():
        return allowed
    wanted = [line.strip() for line in listing.read_text(encoding="utf-8").splitlines()
              if line.strip() and not line.strip().startswith("#")]
    if not 1 <= len(wanted) <= 64:
        raise SourcePreflightError("SOURCE_PATHS_INVALID: " + folder + "/" + SOURCE_PATHS_FILE + " must list 1-64 paths")
    for path in wanted:
        if client.relative_path(path) is None or "/." in "/" + path:
            raise SourcePreflightError("SOURCE_PATHS_INVALID: not a plain repository path: " + path[:200])
        if allowed != ["."] and not any(path == a or path.startswith(a.rstrip("/") + "/") for a in allowed):
            raise SourcePreflightError("SOURCE_PATHS_OUTSIDE: " + path[:200] + " is outside the administrator's source_paths "
                                       + ", ".join(allowed) + "; the list can only narrow them")
    return sorted(set(wanted + ([folder] if folder != "." else [])))


def exec_payload(root, c, script):
    """Sandbox targets get the working tree of source_paths (uncommitted edits included) plus the agent's script."""
    relative = client.sandbox_script(root, script)
    names = subprocess.check_output(["git", "-C", str(root), "ls-files", "-z", "-c", "-o", "--exclude-standard",
                                     "--", *payload_paths(root, c, relative)]).decode("utf-8").split("\0")
    entries, total = [], 0
    for name in sorted(set(filter(None, names))):
        path = root / name
        if hidden(name) or path.is_symlink() or not path.is_file():
            continue
        content = path.read_bytes()
        total += len(content)
        if total > MAX_ARCHIVE:
            raise SourcePreflightError("SOURCE_TOO_LARGE: sandbox payload exceeds 128 MiB; list only the paths this deployment needs, "
                                       "one per line, in " + SOURCE_PATHS_FILE + " next to the script, then exec again; SSH was not attempted")
        entries.append(("source/" + name, content, bool(path.stat().st_mode & 0o111)))
    entries.append(("run.sh", (root / relative).read_bytes(), True))
    return pack(entries)


def qa_exec_payload(root, c, script, head, expected_sha256):
    """Package only content from the same commit used for the authorized deployment."""
    if c.get("mode") != "sandbox":
        raise SourcePreflightError("SANDBOX_MODE_REQUIRED: QA can only execute on an authorized sandbox")
    relative = client.sandbox_script(root, script)
    if not re.fullmatch(r"[0-9a-f]{40,64}", head):
        raise SourcePreflightError("SOURCE_HEAD_INVALID: sandbox E2E requires a verified commit")
    lines = subprocess.check_output(["git","-C",str(root),"ls-tree","-rz",head,"--",*c["source_paths"]]).split(b"\0")
    entries = []
    runner = None
    total = 0
    for line in filter(None, lines):
        header, raw_name = line.split(b"\t", 1)
        mode, kind, oid = header.decode("ascii").split()
        name = raw_name.decode("utf-8")
        if kind != "blob" or mode not in {"100644", "100755"} or hidden(name):
            continue
        content = subprocess.check_output(["git","-C",str(root),"cat-file","blob",oid])
        total += len(content)
        if total > MAX_ARCHIVE:
            raise SourcePreflightError("SOURCE_TOO_LARGE: narrow the administrator-configured sandbox E2E source paths")
        entries.append(("source/" + name, content, mode == "100755"))
        if name == relative:
            runner = content
    if runner is None or len(runner) > client.SCRIPT_LIMIT:
        raise SourcePreflightError("SOURCE_MISSING_SCRIPT: sandbox E2E runner must be in the configured source paths and commit")
    if hashlib.sha256(runner).hexdigest() != expected_sha256:
        raise SourcePreflightError("SOURCE_SCRIPT_CHANGED: sandbox E2E runner does not match the authorized digest")
    entries.append(("run.sh", b"export AI_TEAM_E2E_EXPECTED_HEAD=" + head.encode("ascii") + b"\n" + runner, True))
    return pack(entries)


def upgrade_entry(c, here=None):
    """Send this skill's tested target entry to a sandbox target; the target replies UPGRADE_UNCHANGED when current."""
    here = here or Path(__file__).resolve().parent
    data = pack([(name, content, False) for name, content in entry_files(here)])
    digest, job = hashlib.sha256(data).hexdigest(), uuid.uuid4().hex
    proc = subprocess.run(command(c, "upgrade", job, digest), input=data, capture_output=True, timeout=60)
    receipt = entry_reply(proc)
    if receipt is None:
        return None
    if receipt.get("exit_code") == 75:
        return receipt
    validate_receipt(receipt, c, "upgrade", job, digest)
    return receipt


def run(config_file, action):
    if action not in ACTIONS:
        raise ValueError("unsupported action")
    c = config(config_file)
    root = client.workspace()
    relative = client.request_directory(client.task_flow(root))
    existing_queue = root / relative
    existing = existing_queue / "request.json"
    if existing.exists():
        req = json.loads(existing.read_text())
        cached = existing_queue / (req["id"] + ".json")
        if req.get("action") == action and cached.exists():
            value = json.loads(cached.read_text())
            if value.get("exit_code") != 75:
                print(json.dumps(value))
                return value["exit_code"]
    if not client.authorized(root, c["target"]):
        raise ValueError("service stage is not active for this target")
    queue = client.directory(root, relative)
    pending = queue / "request.json"
    if pending.exists():
        # Preserve an old broker request ID; it is never rewritten to fake an active stage.
        if pending.is_symlink() or pending.stat().st_size > 2048:
            raise ValueError("unsafe pending request")
        request = json.loads(pending.read_text())
        if (not {"id","action","task","created"} <= set(request) or request["task"] != root.name[5:]
                or not re.fullmatch(r"[0-9a-f]{32}",request["id"]) or type(request["created"]) is not int):
            raise ValueError("invalid pending request")
        if (queue / (request["id"] + ".accepted")).exists() and not (queue / (request["id"] + ".json")).exists() and not (queue / (request["id"] + ".ssh-accepted")).exists():
            raise ValueError("legacy worker accepted this request; reconcile its receipt before switching transport")
        if request["action"] != action:
            raise ValueError("previous action pending; retrieve its result first")
    else:
        request = {"id": uuid.uuid4().hex, "action": action, "task": root.name[5:], "created": int(time.time())}
        with pending.open("x", encoding="utf-8") as out:
            json.dump(request, out)
    data = None
    digest = None
    if action == "start":
        try:
            data = archive_source(root, c)
        except SourcePreflightError as error:
            receipt = dict(id=request["id"],action=action,target=c["target"],source_sha256=None,
                           exit_code=1,completed=int(time.time()),evidence=[str(error)])
            (queue / (request["id"] + ".json")).write_text(json.dumps(receipt), encoding="utf-8")
            pending.unlink()
            print(json.dumps(receipt, ensure_ascii=False))
            return 1
        digest = hashlib.sha256(data).hexdigest()
    if not client.authorized(root, c["target"]) and not (queue / (request["id"]+".ssh-accepted")).exists():
        raise ValueError("service stage stopped before SSH execution")
    try:
        result = subprocess.run(command(c, action, request["id"], digest), input=data, capture_output=True, timeout=1250)
    except subprocess.TimeoutExpired:
        print("SSH_OPERATION_UNCERTAIN: request retained; retry same action to retrieve receipt")
        return 75
    if not result.stdout or len(result.stdout) > 65536:
        print("SSH_CONNECTION_FAILED: no valid receipt; verify network, pinned fingerprint, public key and restricted target entry; request retained")
        return 75
    try:
        receipt = json.loads(result.stdout)
    except (ValueError, UnicodeError):
        raise ValueError("invalid target receipt; raw SSH output withheld")
    if receipt.get("id") == request["id"] and receipt.get("target") == c["target"] and receipt.get("exit_code") == 75:
        print(json.dumps({"status":"OPERATION_PENDING","id":request["id"]}))
        return 75
    if (receipt.get("id") != request["id"] or receipt.get("action") != action or receipt.get("target") != c["target"]
            or type(receipt.get("exit_code")) is not int or receipt.get("source_sha256") != digest):
        raise ValueError("SSH receipt mismatch; request retained")
    if receipt["exit_code"] == 0 and result.returncode != 0:
        raise ValueError("SSH transport failed despite success claim; request retained")
    marker=MARKERS[action]
    evidence=receipt.get("evidence")
    if (not isinstance(evidence,list) or not evidence or any(not isinstance(x,str) or len(x)>1500 for x in evidence)
            or type(receipt.get("completed")) is not int
            or (receipt["exit_code"] == 0 and not any(x.startswith(marker) for x in evidence))):
        raise ValueError("incomplete target receipt; request retained")
    # Project only the protocol fields, never relay arbitrary logs or credentials.
    safe = {k: receipt.get(k) for k in ("id", "action", "target", "exit_code", "source_sha256", "completed", "evidence")}
    (queue / (request["id"] + ".json")).write_text(json.dumps(safe), encoding="utf-8")
    print(json.dumps(safe, ensure_ascii=False))
    if receipt["exit_code"] != 75:
        pending.unlink()
    return receipt["exit_code"]



def validate_receipt(receipt, c, action, job_id, digest):
    marker = MARKERS[action]
    if (receipt.get("id") != job_id or receipt.get("target") != c["target"]
            or receipt.get("action") != action or receipt.get("source_sha256") != digest
            or type(receipt.get("exit_code")) is not int or type(receipt.get("completed")) is not int
            or not isinstance(receipt.get("evidence"), list)
            or any(not isinstance(x,str) or len(x)>1500 for x in receipt["evidence"])
            or (receipt["exit_code"] == 0 and not any(x.startswith(marker) for x in receipt["evidence"]))):
        raise ValueError("remote receipt mismatch")


def remote_query(c, action, job_id):
    proc = subprocess.run(command(c, action, job_id), capture_output=True, timeout=100 if action=="cancel" else 20)
    data = entry_reply(proc)
    if data is None:
        return None
    if (not isinstance(data,dict) or data.get("id") != job_id or data.get("target") != c["target"]
            or type(data.get("exit_code")) is not int):
        raise ValueError("invalid remote status identity")
    return data


def remote_result(c, job_id):
    return remote_query(c,"result",job_id)


# Same limits the target applies (guest.ARTIFACT_LIMITS); re-checked here because the receipt comes from the target.
ARTIFACT_LIMITS = {".png": (10, 10 * 1024 * 1024, 100 * 1024 * 1024), ".webm": (10, 50 * 1024 * 1024, 200 * 1024 * 1024)}


def artifact_manifest(result):
    """The validated artifact list of a successful exec receipt; anything malformed yields an empty list."""
    entries = result.get("artifacts") if isinstance(result, dict) else None
    if not isinstance(entries, list) or len(entries) > sum(v[0] for v in ARTIFACT_LIMITS.values()):
        return []
    picked, counts, totals, seen = [], {}, {}, set()
    for x in entries:
        if not isinstance(x, dict) or not isinstance(x.get("name"), str) or type(x.get("size")) is not int:
            return []
        name, size, digest = x["name"], x["size"], x.get("sha256")
        parts = name.split("/")
        suffix = ("." + name.rsplit(".", 1)[-1].lower()) if "." in parts[-1] else ""
        if (suffix not in ARTIFACT_LIMITS or not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest)
                or len(name) > 240 or len(parts) > 4 or name in seen or digest in {p["sha256"] for p in picked}
                or any(not p or p.startswith(".") or len(p) > 120 or any(ord(ch) < 32 or ch in "\\\x7f" for ch in p) for p in parts)):
            return []
        most, largest, total = ARTIFACT_LIMITS[suffix]
        counts[suffix] = counts.get(suffix, 0) + 1
        totals[suffix] = totals.get(suffix, 0) + size
        if size <= 0 or size > largest or counts[suffix] > most or totals[suffix] > total:
            return []
        seen.add(name)
        picked.append(dict(name=name, size=size, sha256=digest))
    return picked


def fetch_artifacts(c, home, job):
    """Copy the screenshots and recordings of a finished sandbox E2E job to <home>/operation-artifacts/<task>/<job>/.
    Each file is fetched by its manifest hash and kept only when size and SHA-256 match; this never changes the job verdict."""
    manifest = artifact_manifest(job.get("result"))
    if not manifest:
        return dict(state="NONE", files=[])
    target = home / "operation-artifacts" / job["task"] / job["id"]
    target.mkdir(mode=0o700, parents=True, exist_ok=True)
    kept, errors = [], []
    for entry in manifest:
        proc = subprocess.run(command(c, "artifact", job["id"], entry["sha256"]), capture_output=True, timeout=300)
        data = proc.stdout
        if proc.returncode != 0 or len(data) != entry["size"] or hashlib.sha256(data).hexdigest() != entry["sha256"]:
            errors.append(entry["name"])
            continue
        out = (target / entry["name"]).resolve()
        if not out.is_relative_to(target.resolve()):
            errors.append(entry["name"])
            continue
        out.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        partial = out.with_name(out.name + ".partial")
        partial.write_bytes(data)
        partial.chmod(0o600)
        partial.replace(out)
        kept.append(entry["name"])
    return dict(state="FAILED" if errors else "DONE", files=kept, failed=errors)


class CancelledBeforeAcceptance(Exception):
    """The target confirms the job was fenced before it could start."""


def execute_job(c, root, job, allow_launch=True, cancel=False):
    # UNKNOWN from a verified target is different from an unconfirmed SSH exchange.
    receipt = remote_result(c, job["id"])
    digest = job.get("source_sha256")
    if cancel and receipt is not None and receipt["exit_code"] == 75:
        receipt = remote_query(c, "cancel", job["id"])
    if receipt is None:
        if job.get("launched") or not allow_launch:
            return None
    elif (cancel and receipt.get("accepted") is False and receipt.get("state") == "FAILED"
          and receipt.get("error_kind") == "CANCELLED_BEFORE_ACCEPTANCE" and receipt["exit_code"] == 130):
        # remote_query already checked target and ID. This is not a script execution receipt.
        raise CancelledBeforeAcceptance(receipt)
    elif receipt["exit_code"] == 75:
        if receipt.get("state") == "RUNNING":
            job["remote_accepted"] = True
        elif receipt.get("state") != "UNKNOWN" and not job.get("remote_accepted"):
            job["remote_accepted"] = None
        if cancel or receipt.get("state") != "UNKNOWN" or not allow_launch:
            return None
        receipt = None
    if receipt is None:
        if cancel or not allow_launch or time.time() > job.get("deadline",float("inf")):
            return None
        if (not client.launch_allowed(root,c["target"],job)
                or client.cancellation_requested(root.parent.parent,job)):
            return None
        if client.source_head(root) != job["source_head"]:
            raise ValueError("source HEAD changed")
        # A fixed maintenance check must run the approved blob, never a working-tree replacement.
        flow = client.task_flow(root) if job["action"] == "exec" else None
        maintenance = client.stop_operation(flow, job) if flow else None
        if maintenance is False:
            raise SourcePreflightError("operation does not match the authorized service goal")
        if maintenance:
            # The workspace queue is writable by the role. Never rely on client-side deduplication alone.
            previous = client.prior_effect(root, flow, maintenance, job["source_head"], job["id"])
            if previous:
                raise SourcePreflightError("OPERATION_ALREADY_SUBMITTED: reconcile job " + previous["id"])
            pin = maintenance["scriptSha256"]
            data = qa_exec_payload(root, c, job["script"], job["source_head"], pin)
            job["runner_sha256"] = pin
        elif job.get("deployment_generation"):
            project = client.mapping(client.service_parts(client.task_flow(root))[0].get("project"))
            operation = client.mapping(client.mapping(project.get("operations")).get("sandbox-e2e"))
            data = qa_exec_payload(root, c, job["script"], job["source_head"], operation.get("scriptSha256"))
        else:
            data = (archive_source(root, c) if job["action"] == "start"
                    else exec_payload(root, c, job["script"]) if job["action"] == "exec" else None)
        new_digest = hashlib.sha256(data).hexdigest() if data else None
        if digest is not None and new_digest != digest:
            raise ValueError("source archive changed during same-ID retry")
        digest = new_digest
        job["source_sha256"] = digest
        job["launched"] = True
        client.atomic_json(root.parent.parent / "operation-jobs" / job["task"] / (job["id"]+".json"), job)
        # Recheck immediately before the only operation that may launch a remote job.
        if (not client.launch_allowed(root,c["target"],job)
                or client.cancellation_requested(root.parent.parent,job)):
            return None
        proc = subprocess.run(command(c, job["action"], job["id"], digest),
                              input=data, capture_output=True, timeout=30)
        receipt = entry_reply(proc)
        if receipt is None:
            return None
        if receipt.get("exit_code") == 75:
            job["remote_accepted"] = True if receipt.get("state") == "RUNNING" else None
            return None
    validate_receipt(receipt, c, job["action"], job["id"], digest)
    job["remote_accepted"] = True
    if job["action"] == "health" and receipt["exit_code"] == 0:
        jobs = root.parent.parent / "operation-jobs" / job["task"]
        starts = [json.loads(p.read_text()) for p in jobs.glob("*.json")]
        starts = [j for j in starts if j.get("action")=="start" and j.get("verified") is True
                  and j.get("state")=="SUCCEEDED" and j.get("source_head")==job["source_head"]
                  and j.get("target")==job["target"] and j.get("task")==job["task"]
                  and j.get("node")==job.get("node")
                  and isinstance(j.get("result"),dict) and j["result"].get("exit_code")==0]
        if not starts:
            raise ValueError("health has no verified current start")
        start = max(starts, key=lambda j:j["updated"])
        releases = [x for x in start["result"]["evidence"] if x.startswith("START_PASS: release=")]
        if not releases or not any(x.startswith("HEALTH_PASS: release="+releases[0].split("release=",1)[1]+";") for x in receipt["evidence"]):
            raise ValueError("health release does not match current start")
        receipt["start_id"] = start["id"]
        receipt["start_source_sha256"] = start["source_sha256"]
    return receipt

if __name__ == "__main__":
    try:
        if len(sys.argv) != 3:
            raise ValueError("usage: ssh_client.py administrator-config prepare|start|health|diagnose")
        sys.exit(run(sys.argv[1], sys.argv[2]))
    except (ValueError, KeyError, OSError, subprocess.SubprocessError):
        print("DIRECT_SSH_STOPPED: configuration, authorization or receipt validation failed; no Windows broker fallback", file=sys.stderr)
        sys.exit(1)
