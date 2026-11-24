"""音箱当成一块小智板子接进后端（G19i 第 3 步）。

ConnectionHandler 只用到 websocket 的几样东西（请求头和路径、对方地址、逐条收消息、send、close），
这里给它一个进程内的 VirtualSocket：板子发给后端的消息由我们塞进去，后端发给板子的交给 SpeakerDevice 处理。
后端那边的识别、网关、TTS、等待和待汇报全部照用，和板子一样。

音箱这一端照板子固件的做法，只有三种状态：
- idle：后端认唤醒词（wake.py）。认出来就回"在"，连上后端（没连着的话）、发 listen start（auto），转到 listening。
- listening：麦克风编成 opus 发给后端，后端自己判断说完（Silero VAD）。后端回 stt 或开始说话就不再发；
  10 秒没认出一句话就回 idle。认出一句话（stt）以后是 thinking，20 秒后端还没开始说也回 idle。
- speaking：后端发 tts start 以后。opus 解码成 24 kHz PCM，分段、按播放速度发给音箱（一次发多了音箱会丢，
  见 protocol.py）。tts stop 并且声音放完以后回 idle：和宗主板子一样，回答完直接待机。
没在 listening 时后端发来的声音（比如 Bot 晚到的回答）照样放。说的时候喊唤醒词就打断（server.py 回"在"前调 interrupt）。
"""
import asyncio
import json
import math
import re
import struct
import time
import uuid
from types import SimpleNamespace

import opuslib_next

from config.logger import setup_logging
from core.gateway import status
from core.gateway.xiaoai.protocol import PLAY_CONFIG

TAG = __name__
logger = setup_logging()

BOARD_TYPE = "open-xiaoai"
MIC_RATE = 16000
FRAME_MS = 60
FRAME_BYTES = MIC_RATE * FRAME_MS // 1000 * 2
LISTEN_TIMEOUT = 10        # 唤醒后这么久没认出一句话就回 idle
THINK_TIMEOUT = 20         # 认出一句话以后这么久后端还没开始说就回 idle（Bot 晚到的回答之后照样放）
CONVERSATION_RESUME_TTL = 90  # 自然待机或对话中误唤醒，在此秒数内复用原 conversation_id 以保留短时上下文与纠错
# 开始听：等音箱真的放完（录音的 ch3 静下来）再过这么久才把麦克风发给后端。2026-11-02 录音：
# "在"发出后约 0.4 秒才从音箱出来，放完后房间回声还拖 0.3–0.5 秒；按"在"的长度估时间开始听，
# 后端把"在"、回声、被打断还没放完的回答当成了你说的话（认出"在""嗯""回复后会显示"）。
ECHO_TAIL = 0.5
PLAYBACK_WAIT = 1.5        # 唤醒回了"在"以后，录音里这么久还没出现音箱出声，就不等了（比如"在"没放出来）
SEND_AHEAD = 1.0           # 发给音箱的声音最多比实际播放领先这么多秒
SEND_PIECE = 0.5           # 每次最多发这么多秒
HELLO = {"type": "hello", "version": 1, "transport": "websocket", "features": {},
         "audio_params": {"format": "opus", "sample_rate": MIC_RATE, "channels": 1, "frame_duration": FRAME_MS}}


class VirtualSocket:
    """ConnectionHandler 看到的 websocket"""

    def __init__(self, headers, address, on_send, on_close):
        self.request = SimpleNamespace(headers=headers, path="/xiaozhi/v1/")
        self.remote_address = (address, 0)
        self.state = SimpleNamespace(name="OPEN")
        self.closed = False
        self._inbox: asyncio.Queue = asyncio.Queue()
        self._on_send = on_send
        self._on_close = on_close

    def put(self, message):
        """板子发给后端的一条消息（str 是 JSON，bytes 是 opus）"""
        if not self.closed:
            self._inbox.put_nowait(message)

    def __aiter__(self):
        return self

    async def __anext__(self):
        message = await self._inbox.get()
        if message is None:
            raise StopAsyncIteration
        return message

    async def send(self, message):
        if not self.closed:
            await self._on_send(message)

    async def close(self):
        if not self.closed:
            self.closed = True
            self.state.name = "CLOSED"
            while not self._inbox.empty():
                self._inbox.get_nowait()
            self._inbox.put_nowait(None)
            self._on_close()


# 排查卡顿（G19j，2026-11-02 "月亮的小故事中间有点卡顿"，录音里只看得出句子之间停 0.6–1.4 秒）：
# 两句声音之间没接上超过这么久，在调试记录里写一笔"音箱空了"；更久的是两段话之间，不记
GAP_NOTE = (0.05, 5.0)


