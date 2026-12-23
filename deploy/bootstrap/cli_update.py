"""Stage pinned CLI versions and switch a drained Linux installation atomically."""
import argparse
import ctypes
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
import urllib.request


PACKAGES = {"claude": "@anthropic-ai/claude-code", "codex": "@openai/codex",
            "opencode": "opencode-ai"}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def checksum(path, algorithm="sha256"):
    h = hashlib.new(algorithm)
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def fingerprint(root):
    require(root.resolve(strict=True) == root, "unexpected link")
    h = hashlib.sha256()
    for path in [root, *sorted(root.rglob("*"))]:
        info = path.lstat()
        require(info.st_uid == os.getuid() and not path.is_symlink()
                and (path.is_file() or path.is_dir()), "unexpected package entry")
        row = [str(path.relative_to(root)), info.st_mode, checksum(path) if path.is_file() else None]
        h.update(json.dumps(row).encode() + b"\n")
    return h.hexdigest()


def exchange(a, b):
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.renameat2(-100, os.fsencode(a), -100, os.fsencode(b), 2):
        raise OSError(ctypes.get_errno(), "atomic exchange failed")


def sync_parents(a, b):
    for parent in (a.parent, b.parent):
        fd = os.open(parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def private(path):
    path.mkdir(mode=0o700, exist_ok=True)
    info = path.lstat()
    require(path.resolve() == path and stat.S_ISDIR(info.st_mode)
            and info.st_uid == os.getuid() and not info.st_mode & 0o077, "private directory required")
    return path


def isolated(home):
    return dict(PATH=os.environ["PATH"], HOME=str(home), LANG="C.UTF-8",
                DISABLE_AUTOUPDATER="1", OPENCODE_DISABLE_AUTOUPDATE="1")


class Manager:
    def __init__(self, name):
        self.name = name
        self.root = private(private(Path.home() / ".ai-team-cli") / name)
        self.package = PACKAGES.get(name)
        self.bin = Path.home() / (".local/node/bin" if self.package else ".local/bin") / name
        self.live = (Path.home() / ".local/node/lib/node_modules" / self.package
                     if self.package else self.bin)
        self.entry = self.bin.resolve(strict=True).relative_to(self.live)
        require(self.live.resolve() == self.live and self.bin.resolve().is_file(), "unsupported installation")
        self.log = self.root / "history.jsonl"

    def record(self, action, **values):
        row = dict(time=int(time.time()), action=action, cli=self.name, **values)
        with self.log.open("a") as log:
            log.write(json.dumps(row) + "\n")
            log.flush()
            os.fsync(log.fileno())
        print(json.dumps(row), flush=True)

    def version(self, path):
        exe = path / self.entry
        require(exe.resolve(strict=True) == exe, "entry changed")
        with tempfile.TemporaryDirectory(dir=self.root) as tmp:
            result = subprocess.run([exe, "--version"], cwd=tmp, env=isolated(tmp),
                                    stdin=subprocess.DEVNULL, capture_output=True, timeout=30,
                                    check=True, text=True)
        match = re.match(r"^(?:[\w.-]+\s+)?v?(\d+\.\d+\.\d+)(?:\s|$)", result.stdout.strip())
        require(match, "unrecognized version")
        version = match[1]
        if self.package:
            meta = json.loads((path / "package.json").read_text())
            require((meta["name"], meta["version"]) == (self.package, version), "package mismatch")
        return version

    def stage(self, target, url, expected, live):
        with tempfile.TemporaryDirectory(dir=self.root) as tmp:
            work = Path(tmp)
            if self.package:
                subprocess.run(["npm", "install", "--global", "--prefix", tmp, "--prefer-offline",
                                "--cache", str(Path.home() / ".npm"), "--no-audit", "--no-fund",
                                self.package + "@" + target], env=isolated(tmp), cwd=tmp,
                               stdin=subprocess.DEVNULL, timeout=600, check=True)
                path = work / "lib/node_modules" / self.package
                require((work / "bin" / self.name).resolve() == path / self.entry, "entry changed")
            else:
                require(url and url.startswith("https://") and re.fullmatch("[0-9a-f]{128}", expected),
                        "supply HTTPS executable URL and trusted SHA-512")
                path = work / self.name
                with urllib.request.urlopen(url, timeout=60) as response, path.open("xb") as out:
                    require(response.geturl().startswith("https://"), "insecure redirect")
                    shutil.copyfileobj(response, out)
                require(checksum(path, "sha512") == expected, "SHA-512 mismatch")
                path.chmod(0o755)
            fingerprint(path)
            require(self.version(path) == target, "version mismatch")
            key = fingerprint(path)
            slot = self.root / ("slot-" + key)
            require(not os.path.lexists(slot), "slot already occupied")
            self.record("verified", version=target, digest=key)
            path.rename(slot)
            self.record("staged", version=target, digest=key, current=live, slot=slot.name)

    def manage(self, args):
        live = fingerprint(self.live)
        current = self.version(self.live)
        if current == args.version:
            if not self.package and args.sha512:
                require(checksum(self.live, "sha512") == args.sha512, "same version, different digest")
            return self.record("unchanged", version=current, digest=live)
        known = {}
        if self.log.exists():
            for line in self.log.read_text().splitlines():
                row = json.loads(line)
                if row["action"] == "verified":
                    known[row["digest"]] = row["version"]
        for slot in sorted(self.root.glob("slot-*")):
            key = fingerprint(slot)
            require(key in known, "unrecognized or damaged slot")
            if known[key] == args.version:
                break
        else:
            require(args.action == "prepare", "prepare version first")
            return self.stage(args.version, args.url, args.sha512, live)
        if not self.package and args.sha512:
            require(checksum(slot, "sha512") == args.sha512, "cached digest mismatch")
        require(self.version(slot) == args.version, "cached version mismatch")
        if args.action == "prepare":
            return self.record("cached", version=args.version, digest=key, current=live, slot=slot.name)
        require(args.drained and args.reviewed == key and args.current == live,
                "drain jobs and bind both reviewed digests")
        for proc in Path("/proc").glob("[0-9]*"):
            try:
                if proc.stat().st_uid != os.getuid() or int(proc.name) == os.getpid():
                    continue
                if os.readlink(proc / "exe").startswith(str(self.live)):
                    raise ValueError("CLI in use")
            except (FileNotFoundError, ProcessLookupError, PermissionError):
                continue
        require(fingerprint(self.live) == live and fingerprint(slot) == key, "changed before switch")
        self.record("verified", version=current, digest=live)
        self.record("switching", previous=live, target=key)
        exchange(self.live, slot)
        try:
            sync_parents(self.live, slot)
            require(self.version(self.live) == args.version and fingerprint(self.live) == key
                    and fingerprint(slot) == live, "post-switch verification failed")
        except BaseException:
            exchange(self.live, slot)
            sync_parents(self.live, slot)
            require(self.version(self.live) == current and fingerprint(self.live) == live,
                    "rollback verification failed")
            self.record("reverted", version=current, digest=live)
            raise
        self.record("active", version=args.version, digest=key, previous=live)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["prepare", "switch"])
    parser.add_argument("cli", choices=[*PACKAGES, "agy"])
    parser.add_argument("version")
    parser.add_argument("--url")
    parser.add_argument("--sha512", default="")
    parser.add_argument("--current")
    parser.add_argument("--reviewed")
    parser.add_argument("--drained", action="store_true")
    args = parser.parse_args()
    require(re.fullmatch(r"\d+\.\d+\.\d+", args.version), "explicit stable version required")
    os.umask(0o077)
    manager = Manager(args.cli)
    with (manager.root / "update.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            manager.manage(args)
        except Exception as exc:
            manager.record("failed", version=args.version, error=type(exc).__name__)
            raise SystemExit("CLI update failed: " + type(exc).__name__) from None


if __name__ == "__main__":
    main()
