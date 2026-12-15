"""在既有任務沙箱同步單一 SKILL.md。從任務 repository 根目錄執行。"""
from pathlib import Path
import os
import re
import stat
import subprocess
import sys
import tempfile


def git(*args):
    return subprocess.check_output(["git", "--no-replace-objects", "--literal-pathspecs", *args])


def original(base, path):
    entry = git("ls-tree", "-z", base, "--", str(path))
    if not entry:
        return None
    header, filename = entry[:-1].split(b"\t", 1)
    if filename != os.fsencode(path) or not header.startswith(b"100644 blob "):
        raise ValueError("只接受一般非執行檔")
    blob = header.split()[-1].decode()
    if int(git("cat-file", "-s", blob)) > 64000:
        raise ValueError("技能檔過大")
    return git("cat-file", "blob", blob)


def checked(directory, name):
    if not re.fullmatch(r"[A-Za-z0-9._/-]{1,100}", directory):
        raise ValueError("目錄格式不符")
    if any(part.lower() in {"", ".", "..", ".git"} for part in directory.split("/")):
        raise ValueError("禁止越界")
    path = Path(directory) / name / "SKILL.md"
    if path.resolve() != Path.cwd() / path or any(p.is_symlink() for p in [path, *path.parents]):
        raise ValueError("禁止符號連結")
    if path.exists() and (not stat.S_ISREG(path.stat().st_mode) or path.stat().st_size > 64000):
        raise ValueError("只接受一般技能檔")
    return path


def sync(directory, mirror, name):
    if not re.fullmatch(r"[a-z0-9-]{2,40}", name) or git("rev-parse", "--show-prefix").strip():
        raise ValueError("請在任務根目錄指定有效技能")
    source, target = checked(directory, name), checked(mirror, name)
    a, b = directory.lower() + "/", mirror.lower() + "/"
    if a.startswith(b) or b.startswith(a):
        raise ValueError("來源與鏡像重疊")
    base = git("config", "--local", "--get", "ai-team.base-sha").decode().strip()
    if not re.fullmatch(r"[0-9a-f]{40,64}", base):
        raise ValueError("缺少任務基準")
    old = original(base, target)
    if old is not None and old != original(base, source):
        raise ValueError("基準已有不同副本，保留兩者")
    body = source.read_bytes()
    if not body.strip() or source.stat().st_mode & 0o111:
        raise ValueError("來源不可為空或可執行")
    current = target.read_bytes() if target.exists() else None
    if current == body:
        return
    if current != old:
        raise ValueError("副本有獨立變更，拒絕覆寫")
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as out:
        tmp = Path(out.name)
        out.write(body)
    try:
        checked(mirror, name)
        if current is None:
            os.link(tmp, target)
        else:
            if target.read_bytes() != old:
                raise ValueError("同步時副本已變更")
            os.replace(tmp, target)
    finally:
        tmp.unlink(missing_ok=True)


if __name__ == "__main__":
    sync(*sys.argv[1:])
