"""Gateway administrator credential storage and console-assisted first-time setup."""
import fcntl
import getpass
import hashlib
import hmac
import json
import os
import secrets
import sys
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path

PATH = Path("/data/voice-bridge/private/gateway-admin.json")
SETUP_TTL = 600


class PasswordError(ValueError):
    pass


def record():
    try:
        return json.loads(PATH.read_text())
    except FileNotFoundError:
        return {}


@contextmanager
def locked():
    PATH.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd = os.open(PATH.with_suffix(".lock"), os.O_CREAT | os.O_RDWR, 0o600)
    with os.fdopen(fd, "w") as handle:
        fcntl.flock(handle, fcntl.LOCK_EX)
        yield


def save(data):
    with tempfile.NamedTemporaryFile(mode="w", dir=PATH.parent, delete=False) as handle:
        temporary = Path(handle.name)
        try:
            json.dump(data, handle)
            handle.flush()
            os.fsync(handle.fileno())
            os.replace(temporary, PATH)
        finally:
            temporary.unlink(missing_ok=True)


def setup_available(data):
    return bool(data.get("setup_hash") and data.get("setup_expires", 0) > time.time())


def issue_setup(*, first_only=False):
    with locked():
        data = record()
        if first_only and (data.get("setup_hash") or data.get("verifier")):
            return None
        if data.get("verifier"):
            raise PasswordError("已有管理口令，请使用终端重设或登录后修改。")
        code = secrets.token_urlsafe(24)
        save({
            "setup_hash": hashlib.sha256(code.encode()).hexdigest(),
            "setup_expires": time.time() + SETUP_TTL,
        })
        return code


def valid_setup(data, code):
    return (
        isinstance(code, str) and len(code) == 32 and setup_available(data)
        and hmac.compare_digest(data["setup_hash"], hashlib.sha256(code.encode()).hexdigest())
    )


def validate(password):
    if not isinstance(password, str) or not 12 <= len(password) <= 128 or not password.strip():
        raise PasswordError("管理口令须为 12–128 个字符。")


def _derive(password, salt):
    return hashlib.scrypt(password.encode(), salt=salt, n=16384, r=8, p=1).hex()


def matches(data, password):
    return isinstance(password, str) and len(password) <= 128 and hmac.compare_digest(
        data["verifier"], _derive(password, bytes.fromhex(data["salt"]))
    )


def replace(password):
    validate(password)
    salt = secrets.token_bytes(16)
    data = {
        "salt": salt.hex(),
        "verifier": _derive(password, salt),
        "session_secret": secrets.token_hex(32),
    }
    save(data)
    return data


def main():
    try:
        action = sys.argv[1:] or ["set"]
        if action == ["issue-setup"]:
            print(issue_setup())
        elif action == ["temporary"]:
            password = secrets.token_urlsafe(24)
            with locked():
                replace(password)
            sys.stdout.write(password)
        elif action == ["set"]:
            password = getpass.getpass("新管理口令（12–128 个字符）: ")
            if password != getpass.getpass("再次输入新口令: "):
                raise PasswordError("两次口令不一致。")
            with locked():
                replace(password)
            print("已更新管理口令。")
        else:
            raise PasswordError("用法: python -m core.gateway.admin_password [issue-setup|set|temporary]")
    except (PasswordError, OSError) as error:
        sys.exit(str(error))


if __name__ == "__main__":
    main()