class Player:
    """把后端发来的 PCM 分段、按播放速度发给音箱。

    note（调试记录）里写：每句的第一段声音什么时候发给音箱（mark），音箱什么时候空着等声音（缓冲断了）。
    """

    def __init__(self, link, rate=PLAY_CONFIG["sample_rate"], clock=time.monotonic, sleep=asyncio.sleep,
                 note=lambda text: None, playback_transition=None):
        self.link = link
        self.playback_transition = playback_transition or asyncio.Lock()
        self.bytes_per_second = rate * 2
        self.clock = clock
        self.sleep = sleep
        self.note = note
        self.buffer = bytearray()
        self.play_end = 0.0  # 已经发出去的声音大约放到什么时候
        self.received = 0    # 一共收到多少字节
        self.sent = 0        # 一共发出去多少字节（清掉的也算，和 received 对齐）
        self.marks = []      # (收到第几个字节时开始的, 句子)
        self.wakeup = asyncio.Event()
        self.task = asyncio.create_task(self._run())

    def add(self, pcm):
        self.buffer += pcm
        self.received += len(pcm)
        self.wakeup.set()

    def mark(self, text):
        """接下来收到的声音是这一句的"""
        self.marks.append((self.received, text))

    def clear(self):
        self.sent += len(self.buffer)
        self.buffer.clear()
        self.marks.clear()

    def playing_recently(self, seconds):
        """还在放，或者放完不到 seconds 秒"""
        return bool(self.buffer) or self.clock() < self.play_end + seconds

    def busy(self):
        """还有没发的，或者发出去的还没放完"""
        return bool(self.buffer) or self.clock() < self.play_end

    async def _run(self):
        piece = int(self.bytes_per_second * SEND_PIECE) // 2 * 2
        while True:
            if not self.buffer:
                self.wakeup.clear()
                await self.wakeup.wait()
                continue
            now = self.clock()
            ahead = self.play_end - now
            if ahead > SEND_AHEAD:
                await self.sleep(ahead - SEND_AHEAD)
                continue
            async with self.playback_transition:
                if not self.buffer:
                    continue
                chunk = bytes(self.buffer[:piece])
                del self.buffer[:piece]
                gap = now - self.play_end
                if self.play_end and GAP_NOTE[0] < gap < GAP_NOTE[1]:
                    self.note(f"音箱空了 {gap:.2f} 秒（上一段放完，下一段还没到）")
                while self.marks and self.marks[0][0] <= self.sent:
                    self.note(f"开始放：{self.marks.pop(0)[1]}（约 {max(0.0, self.play_end - now):.2f} 秒后出声）")
                self.sent += len(chunk)
                self.play_end = max(now, self.play_end) + len(chunk) / self.bytes_per_second
                try:
                    await self.link.play(chunk)
                except Exception as e:
                    logger.bind(tag=TAG).warning(f"发给音箱的声音没发出去：{type(e).__name__} {e}")

    def close(self):
        self.task.cancel()


