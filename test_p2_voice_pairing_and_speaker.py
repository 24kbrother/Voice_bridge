"""Regression coverage for P2 cert fingerprint pinning and speaker setup UI."""
import importlib.util
import os
import ssl
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


ROOT = Path(__file__).parent
PAIRING_SRC = ROOT / "overlays/xiaozhi-server/core/gateway/voice_pairing.py"
PAGE_HTML = ROOT / "overlays/xiaozhi-server/core/gateway/page.html"


def load_pairing():
    spec = importlib.util.spec_from_file_location("test_p2_voice_pairing", PAIRING_SRC)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class P2VoicePairingTest(unittest.TestCase):
    def test_probe_and_trust_cert_fingerprint(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            cert_path = tmp_dir / "ag.crt"
            key_path = tmp_dir / "ag.key"
            subprocess.run(
                [
                    "openssl", "req", "-x509", "-nodes", "-newkey", "rsa:2048", "-days", "1",
                    "-keyout", str(key_path), "-out", str(cert_path), "-subj", "/CN=127.0.0.1",
                ],
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            pem = cert_path.read_text(encoding="utf-8")
            module = load_pairing()
            trusted_path = tmp_dir / "ag-trusted-cert.pem"
            module.TRUSTED_CERT_PATH = trusted_path

            with patch.dict(os.environ, {}, clear=False):
                os.environ.pop("VOICE_AG_CA_FILE", None)
                self.assertIs(module.tls_verification(), True)

            fake_info = {"origin": "https://ag.local:18443", "fingerprint": "AA:BB:CC:DD", "pem": pem}
            with patch.object(module, "_fetch_peer_cert", return_value=fake_info):
                probed = module.probe_cert("https://ag.local:18443")
                self.assertEqual(probed["fingerprint"], "AA:BB:CC:DD")
                with self.assertRaises(module.PairingError):
                    module.trust_cert("https://ag.local:18443", "11:22:33:44")
                self.assertFalse(trusted_path.exists())

                res = module.trust_cert("https://ag.local:18443", "aa:bb:cc:dd")
                self.assertTrue(res["trusted"])
                self.assertTrue(trusted_path.is_file())
                self.assertEqual(stat.S_IMODE(trusted_path.stat().st_mode), 0o600)

            with patch.dict(os.environ, {}, clear=False):
                os.environ.pop("VOICE_AG_CA_FILE", None)
                ctx = module.tls_verification()
                self.assertIsInstance(ctx, ssl.SSLContext)

    def test_page_html_p2_ui_markers(self):
        html = PAGE_HTML.read_text(encoding="utf-8")
        self.assertIn("约 20–30 秒", html)
        self.assertIn("4399", html)
        self.assertIn("ag-probe-cert", html)
        self.assertIn("ag-trust-cert", html)
        self.assertIn("DHCP 静态绑定", html)


if __name__ == "__main__":
    unittest.main()
