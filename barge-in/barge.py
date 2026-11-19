"""Echo cancellation and speech detection for OH2P full-duplex audio."""
import ctypes
from collections import deque

import numpy as np


class BargeDetector:
    """Use the synchronous fourth capture channel as the playback reference.

    SpeexDSP runs in 20 ms frames. Silero uses independent recurrent state for
    each speaker, sharing only the backend's immutable ONNX inference session.
    """

    FRAME = 320
    VAD_FRAME = 512

    def __init__(self, session):
        self.session = session
        self.lib = ctypes.CDLL("libspeexdsp.so.1")
        pointer = ctypes.c_void_p
        samples = ctypes.POINTER(ctypes.c_int16)
        signatures = {
            "speex_echo_state_init": ([ctypes.c_int, ctypes.c_int], pointer),
            "speex_echo_ctl": ([pointer, ctypes.c_int, pointer], ctypes.c_int),
            "speex_echo_cancellation": ([pointer, samples, samples, samples], None),
            "speex_echo_state_destroy": ([pointer], None),
            "speex_preprocess_state_init": ([ctypes.c_int, ctypes.c_int], pointer),
            "speex_preprocess_ctl": ([pointer, ctypes.c_int, pointer], ctypes.c_int),
            "speex_preprocess_run": ([pointer, samples], ctypes.c_int),
            "speex_preprocess_state_destroy": ([pointer], None),
        }
        for name, (args, result) in signatures.items():
            function = getattr(self.lib, name)
            function.argtypes = args
            function.restype = result
        self.echo = self.lib.speex_echo_state_init(self.FRAME, 6400)
        self.preprocess = self.lib.speex_preprocess_state_init(self.FRAME, 16000)
        if not self.echo or not self.preprocess:
            self.close()
            raise RuntimeError("Unable to allocate echo canceller")
        rate = ctypes.c_int(16000)
        self.lib.speex_echo_ctl(self.echo, 24, ctypes.byref(rate))
        # SPEEX_PREPROCESS_SET_ECHO_STATE takes the echo state itself.
        self.lib.speex_preprocess_ctl(self.preprocess, 24, self.echo)
        for request, value in ((0, 1), (18, -18), (20, -45), (22, -15)):
            setting = ctypes.c_int(value)
            self.lib.speex_preprocess_ctl(self.preprocess, request, ctypes.byref(setting))
        self.raw = bytearray()
        self.pending = bytearray()
        self.pending_mic = bytearray()
        self.history = deque(maxlen=16)  # 320 ms of leading speech
        self.state = np.zeros((2, 1, 128), dtype=np.float32)
        self.context = np.zeros((1, 64), dtype=np.float32)
        self.voice_frames = 0
        self.mic_levels = deque(maxlen=8)
        self.speaking = False
        self.speaking_samples = 0
        self.playback_started = False
        self.last_detection = ""
        self.probability = 0.0
        self.speech_threshold = 0.75
        self.min_rms = 160

    def _pointer(self, array):
        return array.ctypes.data_as(ctypes.POINTER(ctypes.c_int16))

    def feed(self, raw, speaking):
        if speaking != self.speaking:
            self.speaking = speaking
            self.speaking_samples = 0
            self.playback_started = False
            self.voice_frames = 0
            self.mic_levels.clear()
            self.pending.clear()
            self.pending_mic.clear()
            self.state.fill(0)
            self.context.fill(0)
        self.raw.extend(raw)
        cleaned = bytearray()
        detected = False
        frame_bytes = self.FRAME * 4 * 2
        while len(self.raw) >= frame_bytes:
            frame = bytes(self.raw[:frame_bytes])
            del self.raw[:frame_bytes]
            channels = np.frombuffer(frame, dtype="<i2").reshape(-1, 4)
            mic = channels[:, :3].astype(np.int32).mean(axis=1).astype(np.int16)
            reference = np.ascontiguousarray(channels[:, 3])
            output = np.empty(self.FRAME, dtype=np.int16)
            self.lib.speex_echo_cancellation(
                self.echo, self._pointer(mic), self._pointer(reference), self._pointer(output))
            self.lib.speex_preprocess_run(self.preprocess, self._pointer(output))
            pcm = output.tobytes()
            cleaned.extend(pcm)
            self.history.append(pcm)
            self.pending.extend(pcm)
            self.pending_mic.extend(mic.tobytes())
            if int(reference.max()) - int(reference.min()) > 1000:
                self.playback_started = True
            if self.playback_started:
                self.speaking_samples += self.FRAME
            while len(self.pending) >= self.VAD_FRAME * 2:
                window = bytes(self.pending[:self.VAD_FRAME * 2])
                del self.pending[:self.VAD_FRAME * 2]
                mic_window = bytes(self.pending_mic[:self.VAD_FRAME * 2])
                del self.pending_mic[:self.VAD_FRAME * 2]
                audio = np.frombuffer(window, dtype="<i2").astype(np.float32)
                original = np.frombuffer(mic_window, dtype="<i2").astype(np.float32)
                input_audio = np.concatenate([self.context, (audio / 32768).reshape(1, -1)], axis=1)
                result, self.state = self.session.run(None, {
                    "input": input_audio, "state": self.state,
                    "sr": np.array(16000, dtype=np.int64)})
                self.context = input_audio[:, -64:].copy()
                self.probability = float(result.item())
                rms = float(np.sqrt(np.mean(audio ** 2)))
                original_rms = float(np.sqrt(np.mean(original ** 2)))
                self.mic_levels.append(original_rms)
                # Residual echo can still look like speech to a VAD. Require a
                # substantial near-end component after echo suppression.
                residual_ratio = 0.4 if self.speaking_samples < 32000 else 0.2
                voice = (self.probability >= self.speech_threshold
                         and rms >= max(self.min_rms, max(self.mic_levels) * residual_ratio))
                self.voice_frames = self.voice_frames + 1 if voice else 0
                # Allow the adaptive filter to settle at the start of playback.
                if speaking and self.speaking_samples >= 12800 and self.voice_frames >= 5:
                    detected = True
                    self.last_detection = (f"vad={self.probability:.2f}, residual_rms={rms:.0f}, "
                                           f"mic_rms={original_rms:.0f}")
        return bytes(cleaned), detected

    def leading_audio(self):
        return b"".join(self.history)

    def close(self):
        if self.preprocess:
            self.lib.speex_preprocess_state_destroy(self.preprocess)
            self.preprocess = None
        if self.echo:
            self.lib.speex_echo_state_destroy(self.echo)
            self.echo = None
