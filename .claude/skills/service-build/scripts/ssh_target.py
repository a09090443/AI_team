#!/usr/bin/python3
"""Root-owned forced SSH entry; accepts authorized fixed service actions."""
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import tarfile
import time

LIB = Path("/usr/local/lib/ai-team-service")
ENTRY = Path("/usr/local/sbin/ai-team-ssh-service")
CONFIG = Path("/etc/ai-team-service/target.json")
STATE = Path("/var/lib/ai-team-service")
MAX_ARCHIVE = 128 * 1024 * 1024
PAYLOAD_ACTIONS = {"start", "exec", "upgrade"}
# artifact carries the SHA-256 of one file from a finished exec job manifest, not an uploaded payload.
DIGEST_ACTIONS = PAYLOAD_ACTIONS | {"artifact"}
MARKERS = ("PREPARED:","START_PASS:","HEALTH_PASS:","DIAGNOSIS:","REPAIR_PASS:","EXEC_PASS:","EXEC_FAILED:","EXEC_OUTPUT:")
EVIDENCE_MARKERS = ("EXEC_EVIDENCE_OMITTED:","EXEC_EVIDENCE:")
# The client rejects replies over 64 KiB; keep room for the other receipt fields.
REPLY_BUDGET = 56 * 1024


def fit_evidence(result, budget=REPLY_BUDGET):
    """Drop the oldest declared evidence lines until the JSON reply fits; the tail and pass marker always stay."""
    evidence = result.get("evidence") or []
    if not any(x.startswith(EVIDENCE_MARKERS) for x in evidence):
        return result
    at = next(i for i, x in enumerate(evidence) if x.startswith(EVIDENCE_MARKERS))
    declared = [x for x in evidence if x.startswith("EXEC_EVIDENCE:")]
    rest = [x for x in evidence if not x.startswith(EVIDENCE_MARKERS)]
    before, after = rest[:at], rest[at:]
    omitted = sum(int(x.split()[1]) for x in evidence if x.startswith("EXEC_EVIDENCE_OMITTED:") and x.split()[1].isdigit())
    while True:
        head = (["EXEC_EVIDENCE_OMITTED: " + str(omitted) + " earlier lines"] if omitted else []) + declared
        result["evidence"] = before + head + after
        if not declared or len(json.dumps(result)) <= budget:
            return result
        declared.pop(0); omitted += 1


def request(text, expected_target):
    parts = text.split()
    if (len(parts) not in (4,5) or parts[0] != "ai-team-service" or parts[1] != expected_target
            or parts[2] not in {"prepare","start","health","diagnose","result","status","cancel","repair","exec","upgrade","artifact"}
            or not re.fullmatch(r"[0-9a-f]{32}", parts[3])):
        raise ValueError("unapproved SSH command")
    digest = parts[4] if len(parts)==5 else None
    if (parts[2] in DIGEST_ACTIONS) != (digest is not None) or (digest and not re.fullmatch(r"[0-9a-f]{64}", digest)):
        raise ValueError("invalid archive digest")
    return parts[2], parts[3], digest


def sandbox(config):
    return config.get("mode", "restricted") == "sandbox"


def verify_exec(data, config):
    if not sandbox(config):
        raise ValueError("SANDBOX_NOT_ENABLED: exec is only available on targets the administrator declared sandbox")
    sys.path.insert(0, str(LIB))
    from guest import validate_exec_archive
    with validate_exec_archive(data):
        pass