class SpeakerDevice:
    def __init__(self, link, ws_server, device_id, address, wake_word, note=lambda text: None,
                 clock=time.monotonic):
        self.link = link
        self.ws_server = ws_server
        self.device_id = device_id
        self.address = address
        self.wake_word = wake_word
        self.note = note
        self.clock = clock
        self.state = "idle"
        self.generation = 0
        self.conversation_id = None
        self.conversation_active_at = 0.0
        self.closing = False
        self.first_utterance = True
        self.remove_voice_binding = None
        self.playback_transition = asyncio.Lock()
        self.end_task = None
        self.listen_since = 0.0
        self.think_since = 0.0
        self.handler = None
        self.socket = None
        self.hello = None
        self.player = Player(link, clock=clock, note=note, playback_transition=self.playback_transition)
        self.encoder = opuslib_next.Encoder(MIC_RATE, 1, opuslib_next.APPLICATION_VOIP)
        self.decoder = None
        self.mic = bytearray()
        self.heard = 0.0            # 收到的录音一共多少秒（开始听的判断都按录音的时间算，和网络延迟无关）
        self.last_playback = -1e9   # 录音里最后一次音箱出声在哪
        self.listen_mark = 0.0      # 开始听时录音到哪
        self.waiting_playback = False
        self.mic_open = False
        self.call_agent = None      # 喊了某个 AI 的呼名唤醒：连上后换成它
        self.tts_done = False
        self.barged_in = False
        self.barge_detector = None
        self.barge_task = None
        self.output_blocked = False
        self.interrupt_audio = bytearray()
        if ws_server.config.get("gateway", {}).get("xiaoai", {}).get("barge_in", False):
            from core.gateway.xiaoai.barge import BargeDetector

            self.barge_detector = BargeDetector(ws_server._vad.session)
            logger.bind(tag=TAG).info("音箱自然插话已开启：SpeexDSP 回声消除 + Silero 人声检测")
        self.client_id = str(uuid.uuid4())
        self.watch = asyncio.create_task(self._watch())

    # 连后端

    def connected(self):
        return self.socket is not None and not self.socket.closed

    async def connect(self):
        if self.connected():
            return True
        from core.connection import ConnectionHandler

        server = self.ws_server
        generation = self.generation
        hello = self.hello = asyncio.Event()
        socket = VirtualSocket({"device-id": self.device_id, "client-id": self.client_id},
                               self.address, lambda msg: self._from_server(msg, generation),
                               lambda: self._closed(generation))
        self.socket = socket
        self.handler = ConnectionHandler(server.config, server._vad, server._asr, server._llm,
                                         server._memory, server._intent, server)
        # 音箱是单独的一路：不用网关技能（本地音乐在这台 Mac 上放，和音箱无关），话只交给 AI。
        # 要在 hello 之前设：后端收到 hello 就按它预合成短句、预启动技能
        self.handler.gateway_skills = []
        self.handler.speaker_local_intent = lambda text: self._local_intent(text, generation)
        asyncio.create_task(self.handler.handle_connection(self.socket))
        self.socket.put(json.dumps(HELLO))
        try:
            await asyncio.wait_for(hello.wait(), 5)
        except asyncio.TimeoutError:
            logger.bind(tag=TAG).warning("音箱连后端：5 秒没收到 hello 回应")
            await socket.close()
            return False
        if generation != self.generation or self.closing:
            return False
        provider = self.handler.llm
        if self.conversation_id and hasattr(provider, "bind_speaker"):
            config = server.config.get("gateway", {}).get("xiaoai", {})
            self.remove_voice_binding = provider.bind_speaker(
                self.handler.session_id, self.conversation_id, config,
                asyncio.get_running_loop(), lambda: self._queue_end(generation), device_id=self.device_id,
            )
        self.decoder = opuslib_next.Decoder(self.handler.sample_rate, 1)
        # 板子在 detect 里报唤醒词，网关靠它去掉句首的唤醒词（我们不发 detect，免得后端再回一句问候）
        self.handler.device_wake_word = self.wake_word
        self.note("连上后端")
        return True

    def _closed(self, generation):
        if generation != self.generation:
            return
        self._detach()
        # 后端主动断开（空闲约 2 分钟），或者我们关掉；下次唤醒再连，和板子一样
        self.note("后端连接断开")
        self.state = "idle"
        self.mic.clear()

    async def close(self):
        self.generation += 1
        self.watch.cancel()
        if self.end_task:
            self.end_task.cancel()
            await asyncio.gather(self.end_task, return_exceptions=True)
        if self.barge_task:
            self.barge_task.cancel()
            await asyncio.gather(self.barge_task, return_exceptions=True)
        if self.barge_detector:
            self.barge_detector.close()
        self.player.close()
        socket = self._detach()
        if socket:
            await socket.close()

    def _detach(self):
        if self.remove_voice_binding:
            self.remove_voice_binding()
            self.remove_voice_binding = None
        socket, self.socket = self.socket, None
        self.handler = self.decoder = None
        self.output_blocked = True
        self.mic.clear()
        self.mic_open = False
        self.waiting_playback = False
        self.tts_done = False
        self.barged_in = False
        return socket

    def _queue_end(self, generation):
        if generation == self.generation and not self.closing and self.state != "closing" and self.connected():
            self.output_blocked = True
            self.state = "closing"
            self.end_task = asyncio.create_task(self.end_conversation(generation))

    async def _local_intent(self, text, generation):
        if generation != self.generation or self.closing:
            return True
        if not isinstance(text, str):
            return False
        if text.startswith("{"):
            try:
                text = json.loads(text).get("content", "")
            except (ValueError, AttributeError):
                return False
        if not isinstance(text, str):
            return False
        text = text.strip(" \t\r\n。！？!?，,、；;．.")
        initial = self.first_utterance
        self.first_utterance = False
        if self.barged_in and re.fullmatch(r"(?:请)?别说话了(?:吧)?", text):
            # Barge-in already stopped playback. Keep the current conversation open.
            self.barged_in = False
            self.listen_since = self.clock()
            self.mic.clear()
            return True
        self.barged_in = False
        if re.fullmatch(
            r"(?:(?:好的?|嗯|嘿|不用了)[，,、\s]*)?"
            r"(?:请)?(?:你?退下|结束对话|不需要你了|没你(?:什么)?事了(?:[，,、\s]*你?退下)?|你休息吧|你不用管了)[吧啊呀]?",
            text,
        ) or (initial and text == "没什么"):
            await self.end_conversation(generation)
            return True
        return False

    async def end_conversation(self, generation):
        if generation != self.generation or self.closing:
            return
        self.generation += 1
        closing_generation = self.generation
        self.closing = True
        self.conversation_id = None
        self.conversation_active_at = 0.0
        self.state = "closing"
        self.interrupt_audio.clear()
        self.player.clear()
        self.player.play_end = 0.0
        socket = self._detach()
        try:
            if socket:
                await socket.close()
            async with self.playback_transition:
                if closing_generation != self.generation:
                    return
                await self.link.stop_play()
            if closing_generation != self.generation:
                return
            rate = PLAY_CONFIG["sample_rate"]
            frames = rate // 9
            tone = struct.pack(f"<{frames}h", *(
                int(5000 * math.sin(2 * math.pi * 880 * i / rate) * math.sin(math.pi * i / frames))
                for i in range(frames)
            ))
            self.player.add(tone)
            self.note("对话已结束")
        except Exception:
            logger.bind(tag=TAG).exception("音箱结束对话时停止播放失败")
        finally:
            if closing_generation == self.generation:
                self.closing = False
                self.state = "idle"
                self.mic.clear()

    async def wake_conversation(self):
        was_closing = self.closing
        self.generation += 1
        generation = self.generation
        now = self.clock()
        if not self.conversation_id or now - self.conversation_active_at > CONVERSATION_RESUME_TTL:
            self.conversation_id = str(uuid.uuid4())
        self.conversation_active_at = now
        self.first_utterance = True
        self.closing = False
        self.interrupt_audio.clear()
        socket = self._detach()
        if socket:
            await socket.close()
        await self.interrupt(generation, force_stop=was_closing)
        return generation

    # 唤醒、听

    async def interrupt(self, generation=None, force_stop=False):
        """唤醒时后端还在说（比如晚到的回答）：打断，和板子在说话时被唤醒一样。

        没发出去的不发了；已经发到音箱的也让它停掉（stop_play 结束 aplay，下次放再起）：
        2026-11-02 录音，只清这边的话被打断的回答在音箱上还接着放了约 2 秒。
        """
        generation = self.generation if generation is None else generation
        async with self.playback_transition:
            if generation != self.generation:
                return
            speaking = self.state == "speaking"
            playing = self.player.busy()
            if speaking:
                self.state = "interrupting"
            if speaking and self.connected():
                from core.handle.abortHandle import handleAbortMessage

                self.output_blocked = True
                await handleAbortMessage(self.handler)
                self.note("打断后端说话")
            self.player.clear()
            if speaking or playing or force_stop:
                self.player.play_end = 0.0
                try:
                    await self.link.stop_play()
                    self.note("音箱停止播放")
                except Exception as e:
                    logger.bind(tag=TAG).warning(f"让音箱停止播放失败：{type(e).__name__} {e}")

    async def start_listening(self, expect_playback=True, generation=None, barged_in=False):
        """唤醒以后：连后端、发 listen start。expect_playback：刚让音箱回了"在"，
        要等录音里出现它、放完、回声过去（ECHO_TAIL）才开始发麦克风"""
        generation = self.generation if generation is None else generation
        if self.closing or generation != self.generation or not await self.connect():
            return False
        if self.closing or generation != self.generation:
            return False
        if self.call_agent:
            from core import gateway

            gateway.use_agent(self.handler, self.call_agent)
            self.call_agent = None
        self.socket.put(json.dumps({"type": "listen", "state": "start", "mode": "auto",
                                    "session_id": self.handler.session_id}))
        self.mic.clear()
        self.state = "listening"
        self.barged_in = barged_in
        self.listen_since = self.clock()
        self.listen_mark = self.heard
        self.waiting_playback = expect_playback
        self.mic_open = False
        self.note("开始听")
        return True

    def follow_up(self):
        from core.gateway.settings import speaker_follow_up

        return speaker_follow_up(self.ws_server.config)

    def process_recording(self, raw, pcm):
        """Cancel playback echo before KWS, barge-in detection and ASR."""
        if self.barge_detector is None:
            return pcm
        cleaned, detected = self.barge_detector.feed(raw, self.state == "speaking")
        if not self.closing and self.barge_task is not None and not self.barge_task.done():
            self.interrupt_audio.extend(cleaned)
        elif detected and self.state == "speaking" and self.connected() and self.follow_up():
            self.interrupt_audio = bytearray(self.barge_detector.leading_audio())
            self.barge_task = asyncio.create_task(self._barge_in(self.generation))
        return cleaned

    async def _barge_in(self, generation):
        try:
            logger.bind(tag=TAG).info(
                f"音箱检测到用户插话，停止播报并接收新指令（{self.barge_detector.last_detection}）")
            await self.interrupt(generation)
            if not await self.start_listening(expect_playback=False, generation=generation, barged_in=True):
                return
            # Echo cancellation keeps running, so do not discard the leading
            # speech while waiting for the loudspeaker's acoustic tail.
            self.waiting_playback = False
            self.mic_open = True
            self.mic.extend(self.interrupt_audio)
            self.interrupt_audio.clear()
            self._send_frames()
        except Exception:
            logger.bind(tag=TAG).exception("音箱自然插话失败")
            if generation == self.generation:
                self.state = "idle"
        finally:
            if generation == self.generation:
                self.interrupt_audio.clear()

    def on_mic(self, pcm, playing=False):
        """pcm：麦克风（单声道）；playing：这段录音里音箱在出声（protocol.playback_active）"""
        self.heard += len(pcm) / (2 * MIC_RATE)
        if playing:
            self.last_playback = self.heard
            self.waiting_playback = False
        if self.closing or self.state != "listening" or not self.connected():
            return
        if self.mic_open:
            self.mic += pcm
            self._send_frames()
            return
        if self.waiting_playback:
            if self.heard - self.listen_mark < PLAYBACK_WAIT:
                return
            self.waiting_playback = False
        if self.heard - self.last_playback < ECHO_TAIL:
            return
        self.mic_open = True  # 开了就一直发到这次听完：中途不再看音箱有没有出声
        self.note("开始把麦克风发给后端")
        self.mic += pcm
        self._send_frames()

    def _send_frames(self):
        while len(self.mic) >= FRAME_BYTES:
            frame, self.mic = bytes(self.mic[:FRAME_BYTES]), self.mic[FRAME_BYTES:]
            self.socket.put(self.encoder.encode(frame, FRAME_BYTES // 2))

    # 后端发来的

    async def _from_server(self, message, generation):
        if generation != self.generation or self.closing:
            return
        if isinstance(message, (bytes, bytearray)):
            if self.decoder is None or self.output_blocked:
                return
            pcm = self.decoder.decode(bytes(message), self.handler.sample_rate * 120 // 1000)
            self.player.add(pcm)
            return
        try:
            data = json.loads(message)
        except ValueError:
            return
        kind, state = data.get("type"), data.get("state")
        if kind == "hello":
            self.hello.set()
        elif kind == "stt":
            self.output_blocked = False
            self.conversation_active_at = self.clock()
            self.note(f"后端认出：{data.get('text')}")
            if self.state == "listening":
                self.state = "thinking"
                self.think_since = self.clock()
        elif kind == "tts" and state == "start":
            if self.output_blocked:
                return
            self.state = "speaking"
            self.tts_done = False
            self.mic.clear()
        elif kind == "tts" and state == "sentence_start":
            if self.output_blocked:
                return
            self.note(f"后端说：{data.get('text')}")
            self.player.mark(str(data.get("text") or "")[:20])
        elif kind == "tts" and state == "stop":
            self.tts_done = True

    async def _watch(self):
        """播报结束后按配置接着听，超时后回待机。"""
        while True:
            await asyncio.sleep(0.1)
            now = self.clock()
            if self.state == "speaking" and self.tts_done and not self.player.busy():
                self.state = "idle"
                self.conversation_active_at = now
                if self.handler is not None and getattr(self.handler, "gateway_listen_again", False):
                    # 只叫了名字（"我在。"）：接着听问题，不待机
                    self.handler.gateway_listen_again = False
                    self.note("只叫了名字，接着听")
                    await self.start_listening(expect_playback=False, generation=self.generation)
                elif self.connected() and self.follow_up():
                    logger.bind(tag=TAG).info("音箱播报结束，继续听下一句")
                    await self.start_listening(expect_playback=False, generation=self.generation)
                else:
                    self.note("说完，待机")
            elif self.state == "listening" and now - self.listen_since > LISTEN_TIMEOUT:
                self.state = "idle"
                self.mic.clear()
                self.note(f"{LISTEN_TIMEOUT} 秒没听到一句话，待机")
            elif self.state == "thinking" and now - self.think_since > THINK_TIMEOUT:
                self.state = "idle"
                self.note(f"认出一句话后 {THINK_TIMEOUT} 秒还没开始说，待机")
