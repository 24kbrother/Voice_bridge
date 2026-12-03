"""Container setup and startup for Voice_bridge."""
import argparse
import fcntl
import hashlib
import ipaddress
import os
import secrets
import sys
import tempfile
import time
import zipfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

import httpx
import yaml

STATE = Path("/data/voice-bridge")
MODEL_DIR = Path(os.environ.get("VOICE_MODEL_DIR") or STATE / "models")
REPO = Path("/zongzhu-repo")
SERVER = REPO / "xiaozhi-esp32-server/main/xiaozhi-server"
CONFIG = STATE / "data/.config.yaml"
SPEAKER_TOKEN = STATE / "private/open-xiaoai-token.txt"

XASR = "sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03"
XASR_SHA256 = {
    "encoder-epoch-99-avg-1.int8.onnx": "fe0198b52626f2a1012ebb6d6a7259c5137c4c964f3a524135e353f4687b5d14",
    "decoder-epoch-99-avg-1.onnx": "a9fe7c320337e6f510809c028a8accf074d45f42aab852e2d29830babc41a3f9",
    "joiner-epoch-99-avg-1.int8.onnx": "aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3",
    "tokens.txt": "b818a60878b9aae978cbb8ad594acbd403d76d1af2e31ef4197c84e2dbdba27c",
    "bpe.model": "f87a38025a5fdd1e4e9591f6a44bb81295097ce0b80df6f4ab9f44e52c64ca5f",
}

KWS = "sherpa-onnx-kws-open-xiaoai"
KWS_ZIP = "https://github.com/coderzc/open-xiaoai-bridge/releases/download/vad-kws-asr-models/models.zip"
KWS_SHA256 = {
    "encoder.onnx": "f559f422d970323e0c266aaa3c56cf6d1a3a4bc0c0822124727686c1e43e9447",
    "decoder.onnx": "2e3b5ec371f8899ee6acd829fd753ba45772df57a91bdf37cde3136354e7db7d",
    "joiner.onnx": "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0",
    "tokens.txt": "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3",
    "bpe.model": "bcae393dbc5611be5ffa4c7ae0841558978a5a4f484008cb9dff3a2cc97ebe01",
}


def private_write(path, text):
    fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "w") as handle:
        handle.write(text)


def file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def download_with_retry(url: str, dest: Path, expected_sha256: str = None, minimum: int = 0, retries: int = 3) -> bool:
    part = dest.with_name(dest.name + ".part")
    for attempt in range(1, retries + 1):
        try:
            with httpx.stream("GET", url, follow_redirects=True, timeout=60) as response:
                response.raise_for_status()
                total = int(response.headers.get("content-length") or 0)
                done = 0
                with part.open("wb") as f:
                    for chunk in response.iter_bytes(1 << 20):
                        f.write(chunk)
                        done += len(chunk)
                        if total:
                            print(f"\r  {done / 1e6:.1f} / {total / 1e6:.1f} MB", end="", flush=True)
            print()
            if minimum and part.stat().st_size < minimum:
                raise OSError(f"文件过小 ({part.stat().st_size} 字节)")
            if expected_sha256:
                actual = file_sha256(part)
                if actual != expected_sha256:
                    raise OSError(f"SHA-256 校验失败: 期望 {expected_sha256[:12]}..., 实际 {actual[:12]}...")
            part.replace(dest)
            return True
        except (OSError, httpx.HTTPError) as e:
            print(f"\n  第 {attempt}/{retries} 次下载失败 ({url}): {e}")
            part.unlink(missing_ok=True)
            if attempt < retries:
                time.sleep(2)
    return False


def download_models():
    base_url = os.environ.get("VOICE_MODEL_BASE_URL", "").strip().rstrip("/")
    # 1. X-ASR 模型
    print("\n==> 检查/下载语音识别模型 X-ASR (约 168 MB)...", flush=True)
    xasr_dir = MODEL_DIR / XASR
    xasr_dir.mkdir(parents=True, exist_ok=True)
    for name, expected in XASR_SHA256.items():
        dest = xasr_dir / name
        if dest.is_file() and file_sha256(dest) == expected:
            print(f"  {name}: 校验通过，跳过")
            continue
        urls = []
        if base_url:
            urls.append(f"{base_url}/{XASR}/{name}")
        urls.extend([
            f"https://hf-mirror.com/csukuangfj2/{XASR}/resolve/main/{name}",
            f"https://huggingface.co/csukuangfj2/{XASR}/resolve/main/{name}",
        ])
        for url in urls:
            print(f"  {name} <- {url}")
            if download_with_retry(url, dest, expected_sha256=expected):
                break
        else:
            sys.exit(f"模型 {name} 下载或校验失败，请检查网络后重试 setup。")

    # 2. KWS 唤醒词模型
    print("\n==> 检查/下载音箱唤醒词模型 KWS (约 118 MB)...", flush=True)
    kws_dir = MODEL_DIR / KWS
    kws_dir.mkdir(parents=True, exist_ok=True)
    if all((kws_dir / n).is_file() and file_sha256(kws_dir / n) == h for n, h in KWS_SHA256.items()):
        print("  音箱唤醒词模型: 全部校验通过，跳过")
        return

    if base_url:
        all_ok = True
        for name, expected in KWS_SHA256.items():
            dest = kws_dir / name
            if dest.is_file() and file_sha256(dest) == expected:
                continue
            url = f"{base_url}/{KWS}/{name}"
            print(f"  {name} <- {url}")
            if not download_with_retry(url, dest, expected_sha256=expected):
                all_ok = False
                break
        if all_ok:
            return

    archive = MODEL_DIR / "xiaoai-models.zip"
    print(f"  从兜底源下载唤醒词模型包: {KWS_ZIP}")
    if not download_with_retry(KWS_ZIP, archive, minimum=100_000_000):
        sys.exit("唤醒词模型下载失败，请检查网络或配置 VOICE_MODEL_BASE_URL 后重试。")
    with zipfile.ZipFile(archive) as z:
        for name, expected in KWS_SHA256.items():
            dest = kws_dir / name
            dest.write_bytes(z.read(f"models/{name}"))
            if file_sha256(dest) != expected:
                dest.unlink(missing_ok=True)
                archive.unlink(missing_ok=True)
                sys.exit(f"唤醒词模型解压后 SHA-256 校验失败: {name}")
    archive.unlink(missing_ok=True)