def upgrade_entry(job, digest, data, config):
    """Sandbox only: replace this fixed entry and guest.py with the Agent VM's tested copies."""
    result = dict(id=job, action="upgrade", target=config["target"], source_sha256=digest, completed=int(time.time()))
    if not sandbox(config):
        return dict(result, exit_code=1, evidence=["SANDBOX_NOT_ENABLED: entry upgrades need the administrator's install script"])
    if len(data) > 1024*1024 or hashlib.sha256(data).hexdigest() != digest:
        return dict(result, exit_code=1, evidence=["Upgrade payload integrity check failed"])
    files = {}
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        for member in archive.getmembers():
            if member.name not in {"ssh_target.py", "guest.py"} or not member.isfile() or member.name in files:
                return dict(result, exit_code=1, evidence=["Upgrade payload must hold only ssh_target.py and guest.py"])
            files[member.name] = archive.extractfile(member).read()
    if set(files) != {"ssh_target.py", "guest.py"}:
        return dict(result, exit_code=1, evidence=["Upgrade payload must hold ssh_target.py and guest.py"])
    for name, content in files.items():
        if b"\r" in content:  # compile() accepts CRLF, but "python3\r" in the shebang cannot start
            return dict(result, exit_code=1, evidence=["UPGRADE_REJECTED: " + name + " has CR line endings"])
        compile(content, name, "exec")  # never install an entry that cannot start
    installed = {"ssh_target.py": ENTRY, "guest.py": LIB / "guest.py"}
    if all(path.is_file() and path.read_bytes() == files[name] for name, path in installed.items()):
        return dict(result, exit_code=0, evidence=["UPGRADE_UNCHANGED: installed entry already matches"])
    if any(unit_active(unit_status(p.name[:-len(".running")])) for p in STATE.glob("*.running")):
        return dict(result, exit_code=75, state="DEFERRED", evidence=["Upgrade deferred until running operations finish"])
    for name, path in installed.items():
        fd, temp = tempfile.mkstemp(dir=path.parent, prefix=".upgrade-")
        with os.fdopen(fd, "wb") as out:
            out.write(files[name])
        os.chmod(temp, 0o755 if name == "ssh_target.py" else 0o644)
        os.replace(temp, path)
    return dict(result, exit_code=0, evidence=["UPGRADE_PASS: entry and guest replaced; service data retained"])

def verify_source(data, config):
    # Deployment authorization comes from the enrolled SSH key and active SERVICE
    # request. Validate archive structure against the configured product source
    # paths, not a per-version administrator manifest.
    sys.path.insert(0, str(LIB))
    from guest import service_settings, validate_archive
    with validate_archive(data, service_settings(config)["source_paths"]):
        pass

def atomic_record(path, value):
    import tempfile
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd,"w") as out:
            json.dump(value,out)
            out.flush()
            os.fsync(out.fileno())
        os.replace(name,path)
    finally:
        if os.path.exists(name):os.unlink(name)


def read_source(job):
    return (STATE / (job + ".source")).read_bytes()


def unit_name(job):
    if not re.fullmatch(r"[0-9a-f]{32}",job):
        raise ValueError("invalid job ID")
    return "ai-team-service-job-" + job + ".service"


def unit_status(job):
    proc = subprocess.run(["systemctl","show",unit_name(job),
                           "--property=LoadState","--property=ActiveState","--property=Result"],
                          capture_output=True,text=True,timeout=15)
    values = dict(line.split("=",1) for line in proc.stdout.splitlines() if "=" in line)
    if proc.returncode != 0 and values.get("LoadState") != "not-found":
        return None
    return values


def spawn_worker(text, job):
    # Test seam: mock this function; production always creates a root system unit.
    proc = subprocess.run(["systemd-run","--quiet","--unit="+unit_name(job),
            "--property=KillMode=control-group","--property=TimeoutStopSec=30s",
            "--property=RuntimeMaxSec=7000s",
            # An OOM kill must stop only the offending process; the worker still has to write the receipt.
            "--property=OOMPolicy=continue",
            "--property=ExecStopPost=/usr/bin/python3 "+str(LIB/"guest.py")+" cancel-build "+job,
            "/usr/bin/python3",str(Path(__file__).resolve()),"--worker",text],
            stdin=subprocess.DEVNULL,capture_output=True,timeout=20)
    if proc.returncode:
        raise OSError("systemd job launch not confirmed")


def unit_active(status):
    # Unknown systemd state counts as active: never assume a worker is gone without evidence.
    return status is None or status.get("ActiveState") in {"active","activating","deactivating"}


def read_artifact(job, digest, config):
    """Read-only: the bytes of one file listed in a successful exec receipt of this target. Nothing else is reachable."""
    if not sandbox(config):
        raise ValueError("SANDBOX_NOT_ENABLED: artifacts exist only on sandbox targets")
    record = STATE / (job + ".json")
    result = json.loads(record.read_text())
    if (result.get("action") != "exec" or result.get("target") != config["target"] or result.get("exit_code") != 0
            or not isinstance(result.get("artifacts"), list)):
        raise ValueError("no artifacts for this job")
    sys.path.insert(0, str(LIB))
    import guest
    return guest.read_artifact(guest.artifact_directory(config["target"], job), result["artifacts"], digest)


