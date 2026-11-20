"""Send the current speaker utterance to Aura Grid's existing agent."""
from dataclasses import dataclass
from pathlib import Path
import threading
import uuid
from asyncio import AbstractEventLoop
from collections.abc import Callable

import httpx
from core.providers.llm.base import LLMProviderBase

SUCCESS_EARCON = "米洛操作成功提示音"


@dataclass
class SpeakerBinding:
    conversation_id: str
    gateway_id: str
    speaker_id: str
    loop: AbstractEventLoop
    on_end: Callable[[], None]
    turn_id: str = ""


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
        binding = SpeakerBinding(conversation_id, gateway_id, speaker_id, loop, on_end)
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
        turn_id = str(uuid.uuid4())
        with self._binding_lock:
            binding = self._bindings.get(session_id)
            if binding:
                binding.turn_id = turn_id
        request = {"message": message, "sessionId": f"oh2p:{session_id}"}
        if binding:
            request["sessionId"] = f"oh2p:{binding.conversation_id}"
            request["voiceContext"] = {
                "protocolVersion": 1, "gatewayId": binding.gateway_id, "speakerId": binding.speaker_id,
                "conversationId": binding.conversation_id, "turnId": turn_id,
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
                    result = {"reply": "Aura Grid 登录已失效。"}
                else:
                    response.raise_for_status()
                    result = response.json()
                if not isinstance(result, dict):
                    raise ValueError("Invalid Aura response")
        except (httpx.HTTPError, ValueError):
            result = {"reply": "暂时无法连接 Aura Grid 管家。"}
        if binding:
            def is_current():
                with self._binding_lock:
                    return self._bindings.get(session_id) is binding and binding.turn_id == turn_id

            def end_if_current():
                if is_current():
                    binding.on_end()

            if not is_current():
                return
            actions = result.get("terminalActions")
            for action in actions if isinstance(actions, list) else []:
                if (isinstance(action, dict) and action.get("type") == "end_conversation"
                        and action.get("speakerId") == binding.speaker_id
                        and action.get("conversationId") == binding.conversation_id
                        and action.get("turnId") == turn_id
                        and action.get("parameters") == {"acknowledgement": "earcon"}):
                    binding.loop.call_soon_threadsafe(end_if_current)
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
