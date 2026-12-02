"""在宗主后端开 4399 端口接小米音箱（G19i）。第 1 步：连上后放提示音、报麦克风音量；第 2 步：认唤醒词，回"在"；
第 3 步：唤醒后当成一块板子和后端对话（device.py）。"""
import asyncio
from contextlib import asynccontextmanager
import ipaddress
import os
import secrets
import math
import struct
import time
from http import HTTPStatus
from pathlib import Path

import websockets
from aiohttp import web

from config.logger import setup_logging
from core.gateway import status
from core.gateway.xiaoai import control as speaker_control, debug, info as speaker_info, prompts, wake
from core.gateway.xiaoai.device import BOARD_TYPE, SpeakerDevice
from core.gateway.xiaoai.protocol import (PLAY_CONFIG, RECORD_CHANNELS, ClientError, SpeakerLink, mic_mono,
                                          playback_active, silence)

TAG = __name__
logger = setup_logging()

DEFAULT_PORT = 4399
INFO_SECONDS = 15  # 设备页上的音箱信息多久读一次（播放按钮跟着播放状态变，一条只读命令，很轻）
LEVEL_REPORT_SECONDS = 15  # 连上后这么久里每秒报一次麦克风音量（第 1 步验收用）
WAKE_REPLY = "在"
# 放"在"后再多这么久不认唤醒词（音箱放出来比发出去晚约 0.1 秒，加上房间回声；也免得一声喊认两次）。
# 其他时候放声音照样认：只用麦克风声道以后，放回答时喊唤醒词认得出来，音箱自己放的回答一次也没认成唤醒词
# （2026-11-02 实测），认出来就打断。
REPLY_ECHO_SECONDS = 0.2
# 音箱出声时和放完这么久以内（出声比发出晚约 0.4 秒，加回声）认出的呼名不算
CALL_ECHO_SECONDS = 0.8


# 配置里没写 token_file 时，网关页面接入音箱（G25）生成的 token 放这里（相对后端目录，和 gateway_settings.json 一样）
DEFAULT_TOKEN_FILE = Path("data") / "xiaoai_token.txt"


def settings(config):
    return (config.get("gateway") or {}).get("xiaoai") or {}


def enabled(config):
    """开没开音箱接入：网关页面上打开过（data/gateway_settings.json 的 speaker_enabled）就开，否则看配置"""
    from core.gateway import settings as page_settings

    on = page_settings.get("speaker_enabled")
    return bool(settings(config).get("enabled")) if on is None else bool(on)


def wake_words(config):
    """音箱的唤醒词：网关页面上改过的（data/gateway_settings.json），再是配置，再是默认的「宗主」"""
    from core.gateway import settings as page_settings

    return list(page_settings.get("speaker_wake_words") or settings(config).get("wake_words")
                or wake.DEFAULT_WAKE_WORDS)


def token_path(xiaoai) -> Path:
    path = str(xiaoai.get("token_file") or "").strip()
    return Path(path).expanduser() if path else DEFAULT_TOKEN_FILE


def read_token(xiaoai):
    """token 文件的内容；读不到返回空串（这时拒绝所有连接）"""
    try:
        return token_path(xiaoai).read_text(encoding="utf-8").strip()
    except OSError:
        return ""


def beep(freq=880, ms=150, rate=PLAY_CONFIG["sample_rate"], volume=0.3):
    """一声提示音（16 位单声道 PCM），首尾各 10 毫秒淡入淡出，免得咔哒一声"""
    count = rate * ms // 1000
    fade = rate // 100
    samples = []
    for i in range(count):
        gain = min(1.0, i / fade, (count - 1 - i) / fade)
        samples.append(int(32767 * volume * gain * math.sin(2 * math.pi * freq * i / rate)))
    return struct.pack(f"<{count}h", *samples)


