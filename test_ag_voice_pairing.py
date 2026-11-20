"""Regression coverage for AG device authorization without a live instance."""
import importlib.util
import stat
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


SOURCE = Path(__file__).parent / "overlays/xiaozhi-server/core/gateway/voice_pairing.py"


def load_pairing():
    spec = importlib.util.spec_from_file_location("test_voice_pairing_module", SOURCE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class VoicePairingTest(unittest.TestCase):
    def test_pair_renew_restart_revoke_and_unlink(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "ag-authorization.json"
            module = load_pairing()
            module.PATH = path
            replies = iter(["A" * 32, "B" * 32, "C" * 32])
            actions = []

            def post(origin, action, *, token=None, body=None):
                self.assertEqual(origin, "https://ag.example.test")
                actions.append(action)
                if action == "pair":
                    self.assertEqual(body["pairingCode"], "X" * 32)
                    return {**body, "deviceCredential": "D" * 32, "memberName": "Speaker"}
                self.assertEqual(token, "D" * 32)
                if action == "renew":
                    return {"accessToken": next(replies), "expiresIn": 15 * 60}
                if action == "unlink":
                    raise PermissionError

            with patch.object(module, "_post", side_effect=post):
                with self.assertRaises(module.PairingError):
                    module.pair("http://ag.example.test", "X" * 32, "oh2p")
                module.pair("https://ag.example.test", "X" * 32, "oh2p")
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
                self.assertIsNone(module.binding("another-speaker"))
                self.assertNotIn("credential", module.status())
                binding = module.binding("oh2p")
                self.assertEqual(module.access(binding), "A" * 32)
                self.assertEqual(module.access(binding), "A" * 32)
                self.assertEqual(module.access(binding, rejected="A" * 32), "B" * 32)

            restarted = load_pairing()
            restarted.PATH = path
            with patch.object(restarted, "_post", side_effect=post):
                self.assertEqual(restarted.status()["state"], "unchecked")
                self.assertEqual(restarted.access(binding), "C" * 32)
            with patch.object(restarted, "_post", side_effect=PermissionError):
                with self.assertRaises(restarted.PairingError):
                    restarted.access(binding, rejected="C" * 32)
                self.assertEqual(restarted.status()["state"], "revoked")
            with patch.object(restarted, "_post", side_effect=post):
                restarted.unlink()
                self.assertEqual(restarted.status()["state"], "unpaired")
                managed = restarted.binding("oh2p")
                self.assertIsNotNone(managed)
                with self.assertRaises(restarted.PairingError):
                    restarted.access(managed)
            self.assertEqual(actions, ["pair", "renew", "renew", "renew", "unlink"])
