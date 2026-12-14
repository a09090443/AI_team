#!/usr/bin/env python3
"""Interactive Slack role registration for a trusted Linux instance."""
import argparse
import fcntl
import getpass
import hashlib
import hmac
from http.server import HTTPServer, BaseHTTPRequestHandler
import json
import os
from pathlib import Path
import re
import secrets
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.parse as url
import urllib.request as http
from urllib.error import HTTPError
import warnings


class RegistrationError(Exception):
    pass


def require(ok, message):
    if not ok:
        raise RegistrationError(message)


def hidden(prompt):
    with warnings.catch_warnings():
        warnings.simplefilter("error", getpass.GetPassWarning)
        return getpass.getpass(prompt).strip()


class SlackError(RegistrationError):
    def __init__(self, method, code):
        self.code = code if re.fullmatch("[a-z_]+", code) else ""
        super().__init__(method + " 失敗 " + self.code)


class NoRedirect(http.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def api(method, token=None, **fields):
    headers = {"Content-Type": "application/x-www-form-urlencoded"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = http.Request("https://slack.com/api/" + method, url.urlencode(fields).encode(), headers)
    with http.build_opener(NoRedirect).open(req, timeout=20) as response:
        data = json.load(response)
    if not data.get("ok"):
        error = data.get("error", "")
        raise SlackError(method, error)
    return data


def atomic(path, text):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        try:
            tmp.write(text.encode())
            tmp.flush()
            os.fsync(tmp.fileno())
            os.replace(tmp.name, path)
        finally:
            Path(tmp.name).unlink(missing_ok=True)


def private(path):
    info = path.lstat()
    require(path.is_file() and not path.is_symlink() and info.st_uid == os.getuid()
            and info.st_mode & 0o777 == 0o600, "設定檔須為本人擁有的 600 一般檔案")
    return path.read_text()


def configure(original, keys, values):
    lines = original.splitlines(keepends=True)
    present = []
    for key, value in zip(keys, values):
        matches = [i for i, line in enumerate(lines) if re.search(r"\b" + key + r"\s*=", line)
                   and not line.lstrip().startswith("#")]
        require(len(matches) <= 1, key + " 重複設定")
        new = f"export {key}='{value}'\n"
        if matches:
            i = matches[0]
            m = re.fullmatch(r"""\s*(?:export\s+)?\w+=(?:"([^"]*)"|'([^']*)'|([^\s#]*))\s*(?:#.*)?""", lines[i])
            require(m, key + " 格式不支援")
            present.append(any(m.groups()))
            lines[i] = new
        else:
            present.append(False)
            lines.append("\n" + new)
    require(all(present) or not any(present), "已有部分設定，拒絕覆寫")
    return None if all(present) else "".join(lines)


def callback(path, state):
    parsed = url.urlsplit(path)
    args = url.parse_qs(parsed.query)
    if parsed.path == "/slack/oauth" and args.get("state") == [state]:
        return args.get("code", [""])[0]
    return None


class CallbackServer(HTTPServer):
    def get_request(self):
        conn, address = super().get_request()
        conn.settimeout(5)
        return self.context.wrap_socket(conn, server_side=True), address

    def handle_error(self, request, client_address):
        # Never include OAuth request data in tracebacks.
        pass


def authorize(app, team, server, redirect):
    state = secrets.token_urlsafe(32)

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            code = callback(self.path, state)
            if code is not None:
                server.code = code
            self.send_response(200 if code else 400)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Referrer-Policy", "no-referrer")
            self.end_headers()
            self.wfile.write(b"Return to the registration terminal.")

    server.RequestHandlerClass = Handler
    query = dict(client_id=app["client_id"], scope=",".join(app["scopes"]),
                 state=state, redirect_uri=redirect, team=team)
    print("請在本機瀏覽器授權\nhttps://slack.com/oauth/v2/authorize?" + url.urlencode(query))
    deadline = time.monotonic() + 300
    while not hasattr(server, "code") and time.monotonic() < deadline:
        server.handle_request()
    require(getattr(server, "code", None), "授權取消或逾時")
    result = api("oauth.v2.access", client_id=app["client_id"], client_secret=app["client_secret"],
                 code=server.code, redirect_uri=redirect)
    require(result["team"]["id"] == team and result["app_id"] == app["id"]
            and set(app["scopes"]) <= set(result["scope"].split(",")), "OAuth 工作區、App 或權限不符")
    return result


def verify(result, team, token):
    bot = result["access_token"]
    require(re.fullmatch(r"xoxb-[\w-]+", bot) and (token is None or re.fullmatch(r"xapp-[\w-]+", token)), "Token 格式錯誤")
    identity = api("auth.test", bot)
    require(identity["team_id"] == team and identity["user_id"] == result["bot_user_id"], "Bot 身分不符")
    if token is None:
        return
    import websocket
    socket_url = api("apps.connections.open", token)["url"]
    require(socket_url.startswith("wss://"), "Socket URL 無效")
    ws = websocket.create_connection(socket_url, timeout=10, redirect_limit=0)
    try:
        hello = json.loads(ws.recv())
        require(hello["type"] == "hello" and hello["connection_info"]["app_id"] == result["app_id"],
                "App-Level Token 屬於另一個 App")
    finally:
        ws.close()


def service(root, action):
    return subprocess.run(["bash", root / "service.sh", action], cwd=root,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)


def apply(root, before, after, role, mode="Socket Mode"):
    env = root / "env.sh"
    status = service(root, "status")
    running = status.returncode == 0 and status.stdout.startswith(b"RUNNING PID=")
    require(running or status.stdout.strip() == b"STOPPED", "無法確認服務狀態")
    require(private(env) == before, "env.sh 在授權期間變動，請重試")
    if running:
        require(service(root, "stop").returncode == 0, "服務未停止，請檢查排隊或執行中的任務")
    started = False
    try:
        atomic(env, after)
        if not running:
            print("原服務未執行，保留停止狀態")
            return
        logfile = root / "orchestrator.log"
        old_log = logfile.stat().st_mtime_ns if logfile.exists() else None
        require(service(root, "start").returncode == 0, "啟動失敗")
        started = True
        for _ in range(45):
            time.sleep(1)
            if not logfile.exists() or logfile.stat().st_mtime_ns == old_log:
                continue
            log = logfile.read_text(errors="replace")
            if re.search(r"(?<![\w-])" + re.escape(role.upper()) + f" 直接對話 {mode} 已啟動", log):
                if service(root, "status").returncode == 0:
                    return
        raise RegistrationError("未確認角色啟動")
    except BaseException:
        if started:
            require(service(root, "stop").returncode == 0, "新服務無法安全停止，保留新設定，請檢查")
        atomic(env, before)
        if running:
            require(service(root, "start").returncode == 0, "舊設定已復原，服務啟動失敗")
            print("已復原設定並送出舊服務啟動要求，請確認 status")
        raise


def config_token(args):
    path = args.config_file
    if not path:
        return hidden("Slack Configuration Token（隱藏輸入） ")
    # Lock the parent directory so concurrent instances cannot reuse a rotated token.
    fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        raw = private(path).strip()
        if not raw.startswith("{"):
            return raw
        data = json.loads(raw)
        require(data["team_id"] == args.workspace, "Configuration Token 工作區不符")
        if not data.get("token") or int(data.get("exp", 0)) <= time.time() + 300:
            data = api("tooling.tokens.rotate", refresh_token=data["refresh_token"])
            require(data.get("token") and data.get("refresh_token") and data.get("exp"),
                    "更新 Configuration Token 回應不完整")
            atomic(path, json.dumps({k: data[k] for k in ("team_id", "token", "refresh_token", "exp")}))
            require(data["team_id"] == args.workspace, "更新後工作區不符")
        return data["token"]
    finally:
        os.close(fd)


def invite(args, user):
    token = private(args.invite_file).strip()
    require(api("auth.test", token)["team_id"] == args.workspace, "邀請者工作區不符")
    try:
        api("conversations.invite", token, channel=args.channel, users=user)
    except SlackError as exc:
        if exc.code != "already_in_channel":
            raise
    print("Slack 已接受邀請或角色已在頻道", args.channel)


def probe(endpoint, secret):
    challenge = secrets.token_hex(24)
    body = json.dumps(dict(type="url_verification", challenge=challenge)).encode()
    stamp = str(int(time.time()))
    digest = hmac.new(secret.encode(), b"v0:" + stamp.encode() + b":" + body, "sha256").hexdigest()
    req = http.Request(endpoint, body, {"Content-Type": "application/json",
                        "X-Slack-Request-Timestamp": stamp, "X-Slack-Signature": "v0=" + digest})
    opener = http.build_opener(NoRedirect)
    invalid = http.Request(endpoint, body, {"Content-Type": "application/json",
                           "X-Slack-Request-Timestamp": stamp, "X-Slack-Signature": "v0=" + "0" * 64})
    try:
        with opener.open(invalid, timeout=5):
            raise RegistrationError("事件入口未拒絕錯誤簽章")
    except HTTPError as exc:
        exc.close()
        require(exc.code == 401, "事件入口未回傳預期的 401，請檢查代理及角色路徑")
    with opener.open(req, timeout=5) as response:
        require(response.status == 200 and response.read(128) == challenge.encode(), "HTTP 簽章回呼驗證失敗")


def finish(args, app, manifest, pending):
    if args.events_base:
        endpoint = args.events_base + "/slack/events/" + app["id"]
        print("驗證 HTTPS 事件入口", endpoint)
        probe(endpoint, app["signing_secret"])
        if not app.get("subscribed"):
            settings = manifest["settings"]
            settings["socket_mode_enabled"] = False
            settings["event_subscriptions"]["request_url"] = endpoint
            api("apps.manifest.update", config_token(args), app_id=app["id"], manifest=json.dumps(manifest))
            app["subscribed"] = True
            atomic(pending, json.dumps(app))
        print("HTTP 回呼驗證通過，已設定事件訂閱")
    if args.channel:
        try:
            invite(args, app["user"])
        except SlackError as exc:
            print("自動邀請失敗", exc.code, "請核對邀請帳號權限與頻道成員資格，修正後以相同參數續辦")
            raise
    pending.unlink()


def check_options(args, root, original, overlay):
    require(bool(args.invite_file) == bool(args.channel), "邀請需同時提供 --channel 與 --invite-file")
    if args.channel:
        require(re.fullmatch("[CG][A-Z0-9]+", args.channel), "頻道 ID 無效")
        channel = re.findall(r"(?m)^[ \t]*(?:export[ \t]+)?AI_TEAM_CHANNEL_ID=([^\n]+)", original)
        require(len(channel) == 1 and channel[0].strip().strip("\"'") == args.channel
                and not re.search(r"\bAI_TEAM_CHANNEL_ID\s*=", overlay), "請核對 env.sh 的目標頻道與覆蓋設定")
        require(private(args.invite_file).strip(), "缺少邀請憑證")
    if args.events_base:
        require(re.fullmatch(r"https://[A-Za-z0-9.-]+(?::[0-9]+)?(?:/[\w-]+)*", args.events_base)
                and 1024 <= args.events_port <= 65535, "請提供 HTTPS 事件基址（無尾斜線）與本機連接埠")
        require(args.config_file, "HTTP 模式需要 --config-file 供建立與更新 App")
        require(private(args.config_file).strip(), "缺少 Configuration Token")
        require(service(root, "status").returncode == 0, "HTTP 模式需要已啟動且支援 HTTP 的服務")
        for p in re.findall(r"""(?m)^(?:export )?SLACK_HTTP_\w+=['"]?(\d+):""", original):
            require(int(p) == args.events_port, "同實例的 HTTP 連接埠須一致")


def register(args, root, pending):
    roles = json.loads((root / "teams" / args.team).read_text())["roles"]
    role = roles[args.role]
    keys = [role["botTokenEnv"], role["appTokenEnv"]]
    for key, kind in zip(keys, ["BOT", "APP"]):
        require(re.fullmatch("SLACK_" + kind + "_TOKEN_[A-Z0-9_]+", key), "角色變數名稱無效")
        require(sum(key in (r.get("botTokenEnv"), r.get("appTokenEnv")) for r in roles.values()) == 1,
                "角色共用變數，拒絕設定")
        overlay = root / "team.env"
        require(not overlay.exists() or not re.search(r"\b" + key + r"\s*=", overlay.read_text()),
                "team.env 覆蓋角色變數")
    original = private(root / "env.sh")
    overlay_text = overlay.read_text() if overlay.exists() else ""
    http_key = "SLACK_HTTP_" + keys[1].removeprefix("SLACK_APP_TOKEN_")
    require(not re.search(r"\b" + http_key + r"\s*=", overlay_text), "team.env 覆蓋 HTTP 設定")
    other = keys[1] if args.events_base else http_key
    require(configure(original, [other], [""]) is not None, "已有另一種接收模式，請勿重複建立 App")
    if args.events_base:
        keys[1] = http_key
    installed = configure(original, keys, ["", ""]) is None
    if installed and not pending.exists():
        print("兩個變數已有值，略過，未驗證既有設定")
        return
    check_options(args, root, original, overlay_text)
    import yaml
    if not args.events_base:
        import websocket
        require(hasattr(websocket, "create_connection"), "需要 websocket-client")
    manifest = yaml.safe_load(args.manifest.read_text())
    require(manifest["settings"]["socket_mode_enabled"] and not manifest["settings"]["token_rotation_enabled"],
            "需要固定 Token 與 Socket Mode")
    redirect = f"https://localhost:{args.port}/slack/oauth"
    manifest["oauth_config"]["redirect_urls"] = [redirect]
    signature = hashlib.sha256(json.dumps([args.workspace, args.team, keys, manifest]).encode()).hexdigest()
    if args.events_base or args.channel:
        require(not manifest["settings"].get("interactivity", {}).get("is_enabled"),
                "角色不支援 interactivity")
        require(manifest["settings"]["event_subscriptions"]["bot_events"] == ["app_mention"],
                "角色 manifest 必須只訂閱 app_mention")
        signature = hashlib.sha256(json.dumps([signature, args.events_base, args.events_port, args.channel]).encode()).hexdigest()
    if installed:
        print("續辦已套用的角色設定")
        app = json.loads(private(pending))
        require(app.get("signature") == signature and app.get("applied_hash") == hashlib.sha256(original.encode()).hexdigest(),
                "續辦目標或已套用設定變動，請核對原 App")
        finish(args, app, manifest, pending)
        print("註冊續辦完成，請實測角色身分")
        return
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(args.cert, args.key)
    with CallbackServer(("127.0.0.1", args.port), None) as server:
        server.timeout = 2
        server.context = context
        if pending.exists():
            app = json.loads(private(pending))
            require(app.get("signature") == signature and "id" in app,
                    "上次建立結果未知或配置已變，請核對 Slack App 與暫存紀錄")
        else:
            scopes = manifest["oauth_config"]["scopes"]["bot"]
            print("即將建立", manifest["display_information"]["name"], args.workspace, scopes)
            config = config_token(args)
            require(config, "缺少 Configuration Token")
            atomic(pending, "{}")
            try:
                created = api("apps.manifest.create", config, manifest=json.dumps(manifest), team_id=args.workspace)
            except RegistrationError:
                pending.unlink()
                raise
            app = dict(signature=signature, id=created["app_id"], scopes=scopes,
                       client_id=created["credentials"]["client_id"],
                       client_secret=created["credentials"]["client_secret"])
            if args.events_base:
                app["signing_secret"] = created["credentials"]["signing_secret"]
            atomic(pending, json.dumps(app))
        print("角色 App https://api.slack.com/apps/" + app["id"] + "/general")
        result = authorize(app, args.workspace, server, redirect)
    token = None if args.events_base else hidden(
        "請在上述 App 建立 connections:write App-Level Token 並貼上（隱藏輸入） ")
    verify(result, args.workspace, token)
    if args.events_base:
        require(re.fullmatch(r"[a-zA-Z0-9_-]{16,128}", app["signing_secret"])
                and re.fullmatch("A[A-Z0-9]+", app["id"]), "HTTP 驗證資料格式錯誤")
        token = f"{args.events_port}:{app['id']}:{args.workspace}:{app['signing_secret']}"
    updated = configure(original, keys, [result["access_token"], token])
    app.update(user=result["bot_user_id"], applied_hash=hashlib.sha256(updated.encode()).hexdigest())
    atomic(pending, json.dumps(app))
    apply(root, original, updated, args.role, "HTTP" if args.events_base else "Socket Mode")
    print("已寫入", *keys)
    finish(args, app, manifest, pending)
    if not args.channel:
        print("請邀請 App 進頻道")
    print("請實測 @ 與流程發言")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("role")
    parser.add_argument("--home", type=Path, default=Path(__file__).resolve().parent)
    parser.add_argument("--team", required=True)
    parser.add_argument("--workspace", required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--config-file", type=Path)
    parser.add_argument("--events-base", help="公開 HTTPS 基址，省略時使用 Socket Mode")
    parser.add_argument("--events-port", type=int, default=8770)
    parser.add_argument("--channel")
    parser.add_argument("--invite-file", type=Path)
    parser.add_argument("--cert", type=Path, required=True)
    parser.add_argument("--key", type=Path, required=True)
    parser.add_argument("--port", type=int, default=8443)
    args = parser.parse_args()
    root = args.home.resolve(strict=True)
    require(re.fullmatch(r"[\w-]+\.json", args.team) and re.fullmatch(r"[\w-]+", args.role)
            and re.fullmatch("T[A-Z0-9]+", args.workspace), "參數格式錯誤")
    os.umask(0o077)
    state = Path.home() / ".local/state/ai-team-slack" / hashlib.sha256(str(root).encode()).hexdigest()
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    with (state / "register.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        pending = state / (args.role + ".json")
        print("中斷續辦紀錄", pending)
        register(args, root, pending)


if __name__ == "__main__":
    try:
        main()
    except RegistrationError as exc:
        sys.exit(str(exc))
    except (Exception, KeyboardInterrupt) as exc:
        sys.exit("註冊中斷，請檢查相依套件、輸入檔、網路與續辦紀錄 " + type(exc).__name__)
