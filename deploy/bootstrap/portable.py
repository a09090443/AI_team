"""Per-instance SQLite snapshots, isolated recovery and read-only evidence replay."""
import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import tempfile
import zipfile
import zlib

from artifacts import Store, digest, publish, read, sync
from database import check, checksum, sqlite, validate

BLOCK = 65536
HEX = r"[0-9a-f]{64}"


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode()


def vault(directory, scope, create=False):
    check(re.fullmatch(r"[A-Za-z0-9_-]{1,64}", scope), "invalid instance")
    root = Store(directory, create).root
    if create and not any(root.iterdir()):
        publish(root / "instance", scope.encode())
    check(read(root / "instance") == scope.encode(), "wrong instance")
    return root


def pack(root, path):
    parts = []
    with path.open("rb") as f:
        while block := f.read(BLOCK):
            compressed = zlib.compress(block)
            key = digest(compressed)
            publish(root / key, compressed, reuse=True)
            parts.append(key)
    return dict(parts=parts, sha256=checksum(path))


def unpack(root, item, path):
    with path.open("xb") as out:
        for key in item["parts"]:
            check(re.fullmatch(HEX, key), "invalid block")
            data = read(root / key)
            check(digest(data) == key, "damaged block")
            decoder = zlib.decompressobj()
            block = decoder.decompress(data, BLOCK + 1)
            check(len(block) <= BLOCK and decoder.eof and not decoder.unused_data, "invalid stream")
            out.write(block)
        out.flush()
        os.fsync(out.fileno())
    check(checksum(path) == item["sha256"], "invalid restored file")


def logs(receipt):
    for name in ("fileComparison", "jsonAdditionsComparison"):
        if receipt.get(name):
            yield receipt[name]
    yield from receipt.get("commands") or []


def backup(home, directory, scope):
    home = Path(home).absolute()
    check(home.resolve(strict=True) == home, "invalid home")
    root = vault(directory, scope, True)
    check(not root.is_relative_to(home) and not home.is_relative_to(root), "overlapping paths")
    publish(root / "origin", digest(os.fsencode(home)).encode(), reuse=True)
    manifest = dict(version=1, instance=scope, logs={}, missing=0)
    with tempfile.TemporaryDirectory(dir=root) as tmp:
        path = Path(tmp) / "copy.db"
        with contextlib.closing(sqlite(home / "ai-team.db")) as src, \
                contextlib.closing(sqlite3.connect(path)) as db:
            src.backup(db)
            validate(db)
            rows = db.execute("""SELECT DISTINCT f.task_id,f.data FROM flow_run f
                JOIN experience_job j ON f.task_id=j.task_id JOIN experience_source s ON j.job=s.job""")
            for task, raw in rows:
                receipt = json.loads(raw).get("independentEvidence") or {}
                for log in logs(receipt):
                    file = Path(log.get("log") or "")
                    key = log.get("sha256", "")
                    if not (re.fullmatch("[0-9]+", task) and re.fullmatch(HEX, key)
                            and file.is_relative_to(home / "verification-runs" / task)
                            and file.resolve() == file and file.is_file()
                            and file.stat().st_nlink == 1 and checksum(file) == key):
                        manifest["missing"] += 1
                        continue
                    if key not in manifest["logs"]:
                        item = pack(root, file)
                        check(item["sha256"] == key, "log changed")
                        manifest["logs"][key] = item
        manifest["database"] = pack(root, path)
        unpack(root, manifest["database"], Path(tmp) / "proof.db")
    blob = encode(manifest)
    pin = digest(blob)
    publish(root / (pin + ".json"), blob, reuse=True)
    return dict(pin=pin, logs=len(manifest["logs"]), missing=manifest["missing"])


