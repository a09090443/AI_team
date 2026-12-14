"""Offline role recommendations and optional bounded CLI checks for a new overlay."""
import argparse
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile


BINS = {"claude-code": "claude", "codex": "codex"}
POLICIES = ("balanced", "quality", "cost")


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def score(value):
    if type(value) is not int or not 1 <= value <= 5:
        raise ValueError("評分須為 1 到 5 的整數")
    return value


def inventory(catalog):
    available = {}
    for item in catalog["models"]:
        runtime, model = item["runtime"], item["model"]
        key = runtime, model
        if key in available or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._:/-]*", model):
            raise ValueError("模型識別重複或格式有誤")
        score(item["cost"])
        for value in item["skills"].values():
            score(value)
        available[key] = bool(runtime in BINS and shutil.which(BINS[runtime]))
    return available


def project_info(root, markers):
    if not root.is_dir():
        raise ValueError("專案目錄不存在")
    counts = {}
    def abort(error):
        raise error
    for directory, children, files in os.walk(root, onerror=abort):
        children[:] = [d for d in children if not d.startswith(".") and
                       d not in {"node_modules", "target", "build", "dist", "vendor"}]
        for name in set(markers).intersection(files):
            counts[name] = counts.get(name, 0) + 1
    return dict(sorted(counts.items()))


def rank(role_id, role, catalog, complex_project, policy):
    needs = catalog.get("roles", {}).get(role_id, catalog["profiles"].get(role.get("prompt")))
    if not needs:
        return {}, []
    needs = {k: score(v) for k, v in needs.items()}
    choices = []
    for item in catalog["models"]:
        if item["runtime"] != role["runtime"] or item.get("enabled", True) is not True:
            continue
        skills = item["skills"]
        if any(skills.get(k, 0) < v for k, v in needs.items()):
            continue
        quality = sum(skills[k] for k in needs) / len(needs)
        cost = item["cost"]
        weight = 4 if complex_project or max(needs.values()) >= 4 else 2
        priority = {"quality": (-quality, cost), "cost": (cost, -quality),
                    "balanced": (cost - weight * quality, -quality)}[policy]
        choices.append((priority, item["model"] != role.get("model"), item["model"],
                        {"model": item["model"], "cost": cost,
                         "skills": {k: skills[k] for k in needs}}))
    return needs, [entry[-1] for entry in sorted(choices)]


def probe(runtime, model, effort):
    """Challenge is only in a temporary file. Never include project content or log CLI output."""
    nonce = secrets.token_hex(16)
    schema = {"type": "object", "properties": {"answer": {"type": "string"}},
              "required": ["answer"], "additionalProperties": False}
    prompt = "Read challenge.txt in the current directory and return its exact contents in answer."
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        (root / "challenge.txt").write_text(nonce, encoding="ascii")
        if runtime == "claude-code" and not effort:
            cmd = ["claude", "-p", "--model", model, "--permission-mode", "dontAsk",
                   "--tools", "Read", "--allowedTools", "Read", "--strict-mcp-config",
                   "--no-session-persistence", "--output-format", "json", "--json-schema", json.dumps(schema)]
        elif runtime == "codex":
            (root / "schema.json").write_text(json.dumps(schema), encoding="ascii")
            cmd = ["codex", "exec", "--skip-git-repo-check", "--sandbox", "read-only",
                   "--ephemeral", "--model", model, "--output-schema", "schema.json",
                   "--output-last-message", "result.json"]
            if effort:
                if effort not in ("low", "medium", "high", "xhigh"):
                    return False
                cmd.extend(["-c", f'model_reasoning_effort="{effort}"'])
            cmd.append("-")
        else:
            return False
        try:
            result = subprocess.run(cmd, cwd=root, input=prompt.encode(), capture_output=True,
                                    check=True, timeout=90)
            if runtime == "claude-code":
                data = json.loads(result.stdout)
                return data.get("is_error") is False and data.get("structured_output") == {"answer": nonce}
            return load(root / "result.json") == {"answer": nonce}
        except (OSError, subprocess.SubprocessError, ValueError, AttributeError):
            return False


