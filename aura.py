"""Send the current speaker utterance to Aura Grid's existing agent."""
from pathlib import Path

import httpx
from core.providers.llm.base import LLMProviderBase

SUCCESS_EARCON = "米洛操作成功提示音"


class LLMProvider(LLMProviderBase):
    def __init__(self, config):
        self.endpoint = config["origin"].rstrip("/") + "/api/v1/agent/chat"
        self.token_file = Path(config["token_file"])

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
        try:
            with httpx.Client(timeout=45, trust_env=False) as client:
                response = client.post(
                    self.endpoint,
                    headers={"Authorization": f"Bearer {token}"},
                    json={"message": message, "sessionId": f"oh2p:{session_id}"},
                )
                if response.status_code == 401:
                    yield "Aura Grid 登录已失效。"
                    return
                response.raise_for_status()
                result = response.json()
        except (httpx.HTTPError, ValueError):
            yield "暂时无法连接 Aura Grid 管家。"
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