class LevelMeter:
    """把麦克风 PCM 攒满一秒报一次音量（均方根，0–32767），只报连上后的头几秒"""

    def __init__(self, report, seconds=LEVEL_REPORT_SECONDS, rate=16000):
        self.report = report
        self.until = time.monotonic() + seconds
        self.window = rate * 2  # 一秒的字节数
        self.buffer = bytearray()

    def feed(self, pcm):
        if time.monotonic() > self.until:
            return
        self.buffer += pcm
        while len(self.buffer) >= self.window:
            chunk, self.buffer = bytes(self.buffer[:self.window]), self.buffer[self.window:]
            count = len(chunk) // 2
            values = struct.unpack(f"<{count}h", chunk)
            self.report(int(math.sqrt(sum(v * v for v in values) / count)))


class WakeWordConflict(ValueError):
    pass


class XiaoaiServer:
    def __init__(self, config, ws_server=None):
        self.config = config
        self.ws_server = ws_server  # 有它才接对话（用它已经加载好的 VAD、ASR 这些）；没有就只认唤醒词
        self.links: set[SpeakerLink] = set()
        self.spotter = None
        self.call_words = {}  # 呼名（小写）-> AI 模块名：喊它也唤醒，并换成那个 AI
        self.wake_words = []  # 实际在认的唤醒词（含呼名），设备页上显示
        self.skipped = []     # 模型认不了、跳过的词
        self.listeners: set = set()
        self.settings_lock = asyncio.Lock()
        self.ready = asyncio.Event()  # 端口开好了（测试用）
        self.wanted = asyncio.Event()  # 网关页面打开了音箱接入（turn_on），不用重启后端
        speaker_control.server = self  # 网关页面上改唤醒词、呼名时要它重载

    def _build_spotter(self, xiaoai, words):
        call_words = {}
        if self.ws_server and xiaoai.get("call_names_wake", True):
            from core import gateway

            call_words = {w.strip().lower(): name for w, name in gateway.call_words(self.config).items()}
        combined = words + [word for word in call_words if word not in words]
        spotter = wake.Spotter(xiaoai.get("kws_model_dir") or wake.DEFAULT_MODEL_DIR, combined,
                               score=float(xiaoai.get("kws_score", 2.0)),
                               threshold=float(xiaoai.get("kws_threshold", wake.DEFAULT_THRESHOLD)))
        skipped = list(spotter.skipped)
        actual = [word for word in combined if word.strip().lower() not in skipped]
        return spotter, call_words, actual, skipped

    def _install_spotter(self, candidate, streams, primary_word):
        self.spotter, self.call_words, self.wake_words, self.skipped = candidate
        for listener in self.listeners:
            listener.use(self.spotter, streams[listener])
        for device_id, (_, device) in speaker_control.speakers.items():
            device.wake_word = primary_word
            if device.handler:
                device.handler.device_wake_word = primary_word
            status.speaker_linked(device_id, True, "、".join(self.wake_words))

    def wake_word_state(self):
        from core.gateway import settings as saved

        return {"words": wake_words(self.config), "version": saved.get("speaker_wake_words_version", 0)}

    async def _prepare_spotter(self, words):
        candidate = await asyncio.to_thread(self._build_spotter, settings(self.config), words)
        # Prepare streams before writing settings. Existing recognizers stay live during construction.
        streams = {listener: candidate[0].create_stream() for listener in self.listeners}
        return candidate, streams

    async def reload(self):
        async with self.settings_lock:
            words = wake_words(self.config)
            candidate, streams = await self._prepare_spotter(words)
            self._install_spotter(candidate, streams, words[0])
            return self.wake_words, self.skipped

    async def replace_wake_words(self, value, expected_version):
        from core.gateway import settings as saved

        if isinstance(value, str) or (isinstance(value, list) and all(isinstance(word, str) for word in value)):
            words = saved.words(value)
        else:
            raise saved.SettingError("唤醒词须为字符串列表")
        async with self.settings_lock:
            previous = self.wake_word_state()
            if type(expected_version) is not int or expected_version != previous["version"]:
                raise WakeWordConflict("词表已变化，请刷新后重试")
            candidate, streams = await self._prepare_spotter(words)
            skipped = {word.strip().lower() for word in candidate[3]}
            if any(word.lower() in skipped for word in words):
                raise saved.SettingError("识别模型无法转换全部候选唤醒词")
            former = self.spotter, self.call_words, self.wake_words, self.skipped
            former_streams = {listener: self.spotter.create_stream() for listener in self.listeners}
            version = expected_version + 1
            prior_settings = saved.update({"speaker_wake_words": words, "speaker_wake_words_version": version})
            try:
                self._install_spotter(candidate, streams, words[0])
            except Exception:
                saved.update(prior_settings)
                self._install_spotter(former, former_streams, previous["words"][0])
                raise
            return {"words": words, "version": version}

    @asynccontextmanager
    async def _settings_http(self):
        host = os.environ.get("OH2P_SETTINGS_HOST")
        secret = os.environ.get("OH2P_SETTINGS_SECRET")
        if not host and not secret:
            yield
            return
        try:
            networks = [ipaddress.ip_network(cidr) for cidr in ("127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")]
            if not host or not secret or len(secret) < 32 or not any(ipaddress.ip_address(host) in net for net in networks):
                raise ValueError()
            port = int(os.environ.get("OH2P_SETTINGS_PORT", "4400"))
            if not 1 <= port <= 65535:
                raise ValueError()
        except ValueError:
            logger.bind(tag=TAG).error("唤醒词设置接口需要私有 IPv4、有效端口和至少 32 字符的共享密钥")
            yield
            return

        async def handler(request):
            from core.gateway import board_tools, control, settings as saved, voice_pairing, wake_assets

            supplied = request.headers.get("Authorization", "")
            if not secrets.compare_digest(supplied.encode(), f"Bearer {secret}".encode()):
                raise web.HTTPUnauthorized()
            if request.method == "GET":
                connections = list(status._conns.values())
                devices = []
                for device_id in voice_pairing.device_ids():
                    record = voice_pairing.binding(device_id)
                    if not record or not record.get("credential"):
                        continue
                    is_board = bool(record.get("clientId"))
                    board = status._boards.get(device_id, {})
                    conn = next((item for item in connections if item.device_id == device_id
                                 and item.headers.get("client-id") == record.get("clientId")), None)
                    board_words = (board.get("wake_words")
                                   if is_board and isinstance(board.get("wake_words"), list) and board.get("wake_words")
                                   else None)
                    wake = board.get("reported_wake") if is_board else None
                    words_out = list(board_words) if board_words else ([wake] if wake else [])
                    tools_list = (board.get("info") or {}).get("tools") or []
                    has_hot_wake = is_board and any(
                        (t.get("name") if isinstance(t, dict) else t) == "self.wake_words.set"
                        for t in tools_list
                    )
                    if has_hot_wake and not words_out and conn is not None:
                        try:
                            res = await board_tools.call_board_tool(conn, "self.wake_words.get", {}, timeout=2)
                            parsed = board_tools.tool_json(res)
                            if isinstance(parsed, dict) and isinstance(parsed.get("words"), list):
                                fetched = [str(w).strip() for w in parsed["words"] if str(w).strip()]
                                if fetched:
                                    words_out = fetched
                                    board_rec = status._boards.setdefault(device_id, {})
                                    board_rec["wake_words"] = list(fetched)
                                    board_rec["reported_wake"] = fetched[0]
                                    status._save()
                        except RuntimeError:
                            pass
                    resource, _ = wake_assets.package_assets(
                        wake_assets.firmware_root(self.config), board.get("type", ""),
                        board.get("version", ""), board.get("name", ""),
                    ) if (is_board and not has_hot_wake) else (None, None)
                    devices.append({
                        "voiceDeviceId": record["voiceDeviceId"],
                        "label": (board.get("name") or board.get("type") or "ESP32") if is_board else "OH2P",
                        "source": "board" if is_board else "gateway",
                        "online": conn is not None if is_board else device_id in speaker_control.speakers,
                        "words": words_out if is_board else [],
                        "editable": (resource is not None) or has_hot_wake,
                        "pendingWord": board.get("wake_new") if is_board else None,
                    })
                return web.json_response(self.wake_word_state() | {"devices": devices})
            if "voiceDeviceId" in request.match_info:
                grant_id = request.match_info["voiceDeviceId"]
                for device_id in voice_pairing.device_ids():
                    record = voice_pairing.binding(device_id)
                    if (record and record.get("credential") and record.get("clientId")
                            and record.get("voiceDeviceId") == grant_id):
                        break
                else:
                    return web.json_response({"error": "没有这台已授权的语音板"}, status=404)
                conn = next((item for item in status._conns.values() if item.device_id == device_id
                             and item.headers.get("client-id") == record["clientId"]), None)
                if conn is None:
                    return web.json_response({"error": "请先唤醒这台语音板，再保存唤醒词"}, status=409)
                try:
                    body = await request.json()
                    if not isinstance(body, dict):
                        raise ValueError("请输入 1–5 个唤醒词")
                    if isinstance(body.get("words"), list):
                        value = body["words"]
                    elif isinstance(body.get("word"), str):
                        value = [body["word"]]
                    else:
                        raise ValueError("请输入 1–5 个唤醒词")
                    reboot_delay_ms = body.get("rebootDelayMs", 0)
                    reboot_delay = (float(reboot_delay_ms) / 1000.0
                                    if isinstance(reboot_delay_ms, (int, float)) and 0 < reboot_delay_ms <= 15000
                                    else 0.0)
                    result = await control.board_wake_word(self.config, conn, value, reboot_delay=reboot_delay)
                    return web.json_response(result)
                except (ValueError, control.ControlError) as error:
                    return web.json_response({"error": str(error)}, status=400)
            try:
                data = await request.json()
                if not isinstance(data, dict) or not isinstance(data.get("words"), list):
                    raise saved.SettingError("唤醒词须为字符串列表")
                result = await self.replace_wake_words(data["words"], data.get("expectedVersion"))
                return web.json_response(result)
            except WakeWordConflict as error:
                return web.json_response({"error": str(error)}, status=409)
            except (ValueError, saved.SettingError) as error:
                return web.json_response({"error": str(error)}, status=400)
            except Exception:
                logger.bind(tag=TAG).exception("更新唤醒词失败")
                return web.json_response({"error": "更新唤醒词失败"}, status=503)

        app = web.Application(client_max_size=4096)
        app.router.add_get("/wake-words", handler)
        app.router.add_put("/wake-words", handler)
        app.router.add_put("/wake-words/{voiceDeviceId}", handler)
        runner = web.AppRunner(app, access_log=None)
        await runner.setup()
        try:
            try:
                await web.TCPSite(runner, host, port).start()
            except OSError:
                logger.bind(tag=TAG).exception("无法监听唤醒词设置接口")
            yield
        finally:
            await runner.cleanup()

    def _check_auth(self, connection, request):
        token = read_token(settings(self.config))
        if not token or request.headers.get("Authorization", "") != f"Bearer {token}":
            logger.bind(tag=TAG).warning(f"音箱连接被拒绝（token 不对）：{connection.remote_address[0]}")
            return connection.respond(HTTPStatus.UNAUTHORIZED, "Unauthorized\n")
        return None

    def turn_on(self):
        """网关页面打开了音箱接入（G25）：还没开端口的话现在开"""
        self.wanted.set()

    async def start(self):
        # 没打开或没有 token 时先等着，网关页面打开后（turn_on）接着开端口
        warned = False
        while not (enabled(self.config) and read_token(settings(self.config))):
            if enabled(self.config) and not warned:
                logger.bind(tag=TAG).error(f"音箱的 token 文件读不到（{token_path(settings(self.config))}），不接音箱")
                warned = True
            self.wanted.clear()
            await self.wanted.wait()
        xiaoai = settings(self.config)
        port = int(xiaoai.get("port") or DEFAULT_PORT)
        try:
            await self.reload()
        except Exception:
            logger.bind(tag=TAG).exception("音箱唤醒词识别没有启动")
        try:
            async with self._settings_http(), websockets.serve(self._handle, "0.0.0.0", port, process_request=self._check_auth,
                                        ping_interval=None, max_size=None):
                logger.bind(tag=TAG).info(f"小米音箱接入：ws://0.0.0.0:{port}")
                self.ready.set()
                await asyncio.Future()
        except OSError as e:
            # 多半是以前的 xiaoai-bridge 还在跑，占着 4399
            logger.bind(tag=TAG).error(f"小米音箱接入没有启动：端口 {port} 被占用（xiaoai-bridge 还在跑？）{e}")

    async def _handle(self, ws):
        address = ws.remote_address[0]
        loop = asyncio.get_running_loop()
        xiaoai = settings(self.config)
        recorder = debug.Recorder(xiaoai["debug_dir"], RECORD_CHANNELS) if xiaoai.get("debug_dir") else None
        if recorder:
            logger.bind(tag=TAG).info(f"音箱调试录音：{recorder.wav_path}")
        note = recorder.event if recorder else (lambda text: None)
        meter = LevelMeter(lambda level: logger.bind(tag=TAG).info(f"音箱麦克风音量：{level}"))
        def on_event(event, data):
            logger.bind(tag=TAG).debug(f"音箱事件 {event}: {data}")
            # Client 每 10 毫秒看一次 mphelper mute_stat，播放状态一变就发 playing（Playing / Paused / Idle）：
            # 设备页的播放按钮跟着它变，不等定时读（2026-11-02：定时读要等半分钟到一分钟才变）
            if event == "playing" and device:
                status.note_speaker_play(device.device_id, str(data).lower())

        link = SpeakerLink(ws, on_event=on_event)
        listener = None
        device = None
        poller = None
        if self.spotter:
            listener = wake.WakeListener(
                self.spotter, lambda word: loop.call_soon_threadsafe(self._woken, link, listener, word, note, device),
                on_ignored=lambda word: loop.call_soon_threadsafe(note, f"认出唤醒词但在放声音，忽略：{word}"))
            self.listeners.add(listener)

        def on_record(raw):
            if recorder:
                recorder.mic(raw)
            pcm = mic_mono(raw)
            meter.feed(pcm)
            if device:
                pcm = device.process_recording(raw, pcm)
                device.on_mic(pcm, playback_active(raw))
            if listener:
                listener.feed(pcm)

        link.on_record = on_record
        self.links.add(link)
        runner = asyncio.create_task(link.run())
        warm = asyncio.create_task(prompts.phrase(self.config, WAKE_REPLY))  # 先合成好"在"
        warm.add_done_callback(lambda t: t.cancelled() or t.exception())  # 失败了唤醒时再合成一次
        try:
            version = await link.call("get_version")
            logger.bind(tag=TAG).info(f"小米音箱已连接：{address}，Client 版本 {version}")
            if self.ws_server:
                device_id = str(xiaoai.get("device_id") or f"xiaoai-{address}")
                status.note_ota(device_id, BOARD_TYPE, f"Client {version}", address)
                words = wake_words(self.config)
                device = SpeakerDevice(link, self.ws_server, device_id, address, words[0], note)
                status.speaker_linked(device_id, True, "、".join(self.wake_words or words))
                speaker_control.speakers[device_id] = (link, device)  # 网关页面上的控制（control.py）
                poller = asyncio.create_task(self._poll_info(link, device_id))
            await link.start_recording()
            note("start_recording 已回应")
            inspect_dir = xiaoai.get("debug_inspect")
            inspect_dir = inspect_dir if isinstance(inspect_dir, str) else (inspect_dir and xiaoai.get("debug_dir"))
            if inspect_dir:
                path = await debug.inspect(link, inspect_dir)
                logger.bind(tag=TAG).info(f"音箱只读检查结果：{path}")
            if recorder and xiaoai.get("debug_probe"):
                await debug.probe(link, recorder, asyncio.sleep)
                link._playing = True
            else:
                # 一声：以前两声只隔 0.1 秒，录音里两声都放出来了，但被回声连成一片，听起来像一声
                await link.play(beep(1320, 200))
                note("发出连上提示音")
            await runner
        except (ConnectionError, ClientError, asyncio.TimeoutError, websockets.ConnectionClosed) as e:
            logger.bind(tag=TAG).warning(f"小米音箱连接出错：{address} {type(e).__name__} {e}")
        finally:
            runner.cancel()
            warm.cancel()
            if poller:
                poller.cancel()
            if device:
                status.speaker_linked(device.device_id, False)
                if speaker_control.speakers.get(device.device_id, (None,))[0] is link:
                    speaker_control.speakers.pop(device.device_id, None)
                await device.close()
            if listener:
                listener.close()
                self.listeners.discard(listener)
            if recorder:
                recorder.close()
            self.links.discard(link)
            logger.bind(tag=TAG).info(f"小米音箱断开：{address}")

    async def _poll_info(self, link, device_id):
        """设备页的音箱信息：连上读一次，之后每 INFO_SECONDS 秒读一次（只读命令，见 info.py）"""
        while True:
            try:
                status.note_info(device_id, {"speaker": await speaker_info.read(link)})
            except (ConnectionError, ClientError, asyncio.TimeoutError, websockets.ConnectionClosed) as e:
                logger.bind(tag=TAG).debug(f"读音箱信息失败：{type(e).__name__} {e}")
            await asyncio.sleep(INFO_SECONDS)

    def _woken(self, link, listener, word, note=lambda text: None, device=None):
        agent = self.call_words.get(word)
        if agent and device and device.player.playing_recently(CALL_ECHO_SECONDS):
            # 音箱自己会说 AI 的名字（"好的，正在交给 Bot。"），麦克风录得到：放声音时只认唤醒词，不认呼名
            note(f"放声音时认出呼名，忽略：{word}")
            return
        logger.bind(tag=TAG).info(f"音箱唤醒：{word}")
        note(f"认出唤醒词：{word}")
        if device:
            reply = f"回「{WAKE_REPLY}」" + ("，打断" if device.state == "speaking" else "")
            if agent:
                from core import gateway

                device.call_agent = agent
                reply += f"，交给 {gateway.AGENTS[agent].label(self.config)}"
            # 网关页面"最近的话"里记一条唤醒，和板子一样（板子的唤醒经网关记，音箱的唤醒在这里认）
            status.note_wake(device.device_id, word, reply)
        asyncio.create_task(self._reply(link, listener, note, device))

    async def _reply(self, link, listener, note=lambda text: None, device=None):
        """回一声"在"（合成不出来就用提示音代替）；接了对话的话，"在"放完开始听"""
        generation = await device.wake_conversation() if device else None
        try:
            pcm = await prompts.phrase(self.config, WAKE_REPLY)
        except Exception as e:
            logger.bind(tag=TAG).warning(f"合成「{WAKE_REPLY}」失败，用提示音代替：{type(e).__name__} {e}")
            pcm = beep(1320)
        length = len(pcm) / (2 * PLAY_CONFIG["sample_rate"])
        # 放的时候认出来的不算
        seconds = length + REPLY_ECHO_SECONDS
        if device and generation != device.generation:
            return
        listener.mute(seconds)
        if device:
            device.player.add(pcm)
            note(f"发出「{WAKE_REPLY}」：{length:.3f} 秒，忽略唤醒 {seconds:.3f} 秒")
            await device.start_listening(generation=generation)
            return
        try:
            await link.play(pcm)
            note(f"发出「{WAKE_REPLY}」：{length:.3f} 秒，忽略唤醒 {seconds:.3f} 秒")
        except (ConnectionError, ClientError, asyncio.TimeoutError, websockets.ConnectionClosed) as e:
            logger.bind(tag=TAG).warning(f"放「{WAKE_REPLY}」失败：{type(e).__name__} {e}")
