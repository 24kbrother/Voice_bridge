package com.auragrid.x08a

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

class AudioEngine(
    private val onRmsLevel: (Float, Int) -> Unit,
    private val onOpusFrame: (ByteArray) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onPcmFrame: ((ShortArray, Int) -> Unit)? = null,
    private val onPlaybackDrained: (() -> Unit)? = null,
    private val onPlaybackLevel: ((Float) -> Unit)? = null,
    private val onAudioFrame: ((mic: ShortArray, ref: ShortArray?, len: Int, outClean: ShortArray) -> Unit)? = null,
    private val onAecRefStatusChanged: ((AecRefStatus) -> Unit)? = null
) {
    companion object {
        private const val TAG = "AuraX08A"
        const val MIC_SAMPLE_RATE = 16000
        const val PLAY_SAMPLE_RATE = 48000
        const val FRAME_DURATION_MS = 60
        const val MIC_FRAME_SAMPLES = MIC_SAMPLE_RATE * FRAME_DURATION_MS / 1000 // 960
        private const val SW_REF_BUF_SIZE = 16384
        private const val SW_REF_DELAY_SAMPLES = 2560 // ~160ms acoustic delay compensation for fallback
    }

    enum class AecRefStatus(val label: String) {
        HARDWARE_3CH("硬件3通道回采"),
        SOFTWARE_REF("软件参考兜底"),
        NONE("未开启")
    }

    enum class SourceMode(val label: String, val audioSource: Int) {
        MIC("MIC", MediaRecorder.AudioSource.MIC),
        VOICE_RECOGNITION("VOICE_REC", MediaRecorder.AudioSource.VOICE_RECOGNITION),
        VOICE_COMMUNICATION("VOIP_AEC", MediaRecorder.AudioSource.VOICE_COMMUNICATION)
    }

    @Volatile
    var sourceMode: SourceMode = SourceMode.VOICE_RECOGNITION

    @Volatile
    var aecRefStatus: AecRefStatus = AecRefStatus.NONE
        private set

    @Volatile
    var streamingToServer: Boolean = false

    @Volatile
    private var micRunning = false
    private var micThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private val encoderLock = Any()
    @Volatile
    private var opusEncoder: OpusEncoder? = null

    private val swRefLock = Any()
    private val swRefRing = ShortArray(SW_REF_BUF_SIZE)
    private var swRefWritePos = 0
    private var swRefReadPos = 0
    private var swRefAvail = 0
    @Volatile
    private var swRefLastFeedMs = 0L

    private val playLock = Any()
    private val playQueue = LinkedBlockingQueue<ByteArray>(256)
    @Volatile
    private var playRunning = false
    private var playThread: Thread? = null
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var opusDecoder: OpusDecoder? = null
    @Volatile
    private var playSampleRate = PLAY_SAMPLE_RATE
    @Volatile
    private var loggedTtsFrame = false
    @Volatile
    private var loggedNonZeroTts = false
    @Volatile
    private var ttsFrames = 0
    @Volatile
    private var ttsNonZeroFrames = 0
    @Volatile
    private var ttsMaxRms = 0
    @Volatile
    private var ttsEndPending = false
    @Volatile
    private var lastWriteFinishedMs = 0L

    fun notifyTtsStreamEnded() {
        if (lastWriteFinishedMs == 0L) {
            lastWriteFinishedMs = System.currentTimeMillis()
        }
        ttsEndPending = true
    }

    fun clearTtsStreamEnded() {
        ttsEndPending = false
        lastWriteFinishedMs = 0L
    }

    fun resetTtsDiag() {
        loggedTtsFrame = false
        loggedNonZeroTts = false
        ttsFrames = 0
        ttsNonZeroFrames = 0
        ttsMaxRms = 0
    }

    fun logTtsSummary() {
        Log.i(TAG, "TTS summary: frames=$ttsFrames nonZero=$ttsNonZeroFrames maxRms=$ttsMaxRms")
    }

    private fun tryOpenRecorder(audioSource: Int): Pair<AudioRecord?, Int> {
        val minBuf3 = (AudioRecord.getMinBufferSize(
            MIC_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(MIC_FRAME_SAMPLES * 4) * 3).coerceAtLeast(MIC_FRAME_SAMPLES * 3 * 4)

        // MTK X08A HAL zeroes 3-channel capture under VOICE_COMMUNICATION (source=7).
        // Use 3ch hardware EchoRef for VOICE_RECOGNITION / MIC, and 1ch + software ref for VOIP_AEC.
        if (audioSource != MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            // Attempt 1: 3-channel via channelIndexMask=0x07 (Ch0=MicL, Ch1=MicR, Ch2=HW EchoRef)
            try {
                val r3a = AudioRecord.Builder()
                    .setAudioSource(audioSource)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(MIC_SAMPLE_RATE)
                            .setChannelIndexMask(0x07)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf3)
                    .build()
                if (r3a.state == AudioRecord.STATE_INITIALIZED && r3a.channelCount == 3) {
                    Log.i(TAG, "AudioRecord 3ch opened via channelIndexMask=0x07 source=$audioSource buf=$minBuf3")
                    return r3a to 3
                }
                Log.w(TAG, "AudioRecord 3ch(0x07) state=${r3a.state} ch=${r3a.channelCount}")
                r3a.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord 3ch(0x07) unavailable: ${t.message}")
            }

            // Attempt 2: 3-channel via positional channelMask=0x1C (LEFT | RIGHT | FRONT)
            try {
                val mask3 = AudioFormat.CHANNEL_IN_LEFT or AudioFormat.CHANNEL_IN_RIGHT or AudioFormat.CHANNEL_IN_FRONT
                val r3b = AudioRecord.Builder()
                    .setAudioSource(audioSource)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(MIC_SAMPLE_RATE)
                            .setChannelMask(mask3)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf3)
                    .build()
                if (r3b.state == AudioRecord.STATE_INITIALIZED && r3b.channelCount == 3) {
                    Log.i(TAG, "AudioRecord 3ch opened via channelMask=0x1C source=$audioSource buf=$minBuf3")
                    return r3b to 3
                }
                Log.w(TAG, "AudioRecord 3ch(0x1C) state=${r3b.state} ch=${r3b.channelCount}")
                r3b.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord 3ch(0x1C) unavailable: ${t.message}")
            }
        } else {
            Log.i(TAG, "Skipping 3ch capture for VOICE_COMMUNICATION (using 1ch + software ref)")
        }

        // Fallback / VOIP_AEC: mono 1-channel capture
        val minBuf1 = AudioRecord.getMinBufferSize(
            MIC_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(MIC_FRAME_SAMPLES * 4)
        val r1 = AudioRecord(
            audioSource,
            MIC_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf1 * 2
        )
        return if (r1.state == AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "AudioRecord fell back to 1ch MONO source=$audioSource buf=${minBuf1 * 2}")
            r1 to 1
        } else {
            r1.release()
            null to 0
        }
    }

    private fun pushSoftwareRefFrom48k(pcm48k: ShortArray, samples48k: Int) {
        if (samples48k <= 0) return
        val step = (playSampleRate / MIC_SAMPLE_RATE).coerceAtLeast(1)
        synchronized(swRefLock) {
            var i = 0
            while (i < samples48k) {
                if (swRefAvail >= SW_REF_BUF_SIZE) {
                    swRefReadPos = (swRefReadPos + 1) % SW_REF_BUF_SIZE
                    swRefAvail--
                }
                swRefRing[swRefWritePos] = pcm48k[i]
                swRefWritePos = (swRefWritePos + 1) % SW_REF_BUF_SIZE
                swRefAvail++
                i += step
            }
            swRefLastFeedMs = System.currentTimeMillis()
        }
    }

    private fun pollSoftwareRef(out: ShortArray, count: Int): Boolean {
        val now = System.currentTimeMillis()
        synchronized(swRefLock) {
            if (swRefAvail <= 0 && now - swRefLastFeedMs > 300L) {
                out.fill(0, 0, count)
                return false
            }
            val available = swRefAvail
            if (available > SW_REF_DELAY_SAMPLES + count) {
                val skip = available - SW_REF_DELAY_SAMPLES - count
                swRefReadPos = (swRefReadPos + skip) % SW_REF_BUF_SIZE
                swRefAvail -= skip
            }
            val toRead = count.coerceAtMost(swRefAvail)
            for (i in 0 until toRead) {
                out[i] = swRefRing[swRefReadPos]
                swRefReadPos = (swRefReadPos + 1) % SW_REF_BUF_SIZE
                swRefAvail--
            }
            for (i in toRead until count) {
                out[i] = 0
            }
            return toRead > 0
        }
    }

    private fun clearSoftwareRef() {
        synchronized(swRefLock) {
            swRefWritePos = 0
            swRefReadPos = 0
            swRefAvail = 0
            swRefLastFeedMs = 0L
        }
    }

    fun sendPreRollPcm(pcm: ShortArray) {
        if (pcm.isEmpty()) return
        synchronized(encoderLock) {
            val enc = opusEncoder ?: return
            val chunk = ShortArray(MIC_FRAME_SAMPLES)
            val opusOut = ByteArray(1024)
            var offset = 0
            var sentFrames = 0
            while (offset < pcm.size) {
                val remain = pcm.size - offset
                if (remain < 320 && offset > 0) break
                val copyLen = remain.coerceAtMost(MIC_FRAME_SAMPLES)
                chunk.fill(0)
                System.arraycopy(pcm, offset, chunk, 0, copyLen)
                val encodedLen = enc.encode(chunk, 0, MIC_FRAME_SAMPLES, opusOut, 0, opusOut.size)
                if (encodedLen > 0) {
                    onOpusFrame(opusOut.copyOf(encodedLen))
                    sentFrames++
                }
                offset += MIC_FRAME_SAMPLES
            }
            Log.i(TAG, "Sent pre-roll buffer: samples=${pcm.size} opusFrames=$sentFrames")
        }
    }

    fun startMicLoop() {
        if (micRunning) return
        micRunning = true
        micThread = Thread({
            var loggedNonZero = false
            var loggedRefNonZero = false
            var lastRefDiagLogMs = 0L
            var recorder: AudioRecord? = null
            try {
                val (openedRecorder, channels) = tryOpenRecorder(sourceMode.audioSource)
                if (openedRecorder == null || channels <= 0) {
                    val msg = "AudioRecord init failed for ${sourceMode.label}"
                    Log.e(TAG, msg)
                    aecRefStatus = AecRefStatus.NONE
                    onAecRefStatusChanged?.invoke(aecRefStatus)
                    onStatus(msg)
                    return@Thread
                }
                recorder = openedRecorder
                audioRecord = recorder
                aecRefStatus = if (channels == 3) AecRefStatus.HARDWARE_3CH else AecRefStatus.SOFTWARE_REF
                onAecRefStatusChanged?.invoke(aecRefStatus)

                synchronized(encoderLock) {
                    opusEncoder = OpusEncoder(MIC_SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                        bitrate = 24000
                        complexity = 5
                    }
                }

                recorder.startRecording()
                Log.i(TAG, "AudioRecord started source=${sourceMode.label} channels=$channels refMode=${aecRefStatus.name}")
                onStatus("Mic就绪 (${sourceMode.label} · ${aecRefStatus.label})")

                val rawSamplesPerFrame = MIC_FRAME_SAMPLES * channels
                val rawPcm = ShortArray(rawSamplesPerFrame)
                val micPcm = ShortArray(MIC_FRAME_SAMPLES)
                val refPcm = ShortArray(MIC_FRAME_SAMPLES)
                val cleanPcm = ShortArray(MIC_FRAME_SAMPLES)
                val opusOut = ByteArray(1024)
                var frameCount = 0L

                while (micRunning) {
                    var readTotal = 0
                    while (readTotal < rawSamplesPerFrame && micRunning) {
                        val n = recorder.read(rawPcm, readTotal, rawSamplesPerFrame - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    if (!micRunning || readTotal < rawSamplesPerFrame) continue

                    var ch0Sq = 0.0
                    var ch1Sq = 0.0
                    var ch2Sq = 0.0
                    val hasRef: Boolean
                    if (channels == 3) {
                        for (i in 0 until MIC_FRAME_SAMPLES) {
                            val c0 = rawPcm[i * 3].toInt()
                            val c1 = rawPcm[i * 3 + 1].toInt()
                            val c2 = rawPcm[i * 3 + 2].toInt()
                            micPcm[i] = ((c0 + c1) / 2).toShort()
                            refPcm[i] = c2.toShort()
                            ch0Sq += c0.toDouble() * c0.toDouble()
                            ch1Sq += c1.toDouble() * c1.toDouble()
                            ch2Sq += c2.toDouble() * c2.toDouble()
                        }
                        hasRef = true
                    } else {
                        System.arraycopy(rawPcm, 0, micPcm, 0, MIC_FRAME_SAMPLES)
                        for (i in 0 until MIC_FRAME_SAMPLES) {
                            val c0 = rawPcm[i].toDouble()
                            ch0Sq += c0 * c0
                        }
                        hasRef = pollSoftwareRef(refPcm, MIC_FRAME_SAMPLES)
                    }

                    if (onAudioFrame != null) {
                        onAudioFrame.invoke(micPcm, if (hasRef) refPcm else null, MIC_FRAME_SAMPLES, cleanPcm)
                    } else {
                        System.arraycopy(micPcm, 0, cleanPcm, 0, MIC_FRAME_SAMPLES)
                    }

                    var sumSq = 0.0
                    var peak = 0
                    for (i in 0 until MIC_FRAME_SAMPLES) {
                        val v = cleanPcm[i].toInt()
                        val av = if (v < 0) -v else v
                        if (av > peak) peak = av
                        sumSq += v.toDouble() * v.toDouble()
                    }
                    val rms = sqrt(sumSq / MIC_FRAME_SAMPLES).toInt()
                    val norm = (rms / 6000f).coerceIn(0f, 1f)
                    val ch0Rms = sqrt(ch0Sq / MIC_FRAME_SAMPLES).toInt()
                    val ch1Rms = if (channels == 3) sqrt(ch1Sq / MIC_FRAME_SAMPLES).toInt() else 0
                    val ch2Rms = if (channels == 3) sqrt(ch2Sq / MIC_FRAME_SAMPLES).toInt() else 0
                    frameCount++

                    if (!loggedNonZero && (rms > 5 || ch0Rms > 5)) {
                        loggedNonZero = true
                        Log.i(TAG, "First non-zero mic! ch=$channels ch0=$ch0Rms ch1=$ch1Rms ch2=$ch2Rms clean=$rms peak=$peak")
                    }
                    if (!loggedRefNonZero && ch2Rms > 20) {
                        loggedRefNonZero = true
                        Log.i(TAG, "First non-zero HW EchoRef (ch2)! ch0=$ch0Rms ch1=$ch1Rms ch2=$ch2Rms clean=$rms")
                    }
                    if (channels == 3 && ch2Rms > 15 &&
                        (streamingToServer || (playRunning && audioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING))
                    ) {
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastRefDiagLogMs >= 500L) {
                            lastRefDiagLogMs = nowMs
                            Log.i(TAG, "HW EchoRef active: ch0=$ch0Rms ch1=$ch1Rms ch2=$ch2Rms clean=$rms")
                        }
                    }
                    if (frameCount % 50L == 0L) {
                        Log.d(TAG, "Mic heartbeat ch=$channels ch0=$ch0Rms ch1=$ch1Rms ch2=$ch2Rms clean=$rms streaming=$streamingToServer")
                    }
                    onRmsLevel(norm, rms)
                    onPcmFrame?.invoke(cleanPcm, MIC_FRAME_SAMPLES)

                    if (streamingToServer) {
                        synchronized(encoderLock) {
                            val enc = opusEncoder
                            if (enc != null && streamingToServer) {
                                val encodedLen = enc.encode(cleanPcm, 0, MIC_FRAME_SAMPLES, opusOut, 0, opusOut.size)
                                if (encodedLen > 0) {
                                    onOpusFrame(opusOut.copyOf(encodedLen))
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Mic loop error: ${t.message}", t)
                onStatus("Mic异常: ${t.message}")
            } finally {
                micRunning = false
                synchronized(encoderLock) {
                    opusEncoder = null
                }
                aecRefStatus = AecRefStatus.NONE
                try {
                    recorder?.stop()
                } catch (_: Throwable) {}
                try {
                    recorder?.release()
                } catch (_: Throwable) {}
                audioRecord = null
                Log.i(TAG, "AudioRecord stopped")
            }
        }, "x08a-mic").apply { start() }
    }

    fun restartMicWithMode(mode: SourceMode) {
        sourceMode = mode
        stopMicLoop()
        startMicLoop()
    }

    fun stopMicLoop() {
        micRunning = false
        try {
            micThread?.join(600)
        } catch (_: InterruptedException) {}
        micThread = null
    }

    fun configurePlayback(sampleRate: Int) {
        synchronized(playLock) {
            val targetRate = PLAY_SAMPLE_RATE
            if (audioTrack != null && playSampleRate == targetRate && playRunning) return
            releasePlaybackLocked()
            playSampleRate = targetRate
            val minBuf = AudioTrack.getMinBufferSize(
                targetRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(targetRate * 4 / 5)

            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setLegacyStreamType(AudioManager.STREAM_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(targetRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuf * 2)
                .build()
            opusDecoder = OpusDecoder(targetRate, 1)
            playQueue.clear()
            playRunning = true
            playThread = Thread({ runPlaybackLoop() }, "x08a-play").apply { start() }
            Log.i(TAG, "AudioTrack configured sampleRate=$targetRate ch=STEREO minBuf=$minBuf (serverRate=$sampleRate)")
        }
    }

    fun playOpusFrame(opusBytes: ByteArray) {
        ttsEndPending = false
        if (audioTrack == null || !playRunning) {
            configurePlayback(PLAY_SAMPLE_RATE)
        }
        if (!playQueue.offer(opusBytes)) {
            playQueue.poll()
            playQueue.offer(opusBytes)
        }
    }

    private fun runPlaybackLoop() {
        val maxSamples = PLAY_SAMPLE_RATE * 120 / 1000
        val pcmMono = ShortArray(maxSamples)
        val pcmStereo = ShortArray(maxSamples * 2)
        var lastLevelZero = true
        while (playRunning) {
            val timeout = if (ttsEndPending) 80L else 1000L
            val opusBytes = try {
                playQueue.poll(timeout, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            }
            if (opusBytes == null) {
                if (!lastLevelZero) {
                    lastLevelZero = true
                    onPlaybackLevel?.invoke(0f)
                }
                if (ttsEndPending && playQueue.isEmpty()) {
                    val elapsed = System.currentTimeMillis() - lastWriteFinishedMs
                    if (elapsed >= 420L) {
                        ttsEndPending = false
                        try {
                            audioTrack?.pause()
                        } catch (_: Throwable) {}
                        onPlaybackDrained?.invoke()
                    }
                }
                continue
            }

            val dec = opusDecoder ?: continue
            val track = audioTrack ?: continue
            val rate = playSampleRate
            try {
                val decoded = dec.decode(opusBytes, 0, opusBytes.size, pcmMono, 0, maxSamples, false)
                if (decoded > 0 && playRunning) {
                    var sumSq = 0.0
                    for (i in 0 until decoded) {
                        val s = pcmMono[i]
                        pcmStereo[2 * i] = s
                        pcmStereo[2 * i + 1] = s
                        val v = s.toDouble()
                        sumSq += v * v
                    }
                    val rms = sqrt(sumSq / decoded).toInt()
                    ttsFrames++
                    if (rms > 10) ttsNonZeroFrames++
                    if (rms > ttsMaxRms) ttsMaxRms = rms
                    lastLevelZero = false
                    onPlaybackLevel?.invoke((rms / 4500f).coerceIn(0f, 1f))
                    if (aecRefStatus != AecRefStatus.HARDWARE_3CH) {
                        pushSoftwareRefFrom48k(pcmMono, decoded)
                    }

                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play()
                    }
                    val written = track.write(pcmStereo, 0, decoded * 2)
                    lastWriteFinishedMs = System.currentTimeMillis()
                    if (!loggedTtsFrame) {
                        loggedTtsFrame = true
                        Log.i(TAG, "First TTS frame: inBytes=${opusBytes.size} decoded=$decoded pcmRms=$rms written=$written rate=$rate")
                    }
                    if (!loggedNonZeroTts && rms > 10) {
                        loggedNonZeroTts = true
                        Log.i(TAG, "First non-zero TTS frame! frame=#$ttsFrames pcmRms=$rms written=$written")
                    }
                    if (written < 0) {
                        Log.w(TAG, "AudioTrack write error: $written")
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Opus decode/play error: ${t.message}")
            }
        }
    }

    fun playTestTone() {
        if (audioTrack == null || !playRunning) {
            configurePlayback(PLAY_SAMPLE_RATE)
        }
        Thread({
            val track = audioTrack ?: return@Thread
            val totalSamples = PLAY_SAMPLE_RATE / 4 // 0.25s
            val fadeSamples = PLAY_SAMPLE_RATE / 100 // 10ms fade
            val pcmStereo = ShortArray(totalSamples * 2)
            for (i in 0 until totalSamples) {
                val env = when {
                    i < fadeSamples -> i.toDouble() / fadeSamples
                    i > totalSamples - fadeSamples -> (totalSamples - i).toDouble() / fadeSamples
                    else -> 1.0
                }
                val s = (sin(2.0 * PI * 523.25 * i / PLAY_SAMPLE_RATE) * 6000.0 * env).toInt().toShort()
                pcmStereo[2 * i] = s
                pcmStereo[2 * i + 1] = s
            }
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            val written = track.write(pcmStereo, 0, pcmStereo.size)
            Log.i(TAG, "Test tone played written=$written")
        }, "x08a-tone").start()
    }

    fun playWakeChime(onFinished: () -> Unit) {
        val part1 = PLAY_SAMPLE_RATE * 60 / 1000
        val part2 = PLAY_SAMPLE_RATE * 95 / 1000
        val total = part1 + part2
        val fade = PLAY_SAMPLE_RATE / 120
        val pcmStereo = ShortArray(total * 2)
        for (i in 0 until total) {
            val freq = if (i < part1) 659.25 else 880.0
            val localIdx = if (i < part1) i else (i - part1)
            val localLen = if (i < part1) part1 else part2
            val env = when {
                localIdx < fade -> localIdx.toDouble() / fade
                localIdx > localLen - fade -> (localLen - localIdx).toDouble() / fade
                else -> 1.0
            }
            val timeSec = localIdx.toDouble() / PLAY_SAMPLE_RATE
            val phase = 2.0 * PI * freq * timeSec
            val tone = sin(phase) + 0.12 * sin(2.0 * phase)
            val s = (tone * 4200.0 * env * exp(-2.0 * timeSec)).toInt().toShort()
            pcmStereo[2 * i] = s
            pcmStereo[2 * i + 1] = s
        }

        playChime(pcmStereo, "Wake", onFinished)
    }

    fun playEndChime() {
        val durationSec = 0.210
        val frameCount = (PLAY_SAMPLE_RATE * durationSec).toInt()
        val pcmStereo = ShortArray(frameCount * 2)
        var phase = 0.0
        for (i in 0 until frameCount) {
            val timeSec = i.toDouble() / PLAY_SAMPLE_RATE
            val frequency = 690.0 - 280.0 * timeSec / durationSec
            phase += 2.0 * PI * frequency / PLAY_SAMPLE_RATE
            val envelope = minOf(1.0, timeSec / 0.023) * exp(-7.0 * timeSec) *
                minOf(1.0, (durationSec - timeSec) / 0.025)
            val tone = sin(phase) + 0.06 * sin(2.0 * phase)
            val sample = (3900.0 * envelope * tone).toInt().toShort()
            pcmStereo[i * 2] = sample
            pcmStereo[i * 2 + 1] = sample
        }
        playChime(pcmStereo, "End")
    }

    private fun playChime(pcmStereo: ShortArray, name: String, onFinished: (() -> Unit)? = null) {
        val frameCount = pcmStereo.size / 2
        Thread({
            try {
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(PLAY_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcmStereo.size * Short.SIZE_BYTES)
                    .build()
                try {
                    val written = track.write(pcmStereo, 0, pcmStereo.size)
                    if (written != pcmStereo.size) {
                        Log.w(TAG, "$name chime write incomplete: $written/${pcmStereo.size} samples")
                        return@Thread
                    }

                    track.play()
                    val deadline = SystemClock.elapsedRealtime() + 700L
                    while (track.playbackHeadPosition < frameCount && SystemClock.elapsedRealtime() < deadline) {
                        Thread.sleep(5L)
                    }
                    Log.i(TAG, "$name chime playback: ${track.playbackHeadPosition}/$frameCount frames")
                } finally {
                    track.release()
                }
            } catch (e: Exception) {
                Log.w(TAG, "$name chime playback failed", e)
            } finally {
                onFinished?.invoke()
            }
        }, "x08a-chime").start()
    }

    fun stopPlaybackNow() {
        ttsEndPending = false
        lastWriteFinishedMs = 0L
        playQueue.clear()
        clearSoftwareRef()
        onPlaybackLevel?.invoke(0f)
        try {
            audioTrack?.pause()
            audioTrack?.flush()
        } catch (_: Throwable) {}
    }

    private fun releasePlaybackLocked() {
        playRunning = false
        playQueue.clear()
        onPlaybackLevel?.invoke(0f)
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
        } catch (_: Throwable) {}
        playThread?.interrupt()
        try {
            playThread?.join(500)
        } catch (_: InterruptedException) {}
        playThread = null
        try {
            audioTrack?.release()
        } catch (_: Throwable) {}
        audioTrack = null
        opusDecoder = null
    }

    fun releaseAll() {
        stopMicLoop()
        synchronized(playLock) {
            releasePlaybackLocked()
        }
    }

    fun setStockXiaoAiEnabled(enabled: Boolean, callback: (Boolean, String) -> Unit) {
        Thread({
            val cmd = if (enabled) "start mivpm" else "stop mivpm"
            try {
                val proc = ProcessBuilder("su", "-c", cmd)
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText().trim()
                val rc = proc.waitFor()
                Log.i(TAG, "su '$cmd' rc=$rc out=$out")
                callback(rc == 0, if (rc == 0) cmd else "$cmd failed($rc): $out")
            } catch (t: Throwable) {
                Log.e(TAG, "su '$cmd' error: ${t.message}")
                callback(false, t.message ?: "su error")
            }
        }, "x08a-su").start()
    }
}
