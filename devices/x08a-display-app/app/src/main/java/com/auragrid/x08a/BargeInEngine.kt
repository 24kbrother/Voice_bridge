package com.auragrid.x08a

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

class BargeInEngine(
    private val context: Context,
    private val onNaturalBargeIn: (ShortArray) -> Unit
) {
    enum class Sensitivity(
        val id: Int,
        val label: String,
        val vadThreshold: Float,
        val minRms: Float,
        val onsetGuardSamples: Int,
        val earlyResidualRatio: Float,
        val steadyResidualRatio: Float,
        val requiredFrames: Int
    ) {
        STABLE(0, "防误触（背景嘈杂推荐）", 0.80f, 260f, 16000, 0.45f, 0.28f, 6),
        STANDARD(1, "标准（推荐）", 0.72f, 180f, 12800, 0.40f, 0.22f, 5),
        SENSITIVE(2, "灵敏", 0.62f, 130f, 9600, 0.35f, 0.16f, 4);

        companion object {
            fun fromId(id: Int): Sensitivity = values().firstOrNull { it.id == id } ?: STANDARD
        }
    }

    companion object {
        private const val TAG = "AuraX08A"
        private const val SAMPLE_RATE = 16000
        private const val AEC_FRAME = 320
        private const val VAD_FRAME = 512
        private const val PRE_ROLL_MAX_FRAMES = 16 // 16 * 20ms = 320ms
        private const val ASSET_VAD_PATH = "vad/silero_vad.onnx"
    }

    private val speexAec = SpeexAec(AEC_FRAME, 6400, SAMPLE_RATE)
    private val stateLock = Any()
    private val vadLock = Any()

    private val vadDir = File(context.filesDir, "vad")
    private val vadFile = File(vadDir, "silero_vad.onnx")
    private var vad: Vad? = null

    @Volatile
    var vadReady: Boolean = false
        private set

    @Volatile
    var aecAvailable: Boolean = speexAec.isAvailable
        private set

    @Volatile
    var naturalBargeInEnabled: Boolean = true

    @Volatile
    var sensitivity: Sensitivity = Sensitivity.STANDARD

    @Volatile
    private var speaking: Boolean = false
    private var speakingSetAtMs: Long = 0L
    private var tailAecUntilMs: Long = 0L
    private var playbackStarted: Boolean = false
    private var speakingSamples: Int = 0
    private var voiceFrames: Int = 0
    private var diagCounter: Int = 0

    private val preRollCap = PRE_ROLL_MAX_FRAMES * AEC_FRAME
    private val preRollRing = ShortArray(preRollCap)
    private var preRollWritePos = 0
    private var preRollLen = 0
    private val pendingClean = ShortArray(4096)
    private val pendingMic = ShortArray(4096)
    private var pendingLen = 0
    private val micLevels = ArrayDeque<Float>(10)
    private val vadFloatBuf = FloatArray(VAD_FRAME)

    fun initAsync(onReady: (Boolean, Boolean) -> Unit) {
        aecAvailable = speexAec.isAvailable
        Thread({
            var ok = false
            try {
                copyAssetIfNeeded()
                val sileroCfg = SileroVadModelConfig().apply {
                    model = vadFile.absolutePath
                    threshold = 0.5f
                    minSilenceDuration = 0.25f
                    minSpeechDuration = 0.08f
                    windowSize = VAD_FRAME
                    maxSpeechDuration = 10.0f
                }
                val vadCfg = VadModelConfig().apply {
                    sileroVadModelConfig = sileroCfg
                    sampleRate = SAMPLE_RATE
                    numThreads = 1
                    provider = "cpu"
                    debug = false
                }
                val created = Vad(null, vadCfg)
                val smokeProb = created.compute(FloatArray(VAD_FRAME))
                created.reset()
                synchronized(vadLock) {
                    vad?.release()
                    vad = created
                }
                vadReady = true
                ok = true
                Log.i(TAG, "BargeInEngine VAD ready (aec=${speexAec.isAvailable}, smokeProb=$smokeProb)")
            } catch (t: Throwable) {
                vadReady = false
                Log.e(TAG, "BargeInEngine VAD init failed: ${t.message}", t)
            }
            onReady(speexAec.isAvailable, ok)
        }, "x08a-vad-init").start()
    }

    fun setSpeaking(active: Boolean) {
        synchronized(stateLock) {
            if (active == speaking) return
            val now = System.currentTimeMillis()
            if (!active && speaking) {
                tailAecUntilMs = now + 600L
            }
            speaking = active
            speakingSetAtMs = if (active) now else 0L
            playbackStarted = false
            speakingSamples = 0
            voiceFrames = 0
            diagCounter = 0
            pendingLen = 0
            micLevels.clear()
            if (active) {
                preRollWritePos = 0
                preRollLen = 0
            }
        }
        synchronized(vadLock) {
            try {
                vad?.reset()
            } catch (_: Throwable) {}
        }
    }

    /**
     * Runs SpeexDSP AEC (when playback reference is present) into outClean, updates 320ms pre-roll,
     * and evaluates Silero VAD + residual-echo gating when SPEAKING.
     */
    fun processFrame(mic: ShortArray, ref: ShortArray?, count: Int, outClean: ShortArray): Boolean {
        if (count <= 0) return false
        val now = System.currentTimeMillis()
        val isSpeakingNow: Boolean
        val tailUntil: Long
        synchronized(stateLock) {
            isSpeakingNow = speaking
            tailUntil = tailAecUntilMs
        }

        val useAec = ref != null && speexAec.isAvailable && (isSpeakingNow || now < tailUntil)
        if (useAec) {
            speexAec.process(mic, ref!!, outClean, count)
        } else {
            System.arraycopy(mic, 0, outClean, 0, count)
        }

        var refP2P = 0
        if (ref != null && isSpeakingNow) {
            var mn = Int.MAX_VALUE
            var mx = Int.MIN_VALUE
            val limit = count.coerceAtMost(ref.size)
            for (i in 0 until limit) {
                val v = ref[i].toInt()
                if (v < mn) mn = v
                if (v > mx) mx = v
            }
            if (mx >= mn) refP2P = mx - mn
        }

        synchronized(stateLock) {
            if (speaking && naturalBargeInEnabled) {
                for (i in 0 until count) {
                    preRollRing[preRollWritePos] = outClean[i]
                    preRollWritePos = (preRollWritePos + 1) % preRollCap
                }
                preRollLen = (preRollLen + count).coerceAtMost(preRollCap)
            }

            if (!speaking || !naturalBargeInEnabled || !vadReady) {
                return false
            }

            if (refP2P > 600 || (speakingSetAtMs > 0L && now - speakingSetAtMs >= 150L)) {
                playbackStarted = true
            }
            if (playbackStarted) {
                speakingSamples += count
            }

            if (pendingLen + count > pendingClean.size) {
                pendingLen = 0
            }
            System.arraycopy(outClean, 0, pendingClean, pendingLen, count)
            System.arraycopy(mic, 0, pendingMic, pendingLen, count)
            pendingLen += count

            val preset = sensitivity
            while (pendingLen >= VAD_FRAME) {
                var sumClean = 0.0
                var sumMic = 0.0
                for (i in 0 until VAD_FRAME) {
                    val c = pendingClean[i]
                    val m = pendingMic[i]
                    vadFloatBuf[i] = c / 32768f
                    sumClean += c.toDouble() * c.toDouble()
                    sumMic += m.toDouble() * m.toDouble()
                }
                val remain = pendingLen - VAD_FRAME
                if (remain > 0) {
                    System.arraycopy(pendingClean, VAD_FRAME, pendingClean, 0, remain)
                    System.arraycopy(pendingMic, VAD_FRAME, pendingMic, 0, remain)
                }
                pendingLen = remain

                val cleanRms = sqrt(sumClean / VAD_FRAME).toFloat()
                val origMicRms = sqrt(sumMic / VAD_FRAME).toFloat()
                if (micLevels.size >= 8) {
                    micLevels.removeFirst()
                }
                micLevels.addLast(origMicRms)

                val prob = computeVadProb(vadFloatBuf)

                var maxMicRms = origMicRms
                for (lvl in micLevels) {
                    if (lvl > maxMicRms) maxMicRms = lvl
                }
                val residualRatio = if (speakingSamples < 32000) preset.earlyResidualRatio else preset.steadyResidualRatio
                val energyGate = maxOf(preset.minRms, maxMicRms * residualRatio)
                val voice = prob >= preset.vadThreshold && cleanRms >= energyGate
                voiceFrames = if (voice) voiceFrames + 1 else 0

                diagCounter++
                if (diagCounter % 30 == 1) {
                    Log.i(
                        TAG,
                        String.format(
                            java.util.Locale.US,
                            "AEC diag: prob=%.2f cleanRms=%.0f micRms=%.0f gate=%.0f refP2P=%d speakingMs=%d vf=%d aec=%s",
                            prob, cleanRms, origMicRms, energyGate, refP2P,
                            speakingSamples * 1000 / SAMPLE_RATE, voiceFrames, useAec
                        )
                    )
                }

                if (speakingSamples >= preset.onsetGuardSamples && voiceFrames >= preset.requiredFrames) {
                    voiceFrames = 0
                    speaking = false
                    pendingLen = 0
                    val leading = snapshotPreRollLocked()
                    Log.i(
                        TAG,
                        String.format(
                            java.util.Locale.US,
                            "Natural barge-in triggered! prob=%.2f cleanRms=%.0f micRms=%.0f speakingMs=%d preRollSamples=%d",
                            prob, cleanRms, origMicRms, speakingSamples * 1000 / SAMPLE_RATE, leading.size
                        )
                    )
                    onNaturalBargeIn(leading)
                    return true
                }
            }
        }
        return false
    }

    private fun computeVadProb(buf: FloatArray): Float {
        synchronized(vadLock) {
            val v = vad ?: return 0f
            return try {
                v.compute(buf)
            } catch (t: Throwable) {
                Log.w(TAG, "Vad.compute error: ${t.message}")
                0f
            }
        }
    }

    private fun snapshotPreRollLocked(): ShortArray {
        if (preRollLen == 0) return ShortArray(0)
        val out = ShortArray(preRollLen)
        val start = (preRollWritePos - preRollLen + preRollCap) % preRollCap
        val firstPart = minOf(preRollLen, preRollCap - start)
        System.arraycopy(preRollRing, start, out, 0, firstPart)
        if (firstPart < preRollLen) {
            System.arraycopy(preRollRing, 0, out, firstPart, preRollLen - firstPart)
        }
        return out
    }

    fun release() {
        vadReady = false
        synchronized(vadLock) {
            try {
                vad?.release()
            } catch (_: Throwable) {}
            vad = null
        }
        speexAec.release()
    }

    private fun copyAssetIfNeeded() {
        if (!vadDir.exists()) vadDir.mkdirs()
        val am = context.assets
        val assetSize = am.open(ASSET_VAD_PATH).use { it.available().toLong() }
        if (vadFile.exists() && vadFile.length() > 0L && (assetSize <= 0L || vadFile.length() == assetSize)) {
            return
        }
        am.open(ASSET_VAD_PATH).use { input ->
            FileOutputStream(vadFile).use { output ->
                input.copyTo(output)
            }
        }
    }
}
