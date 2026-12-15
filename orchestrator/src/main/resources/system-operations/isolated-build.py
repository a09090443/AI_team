"""Run a fixed verification command in the systemd unit's private /tmp."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import stat
import subprocess
import sys
import tempfile


def excluded(name):
    return (name in {".git", ".ai-team-ops", ".ssh", ".npmrc", ".netrc", ".pypirc", ".aws"}
            or name == ".env" or name.startswith(".env.") or name.endswith((".pem", ".key")))


def sources(root, tree):
    # Use the original index, including dirty and new inputs, never the copy's Git metadata.
    names = subprocess.check_output(
        ["git", "--no-optional-locks", "--work-tree=" + str(tree), "ls-files",
         "-z", "--cached", "--others", "--exclude-standard"], cwd=root)
    result = {}
    for raw in names.split(b"\0"):
        if not raw:
            continue
        rel = Path(os.fsdecode(raw))
        path = tree / rel
        if any(excluded(part) for part in rel.parts) or not os.path.lexists(path):
            continue
        if path.parent.resolve() != path.parent:
            raise ValueError("source parent is a symlink: " + str(rel))
        mode = path.lstat().st_mode
        if stat.S_ISLNK(mode):
            digest = os.readlink(path)
        elif stat.S_ISREG(mode):
            sha = hashlib.sha256()
            with path.open("rb") as stream:
                for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                    sha.update(chunk)
            digest = sha.digest()
        else:
            raise ValueError("unsupported source type: " + str(rel))
        result[rel] = mode, digest
    return result


def run(root, outputs, argv):
    if not os.statvfs(root).f_flag & os.ST_RDONLY:
        raise RuntimeError("original workspace must be mounted read-only")
    if not shutil.which(argv[0]):
        raise RuntimeError("missing executable: " + argv[0])
    tree = Path(tempfile.mkdtemp(dir="/tmp", prefix="verify-"))
    cwd = tree / Path.cwd().relative_to(root)
    before = sources(root, root)
    # Copy ignored dependencies only under the operation's declared directories.
    inputs = set(before).union(outputs)
    inputs.update(parent for path in list(inputs) for parent in path.parents)

    def omit(directory, names):
        rel = Path(directory).relative_to(root)
        include_all = any(rel.is_relative_to(out) for out in outputs)
        return [name for name in names if excluded(name)
                or (not include_all and rel / name not in inputs)]

    shutil.copytree(root, tree, dirs_exist_ok=True, symlinks=True, ignore=omit)
    if sources(root, tree) != before:
        raise RuntimeError("source snapshot changed during preparation")
    for directory in [cwd, *(tree / p for p in outputs)]:
        if directory.resolve() != directory or not directory.is_relative_to(tree):
            raise ValueError("invalid build path")
        directory.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=directory) as probe:
            (Path(probe) / "probe").write_bytes(b"ok")
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
    print("[isolated-build] preflight passed", flush=True)
    code = subprocess.run(argv, cwd=cwd).returncode
    after = sources(root, tree)
    changed = {p for p in before if before[p] != after.get(p)}
    changed.update(p for p in after.keys() - before.keys()
                   if not any(p.is_relative_to(out) for out in outputs))
    if changed or sources(root, root) != before:
        print("[isolated-build] source mismatch", sorted(map(str, changed))[:10], flush=True)
        return 125
    print("[isolated-build] sources unchanged", flush=True)
    return code if code >= 0 else 128 - code


sys.exit(run(Path(sys.argv[1]), list(map(Path, json.loads(sys.argv[2]))), sys.argv[3:]))