def restore(directory, scope, pin, parent, target=None):
    root = vault(directory, scope)
    check(re.fullmatch(HEX, pin), "invalid snapshot")
    blob = read(root / (pin + ".json"))
    check(digest(blob) == pin, "damaged manifest")
    plan = json.loads(blob)
    check(plan["version"] == 1 and plan["instance"] == scope, "wrong snapshot")
    parent = Path(parent).absolute()
    check(parent.resolve(strict=True) == parent and not parent.is_relative_to(root), "invalid destination")
    dest = Path(tempfile.mkdtemp(prefix="restore-", dir=parent))
    try:
        db_path = dest / "ai-team.db"
        unpack(root, plan["database"], db_path)
        folder = dest / "verification-runs"
        folder.mkdir(mode=0o700)
        for key, item in plan["logs"].items():
            check(re.fullmatch(HEX, key) and item["sha256"] == key, "invalid log")
            unpack(root, item, folder / key)
        sync(folder)
        with contextlib.closing(sqlite(db_path)) as db:
            tables = validate(db)
            report = dict(pin=pin, instance=scope, tables=len(tables),
                          missing=plan["missing"], experience=audit(db, dest, target))
        publish(dest / "report.json", encode(report))
        sync(parent)
        return dest, report
    except BaseException:
        shutil.rmtree(dest)
        raise


def prepare_verifier(tmp, target):
    jar = Path(target["jar"])
    check(jar.is_absolute() and jar.resolve() == jar and checksum(jar) == target["jarSha256"],
          "untrusted application")
    libs = tmp / "lib"
    libs.mkdir()
    with zipfile.ZipFile(jar) as app:
        for name in app.namelist():
            path = Path(name)
            if name.endswith("/") or ".." in path.parts:
                continue
            if name.startswith("BOOT-INF/classes/") and name.endswith(".class"):
                out = tmp / path.relative_to("BOOT-INF/classes")
            elif name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                out = libs / path.name
            else:
                continue
            out.parent.mkdir(parents=True, exist_ok=True)
            with app.open(name) as src, out.open("xb") as dst:
                shutil.copyfileobj(src, dst)
    cp = str(tmp) + os.pathsep + str(libs / "*")
    call(["javac", "-proc:none", "-cp", cp, "-d", str(tmp),
          str(Path(__file__).resolve().with_name("PortableEvidence.java"))], tmp)
    return ["java", "-Xmx384m", "-cp", cp, "PortableEvidence"]


def call(cmd, tmp, data=None):
    env = dict(PATH="/usr/bin:/bin", HOME=str(tmp), LANG="C.UTF-8",
               GIT_TERMINAL_PROMPT="0", GIT_NO_LAZY_FETCH="1", GIT_CONFIG_NOSYSTEM="1")
    subprocess.run(cmd, cwd=tmp, input=data, stdout=subprocess.DEVNULL,
                   stderr=subprocess.DEVNULL, env=env, timeout=120, check=True)


def compatible(old, live):
    current = dict(live)
    if old.get("autoLearningRounds") is None:
        current.pop("autoLearningRounds", None)
        old = {k: v for k, v in old.items() if k != "autoLearningRounds"}
    return old == current and live.get("enabled") is True and live.get("retrieval") is True


