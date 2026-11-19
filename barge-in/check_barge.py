"""Offline regression checks using generated speech, without driving devices."""
import asyncio
from pathlib import Path
from types import SimpleNamespace

import numpy as np

from core.gateway.xiaoai.barge import BargeDetector
from core.gateway.xiaoai.device import SpeakerDevice, FRAME_BYTES
from core.providers.vad.silero import VADProvider
from core.gateway.xiaoai.protocol import capture_s32_to_s16, SpeakerLink


def check_capture_packets():
    samples = np.array([[65536, -65536, 131072, 268435456],
                        [-65536, 65536, -131072, -268435456]], dtype='<i4')
    raw = samples.tobytes()
    converted = np.frombuffer(capture_s32_to_s16(raw), dtype='<i2').reshape(-1, 4)
    assert converted.tolist() == [[8, -8, 16, 4096], [-8, 8, -16, -4096]]
    received = []
    link = SpeakerLink(None, on_record=received.append)
    for chunk in (raw[:7], raw[7:19], raw[19:]):
        link._on_stream({'tag': 'record', 'bytes': list(chunk)})
    assert b''.join(received) == converted.tobytes()
    print('Native PCM scaling and fragmented capture frames: PASS')


def check_detector():
    vad = VADProvider({"model_dir": "models/snakers4_silero-vad"})
    far = np.frombuffer(Path('/zongzhu/data/barge-test-far.pcm').read_bytes(), dtype='<i2').astype(np.float64)
    near = np.frombuffer(Path('/zongzhu/data/barge-test-near.pcm').read_bytes(), dtype='<i2').astype(np.float64)
    reference = np.tile(far, 2)
    echo = np.zeros(len(reference))
    echo[160:] += reference[:-160] * 0.5
    echo[400:] += reference[:-400] * 0.12
    insertion = 16000 * 5
    for with_user in (False, True):
        mic = echo.copy()
        if with_user:
            mic[insertion:insertion + len(near)] += near * 0.6
        detector = BargeDetector(vad.session)
        hits = []
        cleaned = []
        for index in range(0, len(reference) - 320, 320):
            channels = np.column_stack([mic[index:index+320]] * 3 + [reference[index:index+320]])
            raw = np.clip(channels, -32768, 32767).astype('<i2').tobytes()
            output, detected = detector.feed(raw, True)
            cleaned.append(np.frombuffer(output, dtype='<i2').astype(np.float64))
            if detected:
                hits.append(index / 16000)
        clean = np.concatenate(cleaned)
        start, end = 16000 * 2, insertion
        suppression = 10 * np.log10(np.mean(echo[start:end] ** 2) / max(1, np.mean(clean[start:end] ** 2)))
        print('user=', with_user, 'echo reduction dB=', round(suppression, 1), 'first detections=', hits[:3])
        if with_user:
            assert hits and insertion / 16000 <= hits[0] < insertion / 16000 + 1.5, hits[:5]
        else:
            assert not hits, hits[:5]
        detector.close()


async def check_interrupt():
    device = SpeakerDevice.__new__(SpeakerDevice)
    device.state = 'speaking'
    device.output_blocked = False
    device.tts_done = False
    device.note = lambda text: None
    device.connected = lambda: True
    events = []

    async def stop_play():
        events.append('stop')
        await asyncio.sleep(0)
        assert device.state == 'interrupting'

    device.link = SimpleNamespace(stop_play=stop_play)
    device.player = SimpleNamespace(busy=lambda: True, clear=lambda: events.append('clear'), play_end=5)

    async def send(message):
        await device._from_server(message)

    device.handler = SimpleNamespace(
        session_id='test', logger=SimpleNamespace(bind=lambda **kwargs: SimpleNamespace(info=lambda *a: None, warning=lambda *a: None)),
        clear_queues=lambda: events.append('abort'), clearSpeakStatus=lambda: None,
        websocket=SimpleNamespace(send=send))
    await device.interrupt()
    assert device.output_blocked and device.player.play_end == 0
    assert events == ['abort', 'clear', 'stop'], events
    device.decoder = SimpleNamespace(decode=lambda *args: (_ for _ in ()).throw(AssertionError('stale audio decoded')))
    await device._from_server(b'old audio')
    await device._from_server('{"type":"tts","state":"start"}')
    assert device.state == 'interrupting'
    print('Abort finishes before listening, stale output is suppressed: PASS')


def check_real_capture(path):
    vad = VADProvider({"model_dir": "models/snakers4_silero-vad"})
    raw = Path(path).read_bytes()
    channels = np.frombuffer(capture_s32_to_s16(raw), dtype='<i2').reshape(-1, 4)
    assert np.mean(np.abs(channels.astype(np.int32)) >= 32767) < 0.001
    near = np.frombuffer(Path('/zongzhu/data/barge-test-near.pcm').read_bytes(), dtype='<i2')
    for scale in (0, 0.3, 0.6):
        data = channels.astype(np.float64)
        start = 16000 * 6
        data[start:start+len(near), :3] += near[:, None] * scale
        detector = BargeDetector(vad.session)
        hits = []
        outputs = []
        for index in range(0, len(data) - 320, 320):
            frame = np.clip(data[index:index+320], -32768, 32767).astype('<i2').tobytes()
            output, hit = detector.feed(frame, True)
            outputs.append(np.frombuffer(output, dtype='<i2').astype(np.float64))
            if hit:
                hits.append(index / 16000)
        cleaned = np.concatenate(outputs)
        mic = data[:len(cleaned), :3].mean(axis=1)
        begin, end = 16000*4, start
        erle = 10*np.log10(np.mean(mic[begin:end]**2)/max(1,np.mean(cleaned[begin:end]**2)))
        print('Real OH2P playback, added voice scale=', scale, 'echo reduction dB=', round(erle,1), 'hits=',hits[:5])
        if scale:
            assert hits and 6 <= hits[0] < 8.5, hits[:5]
        else:
            assert not hits, hits[:5]
        detector.close()


if __name__ == '__main__':
    import sys

    check_capture_packets()
    check_detector()
    asyncio.run(check_interrupt())
    if len(sys.argv) > 1:
        check_real_capture(sys.argv[1])