def recommend(team, catalog, project, policy, budget):
    available = inventory(catalog)
    markers = project_info(project, catalog["markers"])
    report = {"source": catalog["source"], "markers": markers, "policy": policy,
              "cliFound": {"/".join(k): v for k, v in available.items()},
              "checks": [], "roles": {}}
    checked = {}
    if not team["roles"]:
        raise ValueError("缺少角色")
    for name, role in team["roles"].items():
        runtime, effort = role["runtime"], role.get("reasoningEffort")
        plans = {}
        for mode in POLICIES:
            needs, plans[mode] = rank(name, role, catalog, sum(markers.values()) > 1, mode)
        detail = report["roles"][name] = dict(runtime=runtime, current=role.get("model"),
                                               reasoningEffort=effort, minimum=needs, plans=plans,
                                               selected=None)
        for item in plans[policy]:
            model = item["model"]
            key = runtime, model, effort
            if not available[runtime, model]:
                continue
            if key not in checked and len(checked) < budget:
                checked[key] = probe(*key)
                report["checks"].append(dict(runtime=runtime, model=model, reasoningEffort=effort,
                                             passed=checked[key]))
            if checked.get(key):
                detail["selected"] = model
                break
        detail["status"] = ("已通過讀檔與結構化輸出" if detail["selected"] else
                            "缺角色需求" if not needs else "無符合門檻的模型" if not plans[policy]
                            else "CLI 不可用" if not available[runtime, plans[policy][0]["model"]]
                            else "未驗證" if not budget else "未通過或預算不足")
    return report


def summary(report):
    print(report["source"])
    print("建置檔", report["markers"] or "未辨識", "策略", report["policy"])
    print("角色 | runtime | 目前 | 平衡 | 品質 | 成本 | 需求下限 | 驗證結果")
    for name, role in report["roles"].items():
        plans = [" > ".join(item["model"] for item in role["plans"][p]) or "—" for p in POLICIES]
        needs = ", ".join(f"{k}≥{v}" for k, v in role["minimum"].items())
        print(name, role["runtime"], role["current"] or "預設", *plans, needs,
              (role["selected"] or "") + role["status"], sep=" | ")
    for check in report["checks"]:
        print(check["runtime"], check["model"], check["reasoningEffort"] or "預設",
              "通過" if check["passed"] else "失敗")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("project", type=Path)
    parser.add_argument("team", type=Path)
    parser.add_argument("--catalog", type=Path, default=Path(__file__).with_name("model-catalog.json"))
    parser.add_argument("--policy", choices=POLICIES, default="balanced")
    parser.add_argument("--verify", type=int, default=0, metavar="MAX_CALLS")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()
    if not 0 <= args.verify <= 20 or (args.output and not args.verify):
        parser.error("驗證上限為 20 次，輸出新配置須指定 --verify 1 到 20")
    if args.output and (args.output.exists() or args.output.is_symlink()):
        parser.error("拒絕覆寫既有檔案")
    try:
        team = load(args.team)
        report = recommend(team, load(args.catalog), args.project, args.policy, args.verify)
        if args.json:
            print(json.dumps(report, ensure_ascii=False, indent=2))
        else:
            summary(report)
        if args.verify and not all(r["selected"] for r in report["roles"].values()):
            return 1
        if args.output:
            for name, result in report["roles"].items():
                team["roles"][name]["model"] = result["selected"]
            with os.fdopen(os.open(args.output, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600),
                           "w", encoding="utf-8") as out:
                json.dump(team, out, ensure_ascii=False, indent=2)
                out.write("\n")
    except (OSError, TypeError, KeyError, AttributeError, ValueError) as error:
        parser.error(f"請檢查團隊、目錄或能力資料格式與權限 ({type(error).__name__})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