def check_models():
    for directory, checksums in ((XASR, XASR_SHA256), (KWS, KWS_SHA256)):
        for name, expected in checksums.items():
            model = MODEL_DIR / directory / name
            if not model.is_file() or file_sha256(model) != expected:
                sys.exit(f"模型缺失或 SHA-256 不符: {model}")


def setup(argv, *, announce=True):
    parser = argparse.ArgumentParser(description="初始化悟空语音")
    parser.add_argument("--ip", type=ipaddress.ip_address, required=True)
    parser.add_argument("--ag-origin", default="http://127.0.0.1:8125", help="仅用于旧版手工令牌接入，配对使用网页填写的 HTTPS 地址")
    parser.add_argument("--skip-models", action="store_true", help="仅生成配置，跳过模型下载")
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
            "xiaoai": {
                "enabled": True, "port": 4399, "token_file": str(SPEAKER_TOKEN),
                "barge_in": True,
            },
        }
        private_write(CONFIG, yaml.safe_dump(config, allow_unicode=True, sort_keys=False))

    if not args.skip_models:
        if os.environ.get("VOICE_OFFLINE_MODELS") == "1":
            check_models()
        else:
            download_models()
    if announce:
        print("悟空语音运行目录已初始化。启动容器后，在服务器生成管理口令设置码。")


def ensure_tls(lan_ip):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.x509.oid import NameOID

    tls = STATE / "tls"
    cert, key = tls / "server.crt", tls / "server.key"
    tls.mkdir(mode=0o700, parents=True, exist_ok=True)
    if cert.exists() != key.exists():
        sys.exit("TLS 证书或私钥缺失，请恢复持久化目录中的完整证书对。")
    if not cert.exists():
        private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, str(lan_ip))])
        now = datetime.now(timezone.utc)
        certificate = (
            x509.CertificateBuilder()
            .subject_name(subject)
            .issuer_name(subject)
            .public_key(private_key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(minutes=5))
            .not_valid_after(now + timedelta(days=825))
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(lan_ip)]), critical=False)
            .sign(private_key, hashes.SHA256())
        )
        with tempfile.TemporaryDirectory(dir=tls) as temporary:
            pending = Path(temporary)
            (pending / key.name).write_bytes(private_key.private_bytes(
                serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
            ))
            (pending / cert.name).write_bytes(certificate.public_bytes(serialization.Encoding.PEM))
            (pending / key.name).chmod(0o600)
            (pending / key.name).replace(key)
            (pending / cert.name).replace(cert)
    os.environ["VOICE_GATEWAY_TLS_CERT"] = str(cert)
    os.environ["VOICE_GATEWAY_TLS_KEY"] = str(key)


def bootstrap():
    try:
        lan_ip = ipaddress.IPv4Address(os.environ.get("VOICE_LAN_IP", ""))
    except ValueError:
        sys.exit("请在 Compose 的 VOICE_LAN_IP 中填入 NAS 的局域网 IPv4。")
    if lan_ip.is_unspecified or lan_ip.is_loopback or lan_ip.is_multicast:
        sys.exit("VOICE_LAN_IP 必须是其他局域网设备可以访问的 NAS 地址。")

    port = os.environ.get("VOICE_HTTPS_PORT", "19443")
    if not port.isascii() or not port.isdecimal() or len(port) > 5 or not 1 <= int(port) <= 65535:
        sys.exit("VOICE_HTTPS_PORT 必须是 1 到 65535 之间的 HTTPS 宿主机端口。")

    STATE.mkdir(mode=0o700, parents=True, exist_ok=True)
    with (STATE / ".bootstrap.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        check_models()
        setup(["--ip", str(lan_ip), "--skip-models"], announce=False)
        ensure_tls(lan_ip)
    os.environ["VOICE_NAS_MANAGEMENT_URL"] = f"https://{lan_ip}:{int(port)}/gateway"


def main():
    command, *args = sys.argv[1:] or ["serve"]
    if command == "setup":
        setup(args)
    elif command == "download-models" and not args:
        download_models()
    elif command == "check-models" and not args:
        check_models()
    elif command in ("serve", "nas-serve") and not args:
        if command == "nas-serve":
            bootstrap()
        if not CONFIG.is_file():
            sys.exit("请使用新的 /data/voice-bridge 数据挂载并先运行 setup --ip <局域网 IP>。")
        ca_file = os.environ.get("VOICE_AG_CA_FILE", "").strip()
        if not ca_file or not Path(ca_file).is_file():
            os.environ.pop("VOICE_AG_CA_FILE", None)
        os.chdir(SERVER)
        os.execv(sys.executable, [sys.executable, "app.py"])
    else:
        sys.exit("用法: voice_bridge.py setup --ip <局域网 IP> | download-models | check-models | serve | nas-serve")


if __name__ == "__main__":
    main()
