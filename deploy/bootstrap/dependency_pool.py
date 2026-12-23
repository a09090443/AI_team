"""Pin reviewed tool trees and materialize private, independent copies on Linux."""
import argparse
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import tempfile

from artifacts import Store, digest, publish, read, sync


def encode(rows):
    return json.dumps(rows, separators=(",", ":"), ensure_ascii=False).encode()


def inventory(source):
    root = Path(source).absolute()
    if root.resolve(strict=True) != root or not root.is_dir():
        raise ValueError("expected a directory without links")
    rows = []
    def fail(error):
        raise error
    for folder, dirs, files in os.walk(root, onerror=fail):
        for name in dirs + files:
            path = Path(folder, name)
            info = path.lstat()
            if (info.st_dev != root.stat().st_dev or info.st_mode & 0o7000
                    or name.lower() in {".git", ".ssh", ".npmrc", ".env", "env.sh", "team.env",
                                        "settings.xml", "gradle.properties", "auth.json", "credentials"}
                    or name.lower().endswith((".key", ".pem", ".p12", ".jks"))):
                raise ValueError("unsupported entry in tool tree")
            if stat.S_ISREG(info.st_mode) and info.st_nlink == 1:
                h = hashlib.sha256()
                with path.open("rb") as stream:
                    for data in iter(lambda: stream.read(1048576), b""):
                        h.update(data)
                key = h.hexdigest()
            elif stat.S_ISDIR(info.st_mode):
                key = None
            else:
                raise ValueError("links and special files are not supported")
            rows.append([str(path.relative_to(root)), info.st_mode & 0o777, key])
    if not any(key for _, _, key in rows):
        raise ValueError("empty tree")
    return sorted(rows)


def runner_digest(rows):
    # Same byte ordering and filename delimiter as SourceSandbox.digest.
    h = hashlib.sha256()
    for name, _, key in rows:
        if key:
            h.update(name.encode() + b"\0" + bytes.fromhex(key))
    return h.hexdigest()


def check_pin(rows, pin):
    if digest(encode(rows)) != pin:
        raise ValueError("tree does not match approved manifest")


class Pool:
    def __init__(self, directory, create=False):
        self.store = Store(directory, create)

    def put(self, source, pin):
        root = Path(source).absolute()
        if self.store.root.is_relative_to(root) or root.is_relative_to(self.store.root):
            raise ValueError("store and source overlap")
        rows = inventory(root)
        check_pin(rows, pin)
        for name, _, key in rows:
            if key and key != digest(b"") and self.store.put(root / name) != key:
                raise ValueError("source changed")
        publish(self.store.root / (pin + ".tree"), encode(rows), reuse=True)

    def seed(self, pin, destination):
        if not re.fullmatch("[a-f0-9]{64}", pin):
            raise ValueError("invalid manifest digest")
        rows = json.loads(read(self.store.root / (pin + ".tree")))
        check_pin(rows, pin)
        dest = Path(destination).absolute()
        if (os.path.lexists(dest) or dest.parent.resolve(strict=True) != dest.parent
                or dest.is_relative_to(self.store.root)):
            raise ValueError("requires new destination outside pool")
        tmp = Path(tempfile.mkdtemp(dir=dest.parent, prefix=".seed-"))
        try:
            for name, mode, key in rows:
                if Path(name).is_absolute() or ".." in Path(name).parts or not 0 <= mode <= 0o777:
                    raise ValueError("invalid manifest entry")
                path = tmp / name
                if key is None:
                    path.mkdir(mode=0o700)
                elif key == digest(b""):
                    path.touch(exist_ok=False)
                else:
                    self.store.restore(key, path)
            for name, mode, _ in reversed(rows):
                (tmp / name).chmod(mode & 0o777)
            check_pin(inventory(tmp), pin)
            # RENAME_NOREPLACE keeps even an empty concurrent destination intact.
            if ctypes.CDLL(None, use_errno=True).renameat2(-100, os.fsencode(tmp),
                                                         -100, os.fsencode(dest), 1):
                raise OSError(ctypes.get_errno(), "cannot publish private copy")
            tmp = None
            sync(dest.parent)
        finally:
            if tmp is not None:
                shutil.rmtree(tmp)


def main():
    parser = argparse.ArgumentParser()
    actions = parser.add_subparsers(dest="action", required=True)
    actions.add_parser("inspect").add_argument("source", type=Path)
    for operation in ("put", "seed"):
        cmd = actions.add_parser(operation)
        cmd.add_argument("pool", type=Path)
        cmd.add_argument("pin")
        cmd.add_argument("path", type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    if args.action == "inspect":
        rows = inventory(args.source)
        print(json.dumps(dict(pin=digest(encode(rows)), runner=runner_digest(rows), entries=len(rows))))
    elif args.action == "put":
        Pool(args.pool, create=True).put(args.path, args.pin)
    else:
        Pool(args.pool).seed(args.pin, args.path)


if __name__ == "__main__":
    main()
