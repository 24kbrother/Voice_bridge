"""Obtain and store an Aura Grid token from the normal login endpoint."""
import getpass
import json
import os
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.request import ProxyHandler, Request, build_opener

TARGET = Path(os.environ.get("VOICE_BRIDGE_STATE", "/opt/voice-bridge/state")) / "private/aura-grid-token"


def main():
    username = input("Aura Grid 用户名: ").strip()
    password = getpass.getpass("Aura Grid 密码: ")
    if not username or not password:
        raise SystemExit("需要用户名和密码。")
    request = Request(
        "http://127.0.0.1:8125/api/v1/auth/login",
        data=json.dumps({"username": username, "password": password}).encode(),
        headers={"Content-Type": "application/json"},
    )
    try:
        with build_opener(ProxyHandler({})).open(request, timeout=15) as response:
            result = json.load(response)
            if result.get("role") != "MEMBER" or not result.get("userId"):
                raise SystemExit("请使用网关专用 MEMBER 账号。现有令牌文件保持原样。")
            token = result["access_token"]
        if not isinstance(token, str) or not token.strip():
            raise ValueError("Invalid token")
    except (OSError, ValueError, KeyError, TypeError):
        raise SystemExit("登录失败。请检查 Aura Grid 账号或服务状态。") from None
    with NamedTemporaryFile(mode="w", dir=TARGET.parent, delete=False) as file:
        file.write(token + "\n")
        temporary = file.name
    os.replace(temporary, TARGET)
    print(f"Aura Grid 音箱账号登录成功。OH2P_SPEAKER_USER_ID={result['userId']}")


if __name__ == "__main__":
    main()
