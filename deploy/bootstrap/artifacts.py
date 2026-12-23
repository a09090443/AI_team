"""Lossless content-addressed storage for trusted, completed builds."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import struct
import tempfile
import zipfile


def digest(data):
    return hashlib.sha256(data).hexdigest()


def read(path):
    if not stat.S_ISREG(path.lstat().st_mode):
        raise ValueError("expected a regular file")
    return path.read_bytes()


def publish(path, data, reuse=False):
    # Publish only complete files. Never overwrite an existing output.
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        name = tmp.name
        try:
            tmp.write(data)
            tmp.flush()
            os.fsync(tmp.fileno())
            try:
                os.link(name, path)
            except FileExistsError:
                if not reuse or read(path) != data:
                    raise
        finally:
            os.unlink(name)
    sync(path.parent)


def sync(path):
    fd = os.open(path, os.O_DIRECTORY | os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def chunks(stream):
    # Preserve exact ZIP bytes including timestamps, signatures and the central
    # directory. Align large payloads independently of the surrounding headers.
    stream.seek(0, os.SEEK_END)
    size = stream.tell()
    cuts = {0, size}
    if zipfile.is_zipfile(stream):
        with zipfile.ZipFile(stream) as archive:
            for item in archive.infolist():
                if item.compress_size < 262144:
                    continue
                stream.seek(item.header_offset + 26)
                lengths = struct.unpack("<HH", stream.read(4))
                start = item.header_offset + 30 + sum(lengths)
                end = start + item.compress_size
                if not 0 < start < end <= size:
                    raise ValueError("invalid ZIP offsets")
                cuts.update((start, end))
    stream.seek(0)
    for stop in sorted(cuts):
        while stream.tell() < stop:
            data = stream.read(min(4194304, stop - stream.tell()))
            if not data:
                raise ValueError("short read")
            yield data


class Store:
    def __init__(self, directory, create=False):
        self.root = Path(directory).absolute()
        if create and not self.root.exists():
            self.root.mkdir(mode=0o700)
            sync(self.root.parent)
        info = self.root.lstat()
        if (not stat.S_ISDIR(info.st_mode) or self.root.resolve() != self.root
                or info.st_uid != os.getuid() or info.st_mode & 0o077):
            raise ValueError("store must be a private directory without links")

    def put(self, source):
        path = Path(source).absolute()
        before = path.lstat()
        if not stat.S_ISREG(before.st_mode) or path.resolve() != path or not before.st_size:
            raise ValueError("invalid source")
        parts = []
        whole = hashlib.sha256()
        with path.open("rb") as f:
            for data in chunks(f):
                key = digest(data)
                target = self.root / key
                if not target.exists():
                    publish(target, data, reuse=True)
                whole.update(data)
                parts.append(key)
        after = path.lstat()
        if not os.path.samestat(before, after) or before.st_ctime_ns != after.st_ctime_ns:
            raise ValueError("source changed")
        key = whole.hexdigest()
        publish(self.root / (key + ".json"), json.dumps(parts).encode(), reuse=True)
        self.verify(key)
        return key

    def verify(self, key, output=None):
        if not re.fullmatch("[0-9a-f]{64}", key):
            raise ValueError("invalid artifact digest")
        parts = json.loads(read(self.root / (key + ".json")))
        if not isinstance(parts, list) or not parts:
            raise ValueError("invalid manifest")
        whole = hashlib.sha256()
        for part in parts:
            if not re.fullmatch("[0-9a-f]{64}", part):
                raise ValueError("invalid chunk digest")
            data = read(self.root / part)
            if digest(data) != part:
                raise ValueError("chunk mismatch")
            whole.update(data)
            if output is not None:
                output.write(data)
        if whole.hexdigest() != key:
            raise ValueError("artifact mismatch")

    def restore(self, key, destination):
        dest = Path(destination).absolute()
        if dest.parent.resolve() != dest.parent or self.root in dest.parents:
            raise ValueError("invalid destination")
        with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False) as tmp:
            try:
                self.verify(key, tmp)
                tmp.flush()
                os.fsync(tmp.fileno())
                os.link(tmp.name, dest)
            finally:
                os.unlink(tmp.name)
        sync(dest.parent)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("store", type=Path)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("put").add_argument("source", type=Path)
    commands.add_parser("verify").add_argument("digest")
    restore = commands.add_parser("restore")
    restore.add_argument("digest")
    restore.add_argument("destination", type=Path)
    args = parser.parse_args()
    store = Store(args.store, create=args.command == "put")
    if args.command == "put":
        print(store.put(args.source))
    elif args.command == "verify":
        store.verify(args.digest)
    else:
        store.restore(args.digest, args.destination)
