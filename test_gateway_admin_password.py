"""Regression coverage for first-time setup and console/browser password rotation."""
import importlib.util
import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import ModuleType
from unittest.mock import patch


ROOT = Path(__file__).parent / "overlays/xiaozhi-server/core/gateway"


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, ROOT / path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class GatewayAdminPasswordTest(unittest.TestCase):
    def setUp(self):
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.passwords = load("gateway_admin_password_fixture", "admin_password.py")
        self.passwords.PATH = Path(directory) / "gateway-admin.json"
        core = ModuleType("core")
        gateway = ModuleType("core.gateway")
        core.gateway = gateway
        gateway.admin_password = self.passwords
        for name in ("board_info", "board_tools", "status"):
            setattr(gateway, name, ModuleType(name))
        with patch.dict(sys.modules, {"core": core, "core.gateway": gateway}):
            self.control = load("gateway_control_fixture", "control.py")

    def test_setup_requires_unexpired_code_and_consumes_it(self):
        control = self.control
        config = {}
        self.assertFalse(control.password_required(config))
        with self.assertRaises(PermissionError):
            control.set_admin_password(config, "", "a-new-password")
        stale = self.passwords.issue_setup()
        with patch.object(self.passwords.time, "time", return_value=time.time() + 601):
            with self.assertRaises(PermissionError):
                control.set_admin_password(config, "", "a-new-password", setup_code=stale)
        code = self.passwords.issue_setup()
        token = control.set_admin_password(config, "", "a-new-password", setup_code=code)
        self.assertTrue(control.allowed(config, token))
        self.assertFalse(self.passwords.setup_available(self.passwords.record()))
        self.assertNotIn("a-new-password", self.passwords.PATH.read_text())
        with self.assertRaises(PermissionError):
            control.set_admin_password(config, "", "another-password", setup_code=code)

    def test_automatic_setup_code_is_only_issued_once(self):
        passwords = self.passwords
        code = passwords.issue_setup(first_only=True)
        self.assertTrue(passwords.valid_setup(passwords.record(), code))
        self.assertIsNone(passwords.issue_setup(first_only=True))
        with patch.object(passwords.time, "time", return_value=time.time() + 601):
            self.assertIsNone(passwords.issue_setup(first_only=True))
        replacement = passwords.issue_setup()
        self.assertTrue(passwords.valid_setup(passwords.record(), replacement))
        self.control.set_admin_password({}, "", "a-new-password", setup_code=replacement)
        self.assertIsNone(passwords.issue_setup(first_only=True))

    def test_rotation_invalidates_legacy_and_managed_passwords_and_logins(self):
        control = self.control
        config = {"gateway": {"password": "legacy"}, "server": {"auth_key": "test-key"}}
        original = control.login(config, "legacy")
        with self.assertRaises(PermissionError):
            control.set_admin_password(config, original, "a-new-password", current="wrong")
        first = control.set_admin_password(config, original, "a-new-password", current="legacy")
        self.assertIsNone(control.login(config, "legacy"))
        self.assertFalse(control.allowed(config, original))
        second = control.set_admin_password(config, first, "another-password", current="a-new-password")
        self.assertFalse(control.allowed(config, first))
        self.assertTrue(control.allowed(config, second))
