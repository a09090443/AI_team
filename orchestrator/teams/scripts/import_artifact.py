"""Import a reviewed file from a trusted, read-only staging directory (Linux)."""
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile


def transfer(receipt, output, expected_sha256, expected_kind, limit):
    # All arguments are administrator-controlled fixed operation parameters.
    root = Path.cwd().resolve()
    receipt = Path(receipt)
    target = root / output
    if (not receipt.is_absolute() or receipt.resolve() != receipt or receipt.is_relative_to(root)
            or not receipt.is_file() or receipt.stat().st_size > 8192):
        raise ValueError("untrusted receipt location")
    if (Path(output).is_absolute() or '..' in target.parts or '.git' in target.parts
            or target.resolve() != target or not target.is_relative_to(root) or target == root):
        raise ValueError("invalid destination")
    meta = json.loads(receipt.read_bytes())
    if (meta.get("reviewed") is not True or meta.get("sensitive") is not False
            or meta.get("destination") != output or meta.get("kind") != expected_kind
            or not re.fullmatch(r"[a-zA-Z0-9_-]+[.][a-zA-Z0-9]+", meta["file"])
            or not re.fullmatch("[0-9a-f]{64}", expected_sha256)
            or expected_sha256 != meta["sha256"] or not 0 < limit <= 10485760):
        raise ValueError("unapproved artifact")
    source = receipt.parent / meta["file"]
    if source.is_symlink() or not source.is_file() or source.suffix != target.suffix:
        raise ValueError("invalid source")
    with source.open("rb") as stream:
        data = stream.read(limit + 1)
    if (not 0 < len(data) <= limit or meta["size"] != len(data)
            or hashlib.sha256(data).hexdigest() != expected_sha256):
        raise ValueError("artifact integrity failure")
    # The staging area and type review are independent of the writable workspace.
    if target.exists() and not target.is_file():
        raise ValueError("destination is not a file")
    handle = tempfile.NamedTemporaryFile(dir=target.parent, delete=False)
    temp = Path(handle.name)
    try:
        with handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp, target)
    finally:
        temp.unlink(missing_ok=True)
    print(json.dumps({"sha256": expected_sha256, "size": len(data), "kind": expected_kind}))


if __name__ == "__main__":
    transfer(*sys.argv[1:5], int(sys.argv[5]))
