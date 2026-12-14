import json
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import MagicMock, patch

import register_slack_agent as reg


class RegistrationTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.env = self.root / "env.sh"
        self.before = 'export SLACK_BOT_TOKEN_QA=""\n# preserve\n'
        reg.atomic(self.env, self.before)
        self.keys = ["SLACK_BOT_TOKEN_QA", "SLACK_APP_TOKEN_QA"]
        self.after = reg.configure(self.before, self.keys, ["xoxb-test", "xapp-test"])

    @patch.object(reg.time, "sleep")
    @patch.object(reg, "service")
    def test_running_teams(self, service, sleep):
        teams = Path(__file__).resolve().parents[2] / "orchestrator/teams"
        for team in ["node-web", "maven-library"]:
            role = json.loads((teams / (team + ".json")).read_text())["roles"]["tester"]
            self.assertEqual([role["botTokenEnv"], role["appTokenEnv"]], self.keys)
            reg.atomic(self.env, self.before)
            logfile = self.root / "orchestrator.log"
            logfile.unlink(missing_ok=True)
            service.return_value = SimpleNamespace(returncode=0, stdout=b"RUNNING PID=1")
            sleep.side_effect = lambda _: logfile.write_text("TESTER 直接對話 Socket Mode 已啟動")
            reg.apply(self.root, self.before, self.after, "tester")
            self.assertEqual(reg.private(self.env), self.after)

    @patch.object(reg.http, "build_opener")
    def test_probe_rejects_echo_and_checks_signature(self, build):
        opener = build.return_value
        with self.assertRaises(reg.RegistrationError):
            reg.probe("https://events.example.org", "mock")
        opener.reset_mock()
        response = MagicMock()
        response.__enter__.return_value.status = 200
        response.__enter__.return_value.read.return_value = b"demo"
        opener.open.side_effect = [reg.HTTPError("test", 401, "bad", {}, None), response]
        with patch.object(reg.secrets, "token_hex", return_value="demo"):
            reg.probe("https://events.example.org", "mock")
        bad, good = [c.args[0] for c in opener.open.call_args_list]
        self.assertEqual(bad.data, good.data)
        stamp = good.headers["X-slack-request-timestamp"].encode()
        expected = reg.hmac.new(b"mock", b"v0:" + stamp + b":" + good.data, "sha256").hexdigest()
        self.assertEqual(good.headers["X-slack-signature"], "v0=" + expected)
        self.assertNotEqual(bad.headers["X-slack-signature"], good.headers["X-slack-signature"])

    def test_refresh_and_workspace_boundary(self):
        config = self.root / "config"
        args = SimpleNamespace(config_file=config, workspace="T1")
        reg.atomic(config, json.dumps(dict(team_id="T1", refresh_token="fixture")))
        with patch.object(reg, "api") as api:
            api.return_value = dict(team_id="T1", refresh_token="next", token="new", exp=reg.time.time()+900)
            self.assertEqual(reg.config_token(args), "new")
            self.assertEqual(reg.config_token(args), "new")
            self.assertEqual(json.loads(reg.private(config))["refresh_token"], "next")
            args.workspace = "T2"
            with self.assertRaises(reg.RegistrationError):
                reg.config_token(args)
            api.assert_called_once_with("tooling.tokens.rotate", refresh_token="fixture")

    def test_channel_mismatch(self):
        args = SimpleNamespace(invite_file=self.env, channel="C1", events_base=None)
        with self.assertRaises(reg.RegistrationError):
            reg.check_options(args, self.root, "export AI_TEAM_CHANNEL_ID=C2", "")

    @patch.object(reg, "api")
    def test_inviter_identity_and_errors(self, api):
        args = SimpleNamespace(invite_file=self.env, channel="C1", workspace="T1")
        api.side_effect = [dict(team_id="T2"), dict(team_id="T1"),
                           reg.SlackError("conversations.invite", "missing_scope"),
                           dict(team_id="T1"), reg.SlackError("conversations.invite", "already_in_channel")]
        with self.assertRaises(reg.RegistrationError):
            reg.invite(args, "U1")
        with self.assertRaises(reg.SlackError):
            reg.invite(args, "U1")
        reg.invite(args, "U1")
        self.assertEqual(api.call_args.kwargs, dict(channel="C1", users="U1"))

    @patch.object(reg, "probe")
    @patch.object(reg, "service")
    @patch.object(reg, "api")
    @patch.object(reg.ssl, "SSLContext")
    def test_http_without_app_token_resume(self, tls, api, service, probe):
        root = self.root
        (root / "teams").mkdir()
        (root / "teams/test.json").write_text(json.dumps(dict(roles=dict(
            tester=dict(botTokenEnv=self.keys[0], appTokenEnv=self.keys[1])))))
        args = SimpleNamespace(team="test.json", role="tester", workspace="TEXAMPLE", manifest=MagicMock(),
                               cert="", key="", port=8443, config_file=root / "config",
                               events_base="https://events.example.org", events_port=8770,
                               channel="CEXAMPLE", invite_file=root / "inviter")
        reg.atomic(args.config_file, "fixture")
        reg.atomic(args.invite_file, "invite")
        reg.atomic(self.env, self.before + 'export AI_TEAM_CHANNEL_ID="CEXAMPLE"\n')
        def manifest(*_):
            return dict(settings=dict(socket_mode_enabled=True, token_rotation_enabled=False,
                        event_subscriptions=dict(bot_events=["app_mention"])),
                        display_information=dict(name="QA Agent"), oauth_config=dict(scopes=dict(bot=["app_mentions:read"])))
        yaml = MagicMock()
        yaml.safe_load.side_effect = manifest
        service.return_value = SimpleNamespace(returncode=0, stdout=b"RUNNING PID=1")
        def started(_):
            (root / "orchestrator.log").write_text("TESTER 直接對話 HTTP 已啟動")
        api.side_effect = [dict(app_id="AEXAMPLE", credentials=dict(client_id="DEMO", client_secret="mock",
                           signing_secret="test-only-secret-123")),
                           dict(team=dict(id="TEXAMPLE"), app_id="AEXAMPLE", scope="app_mentions:read",
                                access_token="xoxb-test", bot_user_id="UDEMO"),
                           dict(team_id="TEXAMPLE", user_id="UDEMO"), dict(ok=True),
                           dict(team_id="TEXAMPLE"), reg.SlackError("conversations.invite", "missing_scope"),
                           dict(team_id="TEXAMPLE"), dict(ok=True)]
        pending = root / "pending"
        with patch.dict("sys.modules", yaml=yaml), patch.object(reg, "CallbackServer") as server, \
             patch.object(reg.time, "sleep", started), patch.object(reg, "hidden", side_effect=AssertionError), \
             patch.object(reg.secrets, "token_urlsafe", return_value="DEMO"):
            server.return_value.__enter__.return_value.code = "approved"
            with self.assertRaises(reg.SlackError):
                reg.register(args, root, pending)
            self.assertIn("SLACK_HTTP_QA=", reg.private(self.env))
            self.assertNotIn("xapp-", reg.private(self.env))
            self.assertTrue(pending.exists())
            reg.register(args, root, pending)
        self.assertFalse(pending.exists())
        self.assertEqual([c.args[0] for c in api.call_args_list].count("apps.manifest.create"), 1)
        self.assertEqual([c.args[0] for c in api.call_args_list].count("apps.manifest.update"), 1)
        settings = json.loads(api.call_args_list[3].kwargs["manifest"])["settings"]
        self.assertFalse(settings["socket_mode_enabled"])
        self.assertEqual(settings["event_subscriptions"]["request_url"], args.events_base + "/slack/events/AEXAMPLE")

    def test_callback(self):
        self.assertIsNone(reg.callback("/slack/oauth?code=z&state=wrong", "right"))
        self.assertIsNone(reg.callback("/other?code=z&state=right", "right"))
        self.assertEqual("z", reg.callback("/slack/oauth?state=right&code=z", "right"))

    def test_idempotent(self):
        self.assertIn("# preserve", self.after)
        self.assertIsNone(reg.configure(self.after, self.keys, ["", ""]))
        for text in [self.before * 2, self.before.replace('""', '"existing"')]:
            with self.assertRaises(reg.RegistrationError):
                reg.configure(text, self.keys, ["", ""])

    @patch.object(reg, "service")
    def test_busy(self, service):
        service.side_effect = [SimpleNamespace(returncode=0, stdout=b"RUNNING PID=1"),
                               SimpleNamespace(returncode=1)]
        with self.assertRaises(reg.RegistrationError):
            reg.apply(self.root, self.before, self.after, "qa")
        self.assertEqual(reg.private(self.env), self.before)

    @patch.object(reg.time, "sleep")
    @patch.object(reg, "service")
    def test_rollback(self, service, sleep):
        service.return_value = SimpleNamespace(returncode=0, stdout=b"RUNNING PID=1")
        (self.root / "orchestrator.log").write_text("OTHER 直接對話 Socket Mode 已啟動")
        with self.assertRaises(reg.RegistrationError):
            reg.apply(self.root, self.before, self.after, "qa")
        self.assertEqual(reg.private(self.env), self.before)
        self.assertEqual([c.args[1] for c in service.call_args_list], ["status", "stop", "start", "stop", "start"])

    @patch.object(reg, "api")
    def test_wrong_app(self, api):
        ws = MagicMock()
        ws.create_connection.return_value.recv.return_value = json.dumps(
            dict(type="hello", connection_info=dict(app_id="A2")))
        api.side_effect = [dict(team_id="T1", user_id="U1"), dict(url="wss://example.invalid")]
        with patch.dict("sys.modules", websocket=ws), self.assertRaises(reg.RegistrationError):
            reg.verify(dict(access_token="xoxb-test", bot_user_id="U1", app_id="A1"), "T1", "xapp-test")
        ws.create_connection.return_value.close.assert_called_once()

    @patch.object(reg, "service")
    @patch.object(reg, "hidden")
    @patch.object(reg, "api")
    @patch.object(reg.ssl, "SSLContext")
    def test_resume(self, tls, api, hidden, service):
        root = self.root
        (root / "teams").mkdir()
        (root / "teams/test.json").write_text(json.dumps(dict(roles=dict(
            qa=dict(botTokenEnv=self.keys[0], appTokenEnv=self.keys[1])))))
        args = SimpleNamespace(team="test.json", role="qa", workspace="T1", manifest=MagicMock(),
                               cert="", key="", port=0, config_file=None, events_base=None, channel=None, invite_file=None)
        manifest = dict(settings=dict(socket_mode_enabled=True, token_rotation_enabled=False),
                        display_information=dict(name="QA"), oauth_config=dict(scopes=dict(bot=["chat:write"])))
        modules = dict(yaml=MagicMock(), websocket=MagicMock())
        modules["yaml"].safe_load.return_value = manifest
        modules["websocket"].create_connection.return_value.recv.return_value = json.dumps(
            dict(type="hello", connection_info=dict(app_id="A1")))
        service.return_value = SimpleNamespace(returncode=1, stdout=b"STOPPED\n")
        hidden.side_effect = ["config", "xapp-test"]
        api.side_effect = [dict(app_id="A1", credentials=dict(client_id="id", client_secret="secret")),
                           dict(team=dict(id="T1"), app_id="A1", scope="chat:write",
                                access_token="xoxb-test", bot_user_id="U1"),
                           dict(team_id="T1", user_id="U1"), dict(url="wss://example.invalid")]
        pending = root / "pending"
        with patch.dict("sys.modules", **modules), patch.object(reg, "CallbackServer") as server:
            server.return_value.__enter__.return_value.code = ""
            with self.assertRaises(reg.RegistrationError):
                reg.register(args, root, pending)
            self.assertTrue(pending.exists())
            server.return_value.__enter__.return_value.code = "approved"
            reg.register(args, root, pending)
            reg.register(args, root, pending)
        self.assertEqual(api.call_count, 4)
        self.assertEqual(reg.private(self.env), self.after)
        self.assertFalse(pending.exists())
