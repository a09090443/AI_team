"""Run a trusted, synchronous maintenance job in a fresh private scratch directory."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
import time


def identity(path):
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
        raise ValueError("directory replaced")
    return info.st_dev, info.st_ino


def verify(evidence):
    # Only direct children of the durable evidence directory can authorize release.
    receipt = evidence / "SHA256SUMS"
    if not stat.S_ISREG(receipt.lstat().st_mode):
        raise ValueError("invalid receipt")
    lines = receipt.read_text().splitlines()
    if not lines:
        raise ValueError("empty receipt")
    for line in lines:
        item = re.fullmatch(r"([0-9a-f]{64})  ([a-zA-Z0-9][a-zA-Z0-9_.-]*)", line)
        if not item:
            raise ValueError("invalid receipt entry")
        artifact = evidence / item[2]
        info = artifact.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or not info.st_size:
            raise ValueError("invalid evidence")
        digest = hashlib.sha256()
        with artifact.open("rb") as stream:
            for chunk in iter(lambda: stream.read(1048576), b""):
                digest.update(chunk)
        if digest.hexdigest() != item[1]:
            raise ValueError("evidence mismatch")


def check_idle(work, session):
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        mount = Path(re.sub(r"\\([0-7]{3})", lambda m: chr(int(m[1], 8)), line.split()[4]))
        if work == mount or work in mount.parents:
            raise ValueError("mounted scratch")
    for proc in Path("/proc").glob("[0-9]*"):
        try:
            if os.getsid(int(proc.name)) == session:
                raise ValueError("job still running")
        except (FileNotFoundError, ProcessLookupError):
            continue


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--defer-cleanup", action="store_true")
    parser.add_argument("--seed", nargs=2, metavar=("POOL", "PIN"))
    parser.add_argument("purpose")
    parser.add_argument("command", nargs="+")
    args = parser.parse_args()
    if not re.fullmatch("[A-Za-z0-9_-]{1,64}", args.purpose):
        parser.error("invalid purpose")
    os.umask(0o077)
    parent = Path.home() / ".ai-team-jobs"
    parent.mkdir(mode=0o700, exist_ok=True)
    identity(parent)
    if parent.stat().st_mode & 0o077:
        parser.error("private directory required")
    root = Path(tempfile.mkdtemp(prefix=args.purpose + "-", dir=str(parent.resolve())))
    work, evidence = root / "work", root / "evidence"
    work.mkdir()
    evidence.mkdir()
    dirs = (root, work, evidence)
    original = list(map(identity, dirs))
    print("JOB", root, flush=True)
    with (root / "events.jsonl").open("x") as events:
        fcntl.flock(events, fcntl.LOCK_EX)
        def record(state, **details):
            events.write(json.dumps(dict(time=int(time.time()), state=state, **details)) + "\n")
            events.flush()
            os.fsync(events.fileno())

        record("RUNNING", purpose=args.purpose)
        try:
            if args.seed:
                from dependency_pool import Pool
                pool, pin = args.seed
                Pool(pool).seed(pin, work / "dependencies")
                record("SEEDED", pin=pin)
            with subprocess.Popen(args.command, start_new_session=True,
                                  env=dict(os.environ, AI_TEAM_SCRATCH=str(work),
                                           AI_TEAM_EVIDENCE=str(evidence))) as job:
                record("STARTED", session=job.pid)
                code = job.wait()
            if code:
                record("RETAINED", exit=code)
                return code if code > 0 else 128 - code
            if original != list(map(identity, dirs)) or root.resolve() != root:
                raise ValueError("directory changed")
            verify(evidence)
            check_idle(work, job.pid)
            if not shutil.rmtree.avoids_symlink_attacks:
                raise ValueError("unsafe platform")
            record("VERIFIED", exit=0, directories=original, session=job.pid, verified_ns=time.time_ns(),
                   receipt=hashlib.sha256((evidence / "SHA256SUMS").read_bytes()).hexdigest())
            if args.defer_cleanup:
                return 0
            free = shutil.disk_usage(root).free
            shutil.rmtree(work)
            record("RECLAIMED", free_bytes_delta=shutil.disk_usage(root).free - free)
            return 0
        except (OSError, ValueError, KeyboardInterrupt) as exc:
            record("INCOMPLETE", error=type(exc).__name__,
                   reason=str(exc) if isinstance(exc, ValueError) else getattr(exc, "errno", None))
            print("INCOMPLETE", root, exc)
            return 1


if __name__ == "__main__":
    raise SystemExit(main())
