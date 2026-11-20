"""Container setup and startup for Voice_bridge."""
import argparse
import importlib.util
import ipaddress
import os
import secrets
import sys
from pathlib import Path

import yaml

STATE = Path("/data/voice-bridge")
REPO = Path("/zongzhu-repo")
SERVER = REPO / "xiaozhi-esp32-server/main/xiaozhi-server"
CONFIG = STATE / "data/.config.yaml"
SPEAKER_TOKEN = STATE / "private/open-xiaoai-token.txt"


def private_write(path, text):
    fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "w") as handle:
        handle.write(text)


def setup(argv):
    parser = argparse.ArgumentParser(description="初始化悟空语音")
    parser.add_argument("--ip", type=ipaddress.ip_address, required=True)
    parser.add_argument("--ag-origin", default="http://127.0.0.1:8125", help="仅用于旧版手工令牌接入，配对使用网页填写的 HTTPS 地址")
    args = parser.parse_args(argv)
    for name in ("data", "models", "private"):
        (STATE / name).mkdir(mode=0o700, parents=True, exist_ok=True)

    if not SPEAKER_TOKEN.exists():
        private_write(SPEAKER_TOKEN, secrets.token_urlsafe(32) + "\n")
    if not CONFIG.exists():
        config = yaml.safe_load((REPO / "examples/backend.config.yaml").read_text())
        config["server"].update({
            "auth_key": secrets.token_hex(32),
            "websocket": f"ws://{args.ip}:8000/xiaozhi/v1/",
            "vision_explain": f"http://{args.ip}:8003/mcp/vision/explain",
        })
        config["selected_module"]["LLM"] = "AuraGrid"
        config["LLM"] = {"AuraGrid": {
            "type": "aura", "origin": args.ag_origin,
            "token_file": str(STATE / "private/aura-grid-token"),
        }}
        config["grok_bot"] = {"enabled": False}
        config["gateway"] = {
            "agent": "", "skills": [], "firmware_releases": False, "require_admin_setup": True,
            "xiaoai": {"enabled": True, "port": 4399, "token_file": str(SPEAKER_TOKEN)},
        }
        private_write(CONFIG, yaml.safe_dump(config, allow_unicode=True, sort_keys=False))

    # Reuse the upstream model downloader with the new data root.
    spec = importlib.util.spec_from_file_location("upstream_models", REPO / "deploy/docker/zongzhu_docker.py")
    upstream = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(upstream)
    upstream.HOME = STATE
    upstream.models(speaker=True)
    print("悟空语音运行目录已初始化。启动容器后，在服务器生成管理口令设置码。")


def main():
    command, *args = sys.argv[1:] or ["serve"]
    if command == "setup":
        setup(args)
    elif command == "serve" and not args:
        if not CONFIG.is_file():
            sys.exit("请使用新的 /data/voice-bridge 数据挂载并先运行 setup --ip <局域网 IP>。")
        os.chdir(SERVER)
        os.execv(sys.executable, [sys.executable, "app.py"])
    else:
        sys.exit("用法: voice_bridge.py setup --ip <局域网 IP> | serve")


if __name__ == "__main__":
    main()