def worker_died(job, status, config):
    """The unit stopped without a receipt (e.g. killed with its job): report a definite failure instead of waiting forever."""
    accepted = STATE / (job+".request")
    action, _, digest = request(accepted.read_text(), config["target"])
    evidence = ["Target worker stopped without a receipt; systemd result=" + str(status.get("Result"))
                + "; service data retained; inspect the target and run a new operation"]
    if action == "exec":
        sys.path.insert(0, str(LIB))
        import guest
        log = guest.SANDBOX_BASE / config["target"] / "runs" / job / "run.log"
        if log.is_file() and not log.is_symlink():
            evidence += guest.declared_evidence(log) + ["EXEC_OUTPUT: " + line for line in guest.output_tail(log)]
    result = fit_evidence(dict(id=job,target=config["target"],action=action,source_sha256=digest,completed=int(time.time()),
                  exit_code=1,state="FAILED",error_kind="WORKER_DIED",evidence=evidence))
    atomic_record(STATE / (job+".json"), result)
    (STATE / (job+".running")).unlink(missing_ok=True)
    return result


def cleanup_build(job):
    proc = subprocess.run(["/usr/bin/python3",str(LIB/"guest.py"),"cancel-build",job],
                          capture_output=True,timeout=35)
    return proc.returncode == 0


def cancellation_fence(job, target):
    """Called under submission.lock after cancellation fenced any delayed same-ID launch."""
    if not any((STATE / (job + ext)).exists() for ext in (".request", ".running", ".json")):
        status = unit_status(job)
        if status and status.get("LoadState") == "not-found" and status.get("ActiveState") == "inactive":
            return dict(id=job, target=target, state="FAILED", exit_code=130,
                        error_kind="CANCELLED_BEFORE_ACCEPTANCE", accepted=False)
    return dict(id=job, target=target, state="UNCERTAIN", exit_code=75, error_kind="CANCELLATION_REQUESTED")


def cancel_job(job, target):
    record = STATE / (job+".json")
    if record.exists():
        result = json.loads(record.read_text())
        if result.get("exit_code") != 75:
            return result
    accepted = STATE / (job+".request")
    (STATE/(job+".cancel")).touch(mode=0o600)
    if not accepted.exists():
        # Fence a delayed same-ID SSH submission even when cancel arrived first.
        return cancellation_fence(job, target)
    action, _, digest = request(accepted.read_text(),target)
    status = None
    cleaned = False
    stopped_code = None
    try:
        proc = subprocess.run(["systemctl","stop",unit_name(job)],capture_output=True,timeout=45)
        stopped_code = proc.returncode
        status = unit_status(job)
    except (OSError,subprocess.SubprocessError):
        pass
    try:
        cleaned = cleanup_build(job)
    except (OSError,subprocess.SubprocessError):
        pass
    # The worker may have completed successfully before stop won the race.
    if record.exists():
        finished = json.loads(record.read_text())
        if finished.get("exit_code") != 75:
            return finished
    stopped = status is not None and (status.get("LoadState")=="not-found" or
                  (stopped_code == 0 and status.get("ActiveState") in {"inactive","failed"}))
    result = dict(id=job,target=target,action=action,source_sha256=digest,completed=int(time.time()),
                  exit_code=130 if stopped and cleaned else 75,state="FAILED" if stopped and cleaned else "UNCERTAIN",
                  error_kind="OPERATION_CANCELLED" if stopped and cleaned else "CANCEL_UNCONFIRMED",
                  evidence=["Cancellation requested for the exact job unit; service data retained"])
    atomic_record(record,result)
    return result


