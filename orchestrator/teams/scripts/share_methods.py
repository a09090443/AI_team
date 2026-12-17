"""Administratively configured, local method exchange. Never exports task content."""
import json
import os
from pathlib import Path
import sqlite3
import sys
import tempfile
import time


def policy(path):
    resources = json.loads(Path(path).read_text(encoding="utf8")).get("resources") or {}
    return resources if resources.get("enabled") is True else {}


def publish(database, source_team, receiver_team, reviewed_templates, destination):
    source = policy(source_team).get("publishedMethods") or {}
    accepted = set(policy(receiver_team).get("acceptedMethods") or [])
    templates = json.loads(Path(reviewed_templates).read_text(encoding="utf8"))
    now = int(time.time())
    bundle = {}
    # Each source approval binds an exact experience id and revision. A conflicting
    # observation invalidates the publication until review of another revision.
    with sqlite3.connect(Path(database).resolve().as_uri() + "?mode=ro", uri=True) as db:
        for ref, method in source.items():
            if method not in accepted or method not in templates:
                continue
            template = templates[method]
            if template.get("approved") is not True or not 0 < len(template["method"]) <= 400:
                continue
            row = db.execute("""
                SELECT created FROM experience e
                WHERE e.id || '@' || e.revision = ? AND e.state='VERIFIED'
                AND EXISTS (SELECT 1 FROM experience_source s WHERE s.experience_id=e.id)
                AND NOT EXISTS (SELECT 1 FROM experience_usage u WHERE u.experience_id=e.id
                    AND u.revision=e.revision AND u.decision='CONTRADICTED')
                """, (ref,)).fetchone()
            if row and row[0] > now - 30 * 86400:
                bundle[method] = {"expires": min(row[0] + 30 * 86400, now + 86400),
                                  "method": template["method"]}
    dest = Path(destination) / "resource-methods.json"
    stream = tempfile.NamedTemporaryFile(dir=dest.parent, delete=False)
    temp = Path(stream.name)
    try:
        with stream:
            stream.write(json.dumps(bundle).encode())
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temp, dest)
    finally:
        temp.unlink(missing_ok=True)
    return len(bundle)


if __name__ == "__main__":
    print(publish(*sys.argv[1:]))
