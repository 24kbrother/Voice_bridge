"""Offline regressions for speaker exit; runs without a speaker or upstream server."""
import asyncio
import importlib
import importlib.util
from pathlib import Path
import tempfile
from types import ModuleType, SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock, patch


def load_overlay():
    modules = {}
    for name in (
        "opuslib_next", "config.logger", "core.gateway",
        "core.gateway.xiaoai.protocol", "core.providers.llm.base",
    ):
        modules[name] = ModuleType(name)
    modules["config.logger"].setup_logging = Mock()
    modules["core.gateway"].status = Mock()
    modules["core.gateway.xiaoai.protocol"].PLAY_CONFIG = {"sample_rate": 24000}
    modules["opuslib_next"].Encoder = Mock()
    modules["opuslib_next"].APPLICATION_VOIP = 2048
    modules["core.providers.llm.base"].LLMProviderBase = object
    with patch.dict("sys.modules", modules):
        spec = importlib.util.spec_from_file_location(
            "speaker_device", Path(__file__).with_name("speaker-device.py"),
        )
        device = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(device)
        return device, importlib.import_module("aura")


overlay, aura = load_overlay()


class VoiceExitTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.link = SimpleNamespace(stop_play=AsyncMock())
        self.device = overlay.SpeakerDevice(self.link, SimpleNamespace(config={}), "s", "localhost", "米洛")
        self.device.player.close()
        self.device.player = Mock(play_end=0)
        self.device.player.busy.return_value = False
        self.addAsyncCleanup(self.device.close)

    def connect_fake(self):
        device = self.device
        device.socket = overlay.VirtualSocket({}, "localhost", AsyncMock(), Mock())
        device.handler = SimpleNamespace(session_id="handler")
        device.state = "listening"
        device.mic_open = True
        device.mic.extend(b"mic")
        device.interrupt_audio.extend(b"barge-in")
        device.socket.put(b"queued audio")
        return device.socket

    async def check_ended(self, socket, generation):
        device = self.device
        self.assertEqual(device.state, "idle")
        self.assertTrue(socket.closed)
        self.assertIsNone(device.conversation_id)
        self.assertFalse(device.mic or device.interrupt_audio or device.mic_open)
        device.on_mic(b"more audio")
        self.assertFalse(device.mic)
        self.assertFalse(await device.start_listening(generation=generation))
        with self.assertRaises(StopAsyncIteration):
            await anext(socket)
        self.assertGreater(await device.wake_conversation(), generation)
        self.assertTrue(device.conversation_id)
        self.connect_fake()
        self.assertTrue(await device.start_listening(expect_playback=False))
        self.assertEqual(device.state, "listening")

    async def test_exact_local_exit_and_next_wake(self):
        for text in ("好的退下", "嘿，退下", "没你事了", "没你什么事了退下", "没你什么事了，你退下吧", "你退下吧", "不用了，退下", "你休息吧", "。你不用管了啊！"):
            with self.subTest(text=text):
                generation = await self.device.wake_conversation()
                socket = self.connect_fake()
                self.assertTrue(await self.device._local_intent(text, generation))
                await self.check_ended(socket, generation)

    async def test_non_exit_and_barge_in(self):
        device = self.device
        generation = await device.wake_conversation()
        self.connect_fake()
        for text in ("不要退下", "没你什么事了，不要退下", "他说没你什么事了退下", "没你什么事了退下再关灯", "他说你退下吧", "不用了", "晚安", "晚安以后关灯", "别说话了，回待机"):
            self.assertFalse(await device._local_intent(text, generation))
        device.barged_in = True
        self.assertTrue(await device._local_intent("别说话了。", generation))
        self.assertEqual(device.state, "listening")
        self.assertTrue(device.connected())
        self.link.stop_play.assert_not_awaited()

    async def test_terminal_action_validation_and_latest_turn(self):
        device = self.device
        generation = await device.wake_conversation()
        socket = self.connect_fake()
        callbacks = []
        loop = SimpleNamespace(call_soon_threadsafe=callbacks.append)
        with tempfile.TemporaryDirectory() as directory:
            token = Path(directory) / "token"
            token.write_text("test")
            provider = aura.LLMProvider({"origin": "http://localhost", "token_file": str(token)})
            config = {"speaker_id": "speaker", "gateway_id": "gateway"}
            device.remove_voice_binding = provider.bind_speaker(
                "handler", device.conversation_id, config, loop, lambda: device._queue_end(generation),
            )
            dialogue = [{"role": "user", "content": "可以回去待命了"}]

            def request(overrides=None, terminal=True):
                def post(*args, **kwargs):
                    voice = kwargs["json"]["voiceContext"]
                    action = {
                        "type": "end_conversation", "speakerId": voice["speakerId"],
                        "conversationId": voice["conversationId"], "turnId": voice["turnId"],
                        "parameters": {"acknowledgement": "earcon"},
                        **(overrides or {}),
                    }
                    payload = {"reply": "旧版可继续回复"}
                    if terminal:
                        payload["terminalActions"] = [action]
                    return SimpleNamespace(status_code=200, raise_for_status=lambda: None, json=lambda: payload)

                with patch.object(aura.httpx, "Client") as client:
                    client.return_value.__enter__.return_value.post.side_effect = post
                    return list(provider.response("handler", dialogue))

            for key in ("speakerId", "conversationId", "turnId"):
                self.assertEqual(request({key: "stale"}), ["旧版可继续回复"])
            self.assertEqual(callbacks, [])
            self.assertEqual(request(), [])
            self.assertEqual(request(terminal=False), ["旧版可继续回复"])
            callbacks.pop()()
            self.assertIsNone(device.end_task)
            self.assertEqual(request(), [])
            callbacks.pop()()
            await device.end_task
            await self.check_ended(socket, generation)

    async def test_wake_reuses_conversation_id_within_resume_window_and_rotates_after(self):
        now = [1000.0]
        self.device.clock = lambda: now[0]

        gen1 = await self.device.wake_conversation()
        cid1 = self.device.conversation_id
        self.assertTrue(cid1)

        # 15 秒后误触发唤醒或待机后重新唤醒 -> 复用 conversation_id，同时递增 generation
        now[0] += 15.0
        gen2 = await self.device.wake_conversation()
        self.assertGreater(gen2, gen1)
        self.assertEqual(self.device.conversation_id, cid1)

        # 超过 90 秒窗口后再唤醒 -> 轮换全新 conversation_id
        now[0] += overlay.CONVERSATION_RESUME_TTL + 1.0
        gen3 = await self.device.wake_conversation()
        self.assertGreater(gen3, gen2)
        self.assertNotEqual(self.device.conversation_id, cid1)

        # 主动结束对话后，即使 1 秒内再次唤醒也必须换新 conversation_id
        cid3 = self.device.conversation_id
        await self.device.end_conversation(gen3)
        self.assertIsNone(self.device.conversation_id)
        now[0] += 1.0
        await self.device.wake_conversation()
        self.assertTrue(self.device.conversation_id)
        self.assertNotEqual(self.device.conversation_id, cid3)


if __name__ == "__main__":
    unittest.main()