def replay(row, target, dest, cmd, tmp):
    task, state, channel, project, job_state, evidence, review, raw, key = row
    flow = json.loads(raw)
    snapshot = flow["snapshot"]
    old = snapshot["definition"]["experienceMemory"]
    live = target["policy"]
    if (channel != target["channel"] or snapshot["repository"] != target["repository"]
            or project != live["projectId"] or not compatible(old, live)
            or digest("\n".join((project, target["repository"], channel)).encode()) != key):
        return "SCOPE_OR_POLICY"
    receipt = flow["independentEvidence"]
    audit_row = json.loads(review)
    head = flow["publishedHead"]
    if not (state == "COMPLETED" and job_state == "DONE"
            and audit_row["decision"] == "VERIFIED"
            and audit_row["extractSession"] and audit_row["verifySession"]
            and audit_row["extractSession"] != audit_row["verifySession"]
            and audit_row["extractor"] == old["extractorRole"]
            and audit_row["verifier"] == old["verifierRole"]
            and audit_row["head"] == head == receipt["head"]
            and re.fullmatch("[a-f0-9]{40,64}", head)
            and audit_row["configuration"] == snapshot["revision"] == receipt["configuration"]
            and receipt["taskId"] == task and receipt["baseline"] == flow["baselineRevision"]
            and digest(encode(receipt)) == evidence):
        return "SOURCE_MISMATCH"
    for item in logs(receipt):
        sha = item["sha256"]
        if (not re.fullmatch(HEX, sha) or not (dest / "verification-runs" / sha).is_file()
                or checksum(dest / "verification-runs" / sha) != sha):
            return "MISSING_LOG"
        item["log"] = str(dest / "verification-runs" / sha)
    repo = Path(target["checkout"])
    check(repo.is_absolute() and repo.resolve() == repo and repo.is_dir(), "invalid checkout")
    git = ["git", "-C", str(repo)]
    try:
        call(git + ["merge-base", "--is-ancestor", head, "HEAD"], tmp)
    except subprocess.CalledProcessError:
        return "HISTORY_CHANGED"
    try:
        call(cmd + [str(dest), str(repo)], tmp, encode(flow))
    except subprocess.CalledProcessError:
        return "REPLAY_FAILED"
    # Historical proof is insufficient when the new checkout changed its inputs.
    paths = []
    if receipt.get("docOnlyChanges") is not None:
        paths.extend(receipt["docOnlyChanges"])
        paths.extend(f["path"] for f in (receipt.get("fileComparison") or {}).get("files", []))
    try:
        call(git + ["--literal-pathspecs", "diff", "--no-ext-diff", "--quiet",
                    head, "HEAD", "--", *paths], tmp)
    except subprocess.CalledProcessError:
        return "INPUT_CHANGED"
    return "EVIDENCE_VALID"


def audit(db, dest, target):
    results = []
    with tempfile.TemporaryDirectory(dir=dest) as scratch:
        tmp = Path(scratch)
        cmd = None
        for ident, key, revision, state, body in db.execute(
                "SELECT id,project,revision,state,content FROM experience ORDER BY id"):
            item = dict(id=ident, revision=revision, status="NO_TARGET")
            results.append(item)
            if state != "VERIFIED":
                item["status"] = "NOT_VERIFIED"
                continue
            if digest((key + "\n" + body).encode()) != ident:
                item["status"] = "CONTENT_CHANGED"
                continue
            if db.execute("""SELECT 1 FROM experience_usage u LEFT JOIN task t ON u.task_id=t.id
                    WHERE u.project=? AND u.experience_id=? AND u.revision=?
                    AND (u.decision='CONTRADICTED' OR
                    (u.decision IN ('APPLIED','ADAPTED') AND t.state='FAILED'))""",
                          (key, ident, revision)).fetchone():
                item["status"] = "CONFLICT"
                continue
            if target is None:
                continue
            sources = db.execute("""SELECT t.id,t.state,t.slack_channel,j.project,j.state,
                    s.evidence,s.review,f.data,e.project FROM experience_source s
                    JOIN experience e ON s.experience_id=e.id
                    JOIN experience_job j ON s.job=j.job JOIN task t ON t.id=j.task_id
                    JOIN flow_run f ON f.task_id=t.id WHERE e.id=? ORDER BY j.job""", (ident,))
            item["status"] = "NO_SOURCE"
            for row in sources:
                if cmd is None:
                    cmd = prepare_verifier(tmp, target)
                try:
                    item["status"] = replay(row, target, dest, cmd, tmp)
                except (KeyError, TypeError, ValueError, OSError, subprocess.TimeoutExpired):
                    item["status"] = "INCOMPLETE"
                if item["status"] == "EVIDENCE_VALID":
                    break
    return results


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument("vault", type=Path)
    parser.add_argument("instance")
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("backup").add_argument("home", type=Path)
    restore_cmd = sub.add_parser("restore")
    restore_cmd.add_argument("pin")
    restore_cmd.add_argument("parent", type=Path)
    restore_cmd.add_argument("--target", type=Path)
    args = parser.parse_args()
    if args.action == "backup":
        print(json.dumps(backup(args.home, args.vault, args.instance)))
    else:
        target = json.loads(read(args.target)) if args.target else None
        dest, report = restore(args.vault, args.instance, args.pin, args.parent, target)
        print(json.dumps(dict(directory=str(dest), **report)))
