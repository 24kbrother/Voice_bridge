"""Persist a voice-device authorization and renew short-lived AG access in memory."""
import hashlib
import json
import os
import re
import socket
import ssl
import tempfile
import threading
import time
import uuid
from pathlib import Path
from urllib.parse import urlsplit

import httpx

PATH = Path("/data/voice-bridge/private/ag-voice-authorization.json")
TRUSTED_CERT_PATH = Path("/data/voice-bridge/private/ag-trusted-cert.pem")
_lock = threading.RLock()
_cached = {}
_states = {}
_seen_boards = {}


class PairingError(Exception):
    pass


def _load():
    try:
        return json.loads(PATH.read_text())
    except FileNotFoundError:
        return {}


def _save(data):
    PATH.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", dir=PATH.parent, delete=False) as handle:
        temporary = handle.name
        try:
            json.dump(data, handle, ensure_ascii=False)
            handle.flush()
            os.fsync(handle.fileno())
            os.replace(temporary, PATH)
        finally:
            Path(temporary).unlink(missing_ok=True)


def tls_verification():
    ca_file = os.environ.get("VOICE_AG_CA_FILE")
    if ca_file and Path(ca_file).is_file():
        return ssl.create_default_context(cafile=ca_file)
    if TRUSTED_CERT_PATH.is_file():
        return ssl.create_default_context(cafile=str(TRUSTED_CERT_PATH))
    return True


def _fetch_peer_cert(origin: str) -> dict:
    origin = _origin(origin)
    parsed = urlsplit(origin)
    host = parsed.hostname
    port = parsed.port or 443
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    try:
        with socket.create_connection((host, port), timeout=6) as sock:
            with ctx.wrap_socket(sock, server_hostname=host) as ssock:
                der = ssock.getpeercert(binary_form=True)
    except (OSError, ssl.SSLError):
        raise PairingError("无法连接 AG Pro 获取证书，请检查地址和网络。") from None
    if not der:
        raise PairingError("AG Pro 未返回有效证书。")
    digest = hashlib.sha256(der).digest()
    fingerprint = ":".join(f"{b:02X}" for b in digest)
    pem = ssl.DER_cert_to_PEM_cert(der)
    return {"origin": origin, "fingerprint": fingerprint, "pem": pem}


def probe_cert(origin: str) -> dict:
    info = _fetch_peer_cert(origin)
    return {"origin": info["origin"], "fingerprint": info["fingerprint"]}


def trust_cert(origin: str, fingerprint: str) -> dict:
    if not isinstance(fingerprint, str) or not fingerprint.strip():
        raise PairingError("缺少待确认的证书指纹。")
    info = _fetch_peer_cert(origin)
    if info["fingerprint"].upper() != fingerprint.strip().upper():
        raise PairingError("AG Pro 证书指纹与当前展示不一致，请重新拉取确认。")
    TRUSTED_CERT_PATH.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", dir=TRUSTED_CERT_PATH.parent, delete=False, encoding="utf-8") as handle:
        temporary = handle.name
        try:
            handle.write(info["pem"])
            handle.flush()
            os.fsync(handle.fileno())
            os.chmod(temporary, 0o600)
            os.replace(temporary, TRUSTED_CERT_PATH)
        finally:
            Path(temporary).unlink(missing_ok=True)
    return {"origin": info["origin"], "fingerprint": info["fingerprint"], "trusted": True}


def _post(origin, action, *, token=None, body=None):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    try:
        with httpx.Client(timeout=8, trust_env=False, verify=tls_verification()) as client:
            response = client.post(f"{origin}/api/v1/agent/voice-devices/{action}", json=body, headers=headers)
    except (httpx.HTTPError, OSError, ValueError):
        raise PairingError("无法连接 AG Pro，请检查 HTTPS 地址和证书。") from None
    if response.status_code in (401, 403):
        raise PermissionError("AG Pro 已拒绝此授权或配对码。")
    try:
        response.raise_for_status()
        return response.json()
    except (httpx.HTTPError, ValueError):
        raise PairingError("AG Pro 暂时无法完成操作。") from None


def _origin(value):
    if not isinstance(value, str):
        raise PairingError("请输入 AG Pro 的 HTTPS 地址。")
    try:
        parsed = urlsplit(value.strip())
        if parsed.scheme == "https" and parsed.hostname and parsed.path in ("", "/") and not (
            parsed.username or parsed.password or parsed.query or parsed.fragment
        ):
            return f"https://{parsed.netloc}"
    except ValueError:
        pass
    raise PairingError("请输入 AG Pro 的 HTTPS 地址。")


def _records():
    data = _load()
    if "devices" in data:
        return data
    device_id = data.get("sourceDeviceId")
    return {"voiceGatewayId": data.get("voiceGatewayId"),
            "devices": {device_id: data} if device_id else {}}


