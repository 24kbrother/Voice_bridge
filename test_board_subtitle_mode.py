"""Regression coverage for per-board screen subtitle mode in Voice_bridge."""
import asyncio
import importlib.util
import json
import sys
import tempfile
import types
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch


ROOT = Path(__file__).parent
SERVER_ROOT = ROOT / "overlays/xiaozhi-server"
SETTINGS_SRC = SERVER_ROOT / "core/gateway/settings.py"
PAGE_HTML = SERVER_ROOT / "core/gateway/page.html"
SEND_AUDIO_SRC = SERVER_ROOT / "core/handle/sendAudioHandle.py"


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class FakeWebsocket:
    def __init__(self):
        self.sent = []

    async def send(self, payload):
        self.sent.append(payload)


class BoardSubtitleModeTest(unittest.TestCase):
    def test_settings_default_and_persist(self):
        settings = load_module("test_sub_settings", SETTINGS_SRC)
        with tempfile.TemporaryDirectory() as tmp:
            settings.PATH = Path(tmp) / "gateway_settings.json"
            self.assertEqual(settings.board_subtitle_mode("dev-box3"), "off")

            self.assertEqual(settings.set_board_subtitle_mode("dev-box3", "ASR"), "asr")
            self.assertEqual(settings.board_subtitle_mode("dev-box3"), "asr")
            self.assertEqual(settings.board_subtitle_mode("other-board"), "off")

            self.assertEqual(settings.set_board_subtitle_mode("dev-box3", "all"), "all")
            self.assertEqual(settings.board_subtitle_mode("dev-box3"), "all")

            with self.assertRaises(settings.SettingError):
                settings.set_board_subtitle_mode("dev-box3", "invalid")

    def test_send_audio_handle_filters_by_subtitle_mode(self):
        settings = load_module("test_sub_settings2", SETTINGS_SRC)
        with tempfile.TemporaryDirectory() as tmp:
            settings.PATH = Path(tmp) / "gateway_settings.json"

            fake_core = types.ModuleType("core")
            fake_utils = types.ModuleType("core.utils")
            fake_text_utils = types.ModuleType("core.utils.textUtils")
            fake_text_utils.check_emoji = lambda text: text
            fake_text_utils.get_string_no_punctuation_or_emoji = lambda text: text
            fake_util = types.ModuleType("core.utils.util")
            fake_util.audio_to_data = AsyncMock(return_value=[])
            fake_dto = types.ModuleType("core.providers.tts.dto.dto")
            fake_dto.SentenceType = SimpleNamespace(FIRST=0, MIDDLE=1, LAST=2)
            fake_rate = types.ModuleType("core.utils.audioRateController")
            fake_rate.AudioRateController = object
            fake_gateway = types.ModuleType("core.gateway")
            fake_gateway.status = SimpleNamespace(
                is_bridge=lambda dev_id: dev_id == "xiaoai-1",
                note_audio=lambda conn: None,
            )
            fake_gateway.settings = settings
            fake_gateway.waiting = SimpleNamespace(
                note_sentence=lambda conn, text: None,
                note_stop=lambda conn: None,
            )

            modules = {
                "core": fake_core,
                "core.utils": fake_utils,
                "core.utils.textUtils": fake_text_utils,
                "core.utils.util": fake_util,
                "core.providers": types.ModuleType("core.providers"),
                "core.providers.tts": types.ModuleType("core.providers.tts"),
                "core.providers.tts.dto": types.ModuleType("core.providers.tts.dto"),
                "core.providers.tts.dto.dto": fake_dto,
                "core.utils.audioRateController": fake_rate,
                "core.gateway": fake_gateway,
                "core.gateway.settings": settings,
                "core.gateway.waiting": fake_gateway.waiting,
                "opuslib_next": types.ModuleType("opuslib_next"),
            }
            with patch.dict(sys.modules, modules):
                send_audio = load_module("test_sub_send_audio", SEND_AUDIO_SRC)

                async def run_cases():
                    ws = FakeWebsocket()
                    conn = SimpleNamespace(
                        device_id="box3-1",
                        session_id="sess-1",
                        sentence_id="s-1",
                        config={},
                        websocket=ws,
                        client_is_speaking=False,
                    )
                    # Default 'off': stt carries empty text (triggers Thinking eyes), sentence_start skipped
                    await send_audio.send_stt_message(conn, "打开客厅灯")
                    await send_audio.send_tts_message(conn, "sentence_start", "好的，已打开客厅灯")
                    msgs = [json.loads(x) for x in ws.sent]
                    self.assertEqual(msgs[0], {"type": "stt", "text": "", "session_id": "sess-1"})
                    self.assertEqual(msgs[1], {"type": "tts", "state": "start", "session_id": "sess-1"})
                    self.assertEqual(len(msgs), 2)

                    # 'asr': stt carries recognized text, sentence_start still skipped
                    ws.sent.clear()
                    settings.set_board_subtitle_mode("box3-1", "asr")
                    await send_audio.send_stt_message(conn, "打开客厅灯")
                    await send_audio.send_tts_message(conn, "sentence_start", "好的，已打开客厅灯")
                    msgs = [json.loads(x) for x in ws.sent]
                    self.assertEqual(msgs[0]["text"], "打开客厅灯")
                    self.assertEqual(len(msgs), 2)

                    # 'all': both stt and sentence_start are forwarded
                    ws.sent.clear()
                    settings.set_board_subtitle_mode("box3-1", "all")
                    await send_audio.send_stt_message(conn, "打开客厅灯")
                    await send_audio.send_tts_message(conn, "sentence_start", "好的，已打开客厅灯")
                    msgs = [json.loads(x) for x in ws.sent]
                    self.assertEqual(len(msgs), 3)
                    self.assertEqual(msgs[2]["state"], "sentence_start")
                    self.assertEqual(msgs[2]["text"], "好的，已打开客厅灯")

                    # Bridge (XiaoAi speaker) always stays 'all' regardless of board default
                    ws.sent.clear()
                    bridge_conn = SimpleNamespace(
                        device_id="xiaoai-1",
                        session_id="sess-2",
                        sentence_id="s-2",
                        config={},
                        websocket=ws,
                        client_is_speaking=False,
                    )
                    await send_audio.send_stt_message(bridge_conn, "播放音乐")
                    await send_audio.send_tts_message(bridge_conn, "sentence_start", "正在播放")
                    msgs = [json.loads(x) for x in ws.sent]
                    self.assertEqual(len(msgs), 3)
                    self.assertEqual(msgs[0]["text"], "播放音乐")
                    self.assertEqual(msgs[2]["text"], "正在播放")

                asyncio.run(run_cases())

    def test_page_html_has_subtitle_mode_controls(self):
        html = PAGE_HTML.read_text(encoding="utf-8")
        self.assertIn("board_subtitle_mode", html)
        self.assertIn("仅显示识别", html)
        self.assertIn("全部显示", html)
        self.assertIn("data-wake-del", html)
        self.assertIn("data-wake-add", html)
        self.assertIn("data-wake-save", html)
        self.assertIn("wakeDrafts", html)

    def test_page_py_exposes_board_wake_words_list(self):
        page_src = (SERVER_ROOT / "core/gateway/page.py").read_text(encoding="utf-8")
        self.assertIn('board["wake_words"] = words', page_src)
        self.assertIn('board["wake_words_pending"] = pending', page_src)


if __name__ == "__main__":
    unittest.main()
