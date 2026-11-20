"""Persist a voice-device authorization and renew short-lived AG access in memory."""
import json
import os
import re
import ssl
import tempfile
import threading
import time
import uuid
from pathlib import Path
from urllib.parse import urlsplit

import httpx

PATH = Path("/data/voice-bridge/private/ag-voice-authorization.json")
_lock = threading.RLock()
_cached = None
_state = "unpaired"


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
    return ssl.create_default_context(cafile=ca_file) if ca_file else True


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


def status():
    # A read of the atomically replaced file does not wait for network I/O during polling.
    record = _load()
    return {
        "state": (_state if _state != "unpaired" else "unchecked") if record.get("credential") else "unpaired",
        "origin": record.get("origin"),
        "memberName": record.get("memberName"),
        "voiceGatewayId": record.get("voiceGatewayId"),
        "voiceDeviceId": record.get("voiceDeviceId"),
    }


def binding(device_id):
    record = _load()
    if record.get("managed") and record.get("sourceDeviceId") == device_id:
        return record


def pair(origin, code, device_id):
    global _cached, _state
    origin = _origin(origin)
    if not isinstance(code, str) or not re.fullmatch(r"[A-Za-z0-9_-]{32}", code.strip()):
        raise PairingError("请输入 AG Pro 生成的配对码。")
    with _lock:
        previous = _load()
        if previous.get("credential"):
            raise PairingError("请先解除当前授权，再重新配对。")
        gateway_id = previous.get("voiceGatewayId") or str(uuid.uuid4())
        speaker_id = previous.get("voiceDeviceId") if previous.get("sourceDeviceId") == device_id else None
        speaker_id = speaker_id or str(uuid.uuid4())
        if not previous.get("voiceGatewayId") or previous.get("voiceDeviceId") != speaker_id:
            _save({"voiceGatewayId": gateway_id, "voiceDeviceId": speaker_id, "sourceDeviceId": device_id,
                   "managed": previous.get("managed", False)})
        result = _post(origin, "pair", body={
            "pairingCode": code.strip(), "voiceGatewayId": gateway_id, "voiceDeviceId": speaker_id,
        })
        if (not isinstance(result, dict) or result.get("voiceGatewayId") != gateway_id or
                result.get("voiceDeviceId") != speaker_id or not isinstance(result.get("memberName"), str) or
                not isinstance(result.get("deviceCredential"), str) or
                not re.fullmatch(r"[A-Za-z0-9_-]{32}", result["deviceCredential"])):
            raise PairingError("AG Pro 返回的授权信息无效。")
        _save({
            "origin": origin, "credential": result["deviceCredential"], "memberName": result["memberName"], "managed": True,
            "voiceGatewayId": gateway_id, "voiceDeviceId": speaker_id, "sourceDeviceId": device_id,
        })
        _cached = None
        _state = "connected"


def access(record, *, rejected=None, force=False):
    global _cached, _state
    with _lock:
        if _load() != record:
            raise PairingError("语音授权已更改，请重新唤醒。")
        credential = record.get("credential")
        if not credential:
            raise PairingError("请在悟空语音管理页重新配对 AG Pro。")
        if (not force and _cached and _cached[0] == credential and _cached[1] != rejected and
                _cached[2] > time.monotonic() + 30):
            return _cached[1]
        try:
            result = _post(record["origin"], "renew", token=credential)
            token = result["accessToken"]
            expiry = result["expiresIn"]
            if not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9_-]{32}", token) or type(expiry) is not int or expiry <= 0:
                raise ValueError
        except PermissionError:
            _cached = None
            _state = "revoked"
            raise PairingError("AG Pro 授权已失效，请重新配对。") from None
        except (PairingError, KeyError, ValueError, TypeError):
            _state = "unavailable"
            raise PairingError("暂时无法续期 AG Pro 授权。") from None
        _cached = (credential, token, time.monotonic() + expiry)
        _state = "connected"
        return token


def verify():
    record = _load()
    if not record.get("credential"):
        raise PairingError("请先配对 AG Pro。")
    access(record, force=True)


def unlink():
    global _cached, _state
    with _lock:
        record = _load()
        if not record.get("credential"):
            return
        try:
            _post(record["origin"], "unlink", token=record["credential"])
        except PermissionError:
            pass
        _save({key: record[key] for key in ("voiceGatewayId", "voiceDeviceId", "sourceDeviceId", "managed")})
        _cached = None
        _state = "unpaired"