def execute(text):
    import fcntl
    if os.geteuid() != 0:
        raise ValueError("administrator execution required")
    c = json.loads(CONFIG.read_text())
    action, job, digest = request(text, c["target"])
    STATE.mkdir(mode=0o700, parents=True, exist_ok=True)
    # Do not block unrelated status/cancel calls while SSH is uploading an archive.
    data = sys.stdin.buffer.read(MAX_ARCHIVE+1) if action in PAYLOAD_ACTIONS else None
    with (STATE / "submission.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        record = STATE / (job + ".json")
        accepted = STATE / (job + ".request")
        if action == "upgrade":
            return upgrade_entry(job, digest, data, c)
        if action == "cancel":
            return cancel_job(job,c["target"])
        if action == "artifact":
            return read_artifact(job, digest, c)
        if record.exists():
            result = json.loads(record.read_text())
            if action not in {"result", "status"} and (
                    result.get("action") != action or result.get("source_sha256") != digest):
                raise ValueError("request ID reused")
            return result
        if action in {"result","status"}:
            if not accepted.exists() and (STATE/(job+".cancel")).exists():
                return cancellation_fence(job, c["target"])
            if not accepted.exists() and not (STATE/(job+".running")).exists():
                return dict(id=job,target=c["target"],state="UNKNOWN",exit_code=75)
            status = unit_status(job)
            if (status and status.get("LoadState") == "loaded" and not unit_active(status) and accepted.exists()
                    and (STATE/(job+".running")).exists() and not (STATE/(job+".cancel")).exists()):
                return worker_died(job, status, c)
            state = "RUNNING" if status and status.get("ActiveState") in {"active","activating","deactivating"} else "UNCERTAIN"
            if (status and status.get("LoadState")=="not-found" and not (STATE/(job+".running")).exists()
                    and not (STATE/(job+".cancel")).exists()):
                state="UNKNOWN"
            return dict(id=job,target=c["target"],state=state,exit_code=75,
                        error_kind=None if state=="RUNNING" else "WORKER_STATE_UNCERTAIN")
        if accepted.exists():
            if accepted.read_text() != text:
                raise ValueError("request ID reused")
            status = unit_status(job)
            if not status or status.get("LoadState") != "not-found" or (STATE/(job+".running")).exists():
                return dict(id=job,target=c["target"],state="UNCERTAIN" if not status or status.get("ActiveState") not in {"active","activating"} else "RUNNING",exit_code=75)
            # A confirmed absent unit with no worker marker permits same-ID launch retry.
        elif (STATE / (job + ".running")).exists():
            return dict(id=job,target=c["target"],state="UNCERTAIN",exit_code=75)
        if (STATE/(job+".cancel")).exists():
            return dict(id=job,target=c["target"],state="UNCERTAIN",exit_code=75,error_kind="CANCELLATION_REQUESTED")
        if action in {"start", "exec"}:
            try:
                if len(data)>MAX_ARCHIVE or hashlib.sha256(data).hexdigest()!=digest:
                    raise ValueError("archive digest mismatch")
                verify_source(data, c) if action == "start" else verify_exec(data, c)
            except (ValueError, tarfile.TarError) as exc:
                reason = (str(exc) if str(exc).startswith(("SERVICE_CONFIG_REQUIRED:", "SANDBOX_NOT_ENABLED:"))
                          else "Source integrity or format check failed")
                result = dict(id=job,action=action,target=c["target"],source_sha256=digest,
                              completed=int(time.time()),exit_code=1,evidence=[reason[:1400]])
                atomic_record(record,result)
                return result
            (STATE / (job+".source")).write_bytes(data)
            os.chmod(STATE / (job+".source"),0o600)
        accepted.write_text(text);os.chmod(accepted,0o600)
        try:
            spawn_worker(text,job)
        except (OSError,subprocess.SubprocessError):
            return dict(id=job,target=c["target"],state="UNCERTAIN",exit_code=75,error_kind="WORKER_LAUNCH_UNCONFIRMED")
        return dict(id=job,target=c["target"],state="RUNNING",exit_code=75)


def worker(text):
    import fcntl
    if os.geteuid() != 0:
        raise ValueError("administrator execution required")
    c = json.loads(CONFIG.read_text())
    action, job, digest = request(text, c["target"])
    STATE.mkdir(mode=0o700, parents=True, exist_ok=True)
    lockfile = STATE / ("execution.lock" if action in {"prepare","start","repair"} else job+".execution.lock")
    with lockfile.open("a") as guard:
        fcntl.flock(guard, fcntl.LOCK_EX)
        record = STATE / (job+".json")
        if (STATE/(job+".cancel")).exists():
            return dict(id=job,target=c["target"],state="UNCERTAIN",exit_code=75)
        if record.exists():
            cached = json.loads(record.read_text())
            if (cached["target"],cached["action"],cached.get("source_sha256")) != (c["target"],action,digest):
                raise ValueError("request ID reused for different operation")
            # Consume bounded input on replay so SSH stdin cannot hide a broken pipe.
            if action in {"start", "exec"}:
                read_source(job)
            return cached
        running = STATE / (job+".running")
        result = dict(id=job,action=action,target=c["target"],source_sha256=digest,completed=int(time.time()))
        if running.exists():
            result.update(exit_code=75,evidence=["Previous execution interrupted; inspect target before retry; data retained"])
            return result
        with running.open("x") as marker:
            marker.write(action)
        try:
            with tempfile.TemporaryDirectory(prefix="ssh-service-",dir=STATE) as tmp:
                argv=["/usr/bin/python3", str(LIB/"guest.py"),action]
                if action in {"start", "exec"}:
                    data=read_source(job)
                    if len(data)>MAX_ARCHIVE or hashlib.sha256(data).hexdigest()!=digest:
                        raise ValueError("archive size or digest mismatch")
                    verify_source(data, c) if action == "start" else verify_exec(data, c)
                    archive=Path(tmp)/"source.tar";archive.write_bytes(data);argv.append(str(archive))
                log=STATE/(job+".log")
                with log.open("w") as out:
                    os.chmod(log,0o600)
                    proc=subprocess.run(argv,stdout=out,stderr=subprocess.STDOUT,timeout=6900,
                                        env=dict(os.environ,AI_TEAM_OPERATION_ID=job))
                expected={"prepare":"PREPARED:","start":"START_PASS:","health":"HEALTH_PASS:","diagnose":"DIAGNOSIS:","repair":"REPAIR_PASS:","exec":"EXEC_PASS:"}[action]
                with log.open("rb") as source:
                    source.seek(0,2);source.seek(max(0,source.tell()-524288))
                    tail=source.read(524288).decode("utf-8",errors="replace")
                # Declared evidence (guest caps it) is kept apart from the marker tail so long output cannot push it out.
                declared=[line.strip()[:1450] for line in tail.splitlines() if line.startswith(EVIDENCE_MARKERS)]
                lines=[line.strip()[:1450] for line in tail.splitlines()
                       if line.startswith(MARKERS)][-(40 if action == "exec" else 20):]
                if proc.returncode or not any(line.startswith(expected) for line in lines):
                    result.update(exit_code=1,evidence=["Target operation failed; protected target log: "+str(log)] + declared
                                  + [line for line in lines if line.startswith(("DIAGNOSIS:","EXEC_"))])
                else:
                    result.update(exit_code=0,evidence=declared + lines)
                    if action == "exec":
                        try:
                            sys.path.insert(0, str(LIB))
                            import guest
                            manifest = guest.artifact_manifest(guest.artifact_directory(c["target"], job))
                        except (OSError, ValueError):
                            manifest = []
                        if manifest:
                            result["artifacts"] = manifest
                fit_evidence(result)
        except subprocess.TimeoutExpired:
            result.update(exit_code=75,evidence=["Target operation timed out; inspect target; data retained"])
            result["state"] = "UNCERTAIN"
            result["error_kind"] = "REMOTE_TIMEOUT"
            atomic_record(record,result)
            try:
                result["build_cleanup"] = "CONFIRMED" if cleanup_build(job) else "UNCERTAIN"
            except (OSError,subprocess.SubprocessError):
                result["build_cleanup"] = "UNCERTAIN"
            atomic_record(record,result)
            return result
        except (ValueError,OSError,KeyError,tarfile.TarError):
            result.update(exit_code=1,evidence=["Source archive integrity, format or target setup check failed; data retained"])
        result["completed"]=int(time.time())
        atomic_record(record,result)
        running.unlink()
        return result

if __name__ == "__main__":
    try:
        if len(sys.argv)==3 and sys.argv[1]=="--worker":
            worker(sys.argv[2])
            sys.exit(0)
        if len(sys.argv)!=2:
            raise ValueError("one forced SSH request required")
        reply = execute(sys.argv[1])
        if isinstance(reply, bytes):
            sys.stdout.buffer.write(reply)
            sys.stdout.flush()
        else:
            print(json.dumps(reply))
    except Exception:
        print("RESTRICTED_SSH_ENTRY_REJECTED",file=sys.stderr)
        sys.exit(1)
