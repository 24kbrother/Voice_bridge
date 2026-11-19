"""Send the current speaker utterance to Aura Grid's existing agent."""
from pathlib import Path
import threading
import uuid

import httpx
from core.providers.llm.base import LLMProviderBase

SUCCESS_EARCON = "米洛操作成功提示音"


class LLMProvider(LLMProviderBase):
    def __init__(self, config):
        self.endpoint = config["origin"].rstrip("/") + "/api/v1/agent/chat"
        self.token_file = Path(config["token_file"])
        self._bindings = {}
        self._binding_lock = threading.Lock()

    def bind_speaker(self, session_id, conversation_id, config, loop, on_end):
        gateway_id = config.get("gateway_id")
        speaker_id = config.get("speaker_id")
        if not gateway_id or not speaker_id:
            return None
        binding = (conversation_id, gateway_id, speaker_id, loop, on_end)
        with self._binding_lock:
            self._bindings[session_id] = binding

        def remove():
            with self._binding_lock:
                if self._bindings.get(session_id) is binding:
                    self._bindings.pop(session_id)

        return remove

    def response(self, session_id, dialogue, **kwargs):
        message = next(
            (entry["content"] for entry in reversed(dialogue) if entry["role"] == "user"),
            "",
        )
        if not message:
            return
        try:
            token = self.token_file.read_text().strip()
            if not token:
                raise OSError("Missing agent token")
        except OSError:
            yield "Aura Grid 管家还没有登录。"
            return
        with self._binding_lock:
            binding = self._bindings.get(session_id)
        request = {"message": message, "sessionId": f"oh2p:{session_id}"}
        if binding:
            conversation_id, gateway_id, speaker_id, loop, on_end = binding
            request["sessionId"] = f"oh2p:{conversation_id}"
            request["voiceContext"] = {
                "protocolVersion": 1, "gatewayId": gateway_id, "speakerId": speaker_id,
                "conversationId": conversation_id, "turnId": str(uuid.uuid4()),
                "requestId": str(uuid.uuid4()), "capabilities": ["end_conversation"],
            }
        try:
            with httpx.Client(timeout=45, trust_env=False) as client:
                response = client.post(
                    self.endpoint,
                    headers={"Authorization": f"Bearer {token}"},
                    json=request,
                )
                if response.status_code == 401:
                    yield "Aura Grid 登录已失效。"
                    return
                response.raise_for_status()
                result = response.json()
                if not isinstance(result, dict):
                    raise ValueError("Invalid Aura response")
        except (httpx.HTTPError, ValueError):
            yield "暂时无法连接 Aura Grid 管家。"
            return
        if binding:
            with self._binding_lock:
                if self._bindings.get(session_id) is not binding:
                    return
            for action in result.get("terminalActions") or []:
                if (isinstance(action, dict) and action.get("type") == "end_conversation"
                        and action.get("speakerId") == speaker_id
                        and action.get("conversationId") == conversation_id
                        and action.get("turnId") == request["voiceContext"]["turnId"]
                        and action.get("parameters") == {"acknowledgement": "earcon"}):
                    loop.call_soon_threadsafe(on_end)
                    return
        reply = result.get("reply")
        outcome = result.get("outcome")
        if outcome == "success" and (not reply or result.get("speak") is False):
            yield SUCCESS_EARCON
        elif reply:
            yield reply
        elif outcome == "blocked":
            yield "这项操作被拦截了。"
        elif outcome == "partial":
            yield "有一部分操作没能完成。"
        elif outcome == "failed":
            yield "这项操作没能完成。"
        else:
            yield "管家没有提供执行结果。"
