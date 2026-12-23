"""Hourly Linux volume observations and narrow, receipt-based scratch recovery."""
import argparse
import fcntl
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import stat
import tempfile
import time

from workdir import check_idle, identity, verify


def private(path):
    identity(path)
    if path.resolve() != path or path.stat().st_mode & 0o077:
        raise ValueError("private directory required")


def check_references(work):
    # Trusted jobs also promise no detached workers or later reuse of work/.
    for p in Path("/proc").glob("[0-9]*"):
        try:
            if p.stat().st_uid != os.getuid():
                continue
            for link in (p / "cwd", p / "exe", *(p / "fd").iterdir()):
                try:
                    target = Path(os.readlink(link))
                except FileNotFoundError:
                    continue
                if target == work or work in target.parents:
                    raise ValueError("scratch in use")
        except PermissionError:
            # procfs can hide unrelated processes (e.g. user manager, PAM).
            # Session liveness above is mandatory even for hidden descriptors.
            continue
        except (FileNotFoundError, ProcessLookupError):
            continue


def inspect_job(root, now, apply, age):
    private(root)
    work, evidence = root / "work", root / "evidence"
    path = root / "events.jsonl"
    info = path.lstat()
    if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
            or info.st_nlink != 1 or info.st_size > 65536):
        return "blocked"
    with open(path, "a+", opener=lambda p, flags: os.open(
            p, (flags & ~os.O_CREAT) | os.O_NOFOLLOW)) as log:
        fcntl.flock(log, fcntl.LOCK_EX | fcntl.LOCK_NB)
        log.seek(0)
        events = [json.loads(line) for line in log]
        last = events[-1]
        if last["state"] != "VERIFIED":
            return "retained"
        if now - last["time"] < age:
            return "waiting"
        if ([row["state"] for row in events] not in (
                ["RUNNING", "STARTED", "VERIFIED"], ["RUNNING", "SEEDED", "STARTED", "VERIFIED"])
                or not root.name.startswith(events[0]["purpose"] + "-")
                or last["exit"] != 0 or last["session"] != events[-2]["session"]
                or [list(identity(d)) for d in (root, work, evidence)] != last["directories"]
                or not os.path.samestat(info, os.fstat(log.fileno()))
                or not shutil.rmtree.avoids_symlink_attacks):
            return "blocked"
        check_idle(work, last["session"])
        def fail(error):
            raise error
        for folder, dirs, files in os.walk(work, onerror=fail):
            for entry in [Path(folder)] + [Path(folder, f) for f in dirs + files]:
                item = entry.lstat()
                if (item.st_ctime_ns > last["verified_ns"] or item.st_dev != info.st_dev
                        or item.st_uid != os.getuid()
                        or not (stat.S_ISDIR(item.st_mode) or
                                stat.S_ISREG(item.st_mode) and item.st_nlink == 1)):
                    return "blocked"
                if stat.S_ISREG(item.st_mode):
                    # Kernel check also covers readers hidden by procfs / namespaces.
                    # The job contract forbids reopening released scratch.
                    fd = os.open(entry, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
                    try:
                        if not os.path.samestat(item, os.fstat(fd)):
                            return "blocked"
                        fcntl.fcntl(fd, fcntl.F_SETLEASE, fcntl.F_WRLCK)
                        fcntl.fcntl(fd, fcntl.F_SETLEASE, fcntl.F_UNLCK)
                    except BlockingIOError:
                        return "blocked"
                    finally:
                        os.close(fd)
        verify(evidence)
        if hashlib.sha256((evidence / "SHA256SUMS").read_bytes()).hexdigest() != last["receipt"]:
            return "blocked"
        check_references(work)
        if not apply:
            return "eligible"

        def record(state, **fields):
            log.write(json.dumps(dict(time=int(time.time()), state=state, guard=True, **fields)) + "\n")
            log.flush()
            os.fsync(log.fileno())

        if not os.path.samestat(info, path.lstat()) or list(identity(work)) != last["directories"][1]:
            return "blocked"
        free = shutil.disk_usage(root).free
        record("RECLAIMING")
        shutil.rmtree(work)
        record("RECLAIMED", free_bytes_delta=shutil.disk_usage(root).free - free)
        return "reclaimed"


def sample(home, apply=False, warn=80):
    jobs = home / ".ai-team-jobs"
    private(jobs)
    now = int(time.time())
    volume = os.statvfs(jobs)
    used = volume.f_blocks - volume.f_bfree
    percent = math.ceil(100 * used / (used + volume.f_bavail))
    level = "critical" if percent >= 90 else "warning" if percent >= warn else "normal"
    counts = dict(retained=0, blocked=0, eligible=0, waiting=0, reclaimed=0, busy=0)
    for root in jobs.iterdir():
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,64}-[a-z0-9_]{8}", root.name):
            continue
        try:
            private(root)
            if not os.path.lexists(root / "work"):
                continue
            state = inspect_job(root, now, apply and counts["reclaimed"] < 10,
                                3600 if percent >= warn else 86400)
        except BlockingIOError:
            state = "busy"
        except (OSError, ValueError, TypeError, IndexError, KeyError, OverflowError):
            state = "blocked"
        counts[state] += 1
    return dict(time=now, percent=percent, level=level, apply=apply,
                available_before=volume.f_bavail * volume.f_frsize,
                available_after=shutil.disk_usage(jobs).free, **counts)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("--warn", type=int, default=80)
    args = parser.parse_args()
    if not 1 <= args.warn <= 90:
        parser.error("expected 1..90")
    os.umask(0o077)
    home = Path.home()
    jobs = home / ".ai-team-jobs"
    jobs.mkdir(mode=0o700, exist_ok=True)
    private(jobs)
    lock = os.open(jobs, os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        row = sample(home, args.apply, args.warn)
        if args.apply:
            history = jobs / "capacity.json"
            rows = []
            if history.exists():
                if history.is_symlink() or history.stat().st_size > 1048576:
                    raise ValueError("invalid history")
                rows = json.loads(history.read_text())
            rows = rows[-719:]
            if rows:
                row["delta"] = row["available_after"] - rows[-1]["available_after"]
            with tempfile.NamedTemporaryFile(mode="w", dir=jobs, delete=False) as out:
                json.dump(rows + [row], out)
                out.flush()
                os.fsync(out.fileno())
            os.replace(out.name, history)
        if row["level"] != "normal" or row["blocked"]:
            import syslog
            syslog.syslog(syslog.LOG_WARNING, json.dumps(row))
        print(json.dumps(row))
    finally:
        os.close(lock)


if __name__ == "__main__":
    main()