def status(device_id=None):
    records = _records()["devices"]
    if device_id is None and len(records) == 1:
        device_id = next(iter(records))
    record = records.get(device_id, {})
    return {
        "state": _states.get(device_id, "unchecked") if record.get("credential") else "unpaired",
        "origin": record.get("origin"),
        "memberName": record.get("memberName"),
        "voiceGatewayId": record.get("voiceGatewayId"),
        "voiceDeviceId": record.get("voiceDeviceId"),
    }


def note_board(device_id, client_id):
    if device_id and client_id:
        _seen_boards[device_id] = client_id


def seen_boards():
    return _seen_boards.copy()


def device_ids():
    return _records()["devices"].keys()


def binding(device_id):
    record = _records()["devices"].get(device_id)
    if record and record.get("managed"):
        return record


def pair(origin, code, device_id, *, client_id=None):
    origin = _origin(origin)
    if not isinstance(code, str) or not re.fullmatch(r"[A-Za-z0-9_-]{32}", code.strip()):
        raise PairingError("请输入 AG Pro 生成的配对码。")
    with _lock:
        data = _records()
        previous = data["devices"].get(device_id, {})
        if previous.get("credential"):
            raise PairingError("请先解除当前授权，再重新配对。")
        gateway_id = data["voiceGatewayId"] or str(uuid.uuid4())
        speaker_id = previous.get("voiceDeviceId") or str(uuid.uuid4())
        data["voiceGatewayId"] = gateway_id
        identity = {"voiceGatewayId": gateway_id, "voiceDeviceId": speaker_id, "sourceDeviceId": device_id,
                    "managed": previous.get("managed", False)}
        if client_id:
            identity["clientId"] = client_id
        data["devices"][device_id] = identity
        _save(data)
        result = _post(origin, "pair", body={
            "pairingCode": code.strip(), "voiceGatewayId": gateway_id, "voiceDeviceId": speaker_id,
        })
        if (not isinstance(result, dict) or result.get("voiceGatewayId") != gateway_id or
                result.get("voiceDeviceId") != speaker_id or not isinstance(result.get("memberName"), str) or
                not isinstance(result.get("deviceCredential"), str) or
                not re.fullmatch(r"[A-Za-z0-9_-]{32}", result["deviceCredential"])):
            raise PairingError("AG Pro 返回的授权信息无效。")
        data["devices"][device_id] = identity | {
            "origin": origin, "credential": result["deviceCredential"],
            "memberName": result["memberName"], "managed": True,
        }
        _save(data)
        _cached.pop(device_id, None)
        _states[device_id] = "connected"


def access(record, *, rejected=None, force=False):
    device_id = record["sourceDeviceId"]
    with _lock:
        if binding(device_id) != record:
            raise PairingError("语音授权已更改，请重新唤醒。")
        credential = record.get("credential")
        if not credential:
            raise PairingError("请在悟空语音管理页重新配对 AG Pro。")
        cached = _cached.get(device_id)
        if (not force and cached and cached[0] == credential and cached[1] != rejected and
                cached[2] > time.monotonic() + 30):
            return cached[1]
        try:
            result = _post(record["origin"], "renew", token=credential)
            token = result["accessToken"]
            expiry = result["expiresIn"]
            if not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9_-]{32}", token) or type(expiry) is not int or expiry <= 0:
                raise ValueError
        except PermissionError:
            _cached.pop(device_id, None)
            _states[device_id] = "revoked"
            raise PairingError("AG Pro 授权已失效，请重新配对。") from None
        except (PairingError, KeyError, ValueError, TypeError):
            _states[device_id] = "unavailable"
            raise PairingError("暂时无法续期 AG Pro 授权。") from None
        _cached[device_id] = (credential, token, time.monotonic() + expiry)
        _states[device_id] = "connected"
        return token


def verify(device_id=None):
    devices = _records()["devices"]
    if device_id is None and len(devices) == 1:
        device_id = next(iter(devices))
    record = devices.get(device_id, {})
    if not record.get("credential"):
        raise PairingError("请先配对 AG Pro。")
    access(record, force=True)


def unlink(device_id=None):
    with _lock:
        data = _records()
        devices = data["devices"]
        if device_id is None and len(devices) == 1:
            device_id = next(iter(devices))
        record = devices.get(device_id, {})
        if not record.get("credential"):
            return
        try:
            _post(record["origin"], "unlink", token=record["credential"])
        except PermissionError:
            pass
        devices[device_id] = {key: record[key] for key in
                              ("voiceGatewayId", "voiceDeviceId", "sourceDeviceId", "managed", "clientId")
                              if key in record}
        _save(data)
        _cached.pop(device_id, None)
        _states.pop(device_id, None)
