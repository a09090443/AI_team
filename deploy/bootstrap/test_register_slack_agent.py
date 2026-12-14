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
                               cert="", key="", port=0, config_file=None)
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
