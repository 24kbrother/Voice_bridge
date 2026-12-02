package com.auragrid.x08a

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

class KwsEngine(
    private val context: Context,
    private val onWakeDetected: (String) -> Unit
) {
    data class WakeEntry(val text: String, val tokens: String)

    companion object {
        private const val TAG = "AuraX08A"
        private const val SAMPLE_RATE = 16000
        private const val ASSET_DIR = "kws"
        private const val PREFS = "aura_x08a_prefs"
        private const val KEY_ENTRIES_JSON = "kws_entries_json"
        private const val KEY_THRESHOLD = "kws_threshold"
        private const val DEFAULT_THRESHOLD = 0.25f
        private const val COOLDOWN_MS = 1500L
        private const val FRAME_SAMPLES = 960
        private const val PRE_BUF_FRAMES = 12 // 12 * 60ms = 720ms
        private const val SILENCE_ENTER_MS = 1500L

        const val DEFAULT_WAKE_WORD = "我的刀盾"

        val DEFAULT_ENTRIES = listOf(
            WakeEntry(text = DEFAULT_WAKE_WORD, tokens = "w ǒ d e d āo d ùn")
        )
    }

    private val gson = Gson()
    private val modelDir = File(context.filesDir, "kws")
    private val encoderFile = File(modelDir, "encoder.int8.onnx")
    private val decoderFile = File(modelDir, "decoder.onnx")
    private val joinerFile = File(modelDir, "joiner.int8.onnx")
    private val tokensFile = File(modelDir, "tokens.txt")
    private val keywordsFile = File(modelDir, "keywords.txt")

    private val spotterLock = Any()
    private var spotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null
    private var validTokens: Set<String> = emptySet()

    private val pcmQueue = ArrayBlockingQueue<ShortArray>(64)
    private val pcmPool = ArrayBlockingQueue<ShortArray>(16).apply {
        repeat(16) { offer(ShortArray(FRAME_SAMPLES)) }
    }
    private val preBufRing = Array(PRE_BUF_FRAMES) { ShortArray(FRAME_SAMPLES) }
    private var preBufWriteIdx = 0
    private var preBufCount = 0
    private var noiseFloor = 30f
    private var silenceStartMs = 0L
    @Volatile
    private var dormant = false

    @Volatile
    private var workerRunning = false
    private var workerThread: Thread? = null

    @Volatile
    var enabled: Boolean = true

    @Volatile
    var powerSave: Boolean = true
        set(value) {
            field = value
            if (!value) {
                dormant = false
                silenceStartMs = 0L
            }
        }

    @Volatile
    var ready: Boolean = false
        private set

    @Volatile
    var threshold: Float = DEFAULT_THRESHOLD
        private set

    @Volatile
    private var entries: List<WakeEntry> = DEFAULT_ENTRIES

    @Volatile
    private var mutedUntilMs: Long = 0L

    @Volatile
    private var lastTriggerMs: Long = 0L

    init {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        threshold = prefs.getFloat(KEY_THRESHOLD, DEFAULT_THRESHOLD).coerceIn(0.05f, 0.80f)
        entries = loadEntriesFromPrefs()
    }

    fun getEntries(): List<WakeEntry> = entries

    fun getWords(): List<String> = entries.map { it.text }

    fun muteFor(durationMs: Long) {
        val target = System.currentTimeMillis() + durationMs
        if (target > mutedUntilMs) {
            mutedUntilMs = target
        }
    }

    fun initAsync(onReady: (Boolean, List<String>) -> Unit) {
        Thread({
            try {
                copyAssetsIfNeeded()
                validTokens = loadValidTokens()
                synchronized(spotterLock) {
                    rebuildSpotterLocked(entries, threshold)
                }
                startWorkerLocked()
                ready = true
                Log.i(TAG, "KwsEngine ready words=${getWords()} threshold=$threshold")
                onReady(true, getWords())
            } catch (t: Throwable) {
                ready = false
                Log.e(TAG, "KwsEngine init failed: ${t.message}", t)
                onReady(false, getWords())
            }
        }, "x08a-kws-init").start()
    }

    private fun acquireFrameBuf(count: Int): ShortArray {
        if (count == FRAME_SAMPLES) {
            pcmPool.poll()?.let { return it }
        }
        return ShortArray(count)
    }

    private fun releaseFrameBuf(buf: ShortArray) {
        if (buf.size == FRAME_SAMPLES) {
            pcmPool.offer(buf)
        }
    }

    private fun offerPcmCopy(src: ShortArray, count: Int) {
        val buf = acquireFrameBuf(count)
        System.arraycopy(src, 0, buf, 0, count)
        if (!pcmQueue.offer(buf)) {
            pcmQueue.poll()?.let { releaseFrameBuf(it) }
            if (!pcmQueue.offer(buf)) {
                releaseFrameBuf(buf)
            }
        }
    }

    fun feedPcm(pcm: ShortArray, count: Int, rmsHint: Int = -1) {
        if (!enabled || !ready || count <= 0) return
        if (!powerSave) {
            dormant = false
            silenceStartMs = 0L
            offerPcmCopy(pcm, count)
            return
        }

        val rms = if (rmsHint >= 0) {
            rmsHint
        } else {
            var sumSq = 0.0
            for (i in 0 until count) {
                val v = pcm[i].toDouble()
                sumSq += v * v
            }
            kotlin.math.sqrt(sumSq / count).toInt()
        }

        val gateThreshold = maxOf(noiseFloor * 2.5f, 60f)
        if (rms < gateThreshold) {
            noiseFloor = noiseFloor * 0.98f + rms * 0.02f
            val now = System.currentTimeMillis()
            if (silenceStartMs == 0L) {
                silenceStartMs = now
            } else if (!dormant && now - silenceStartMs >= SILENCE_ENTER_MS) {
                dormant = true
            }
        } else {
            silenceStartMs = 0L
            if (dormant) {
                val startIdx = (preBufWriteIdx - preBufCount + PRE_BUF_FRAMES) % PRE_BUF_FRAMES
                for (i in 0 until preBufCount) {
                    val idx = (startIdx + i) % PRE_BUF_FRAMES
                    offerPcmCopy(preBufRing[idx], FRAME_SAMPLES)
                }
                preBufCount = 0
                preBufWriteIdx = 0
                dormant = false
            }
        }

        if (dormant) {
            val copyLen = count.coerceAtMost(FRAME_SAMPLES)
            System.arraycopy(pcm, 0, preBufRing[preBufWriteIdx], 0, copyLen)
            preBufWriteIdx = (preBufWriteIdx + 1) % PRE_BUF_FRAMES
            preBufCount = (preBufCount + 1).coerceAtMost(PRE_BUF_FRAMES)
        } else {
            offerPcmCopy(pcm, count)
        }
    }

    fun updateEntries(newEntries: List<WakeEntry>, newThreshold: Float? = null): Result<List<String>> {
        if (newEntries.isEmpty() || newEntries.size > 5) {
            return Result.failure(IllegalArgumentException("唤醒词数量需为 1–5 个"))
        }
        val normalized = newEntries
            .map { WakeEntry(it.text.trim(), it.tokens.trim().replace(Regex("\\s+"), " ")) }
            .filter { it.text.isNotEmpty() && it.tokens.isNotEmpty() }
            .distinctBy { it.text }
        if (normalized.isEmpty()) {
            return Result.failure(IllegalArgumentException("有效唤醒词为空"))
        }

        if (validTokens.isEmpty() && tokensFile.exists()) {
            validTokens = loadValidTokens()
        }
        if (validTokens.isNotEmpty()) {
            for (entry in normalized) {
                val bad = entry.tokens.split(' ').filter { it !in validTokens }
                if (bad.isNotEmpty()) {
                    return Result.failure(IllegalArgumentException("「${entry.text}」包含模型不支持的音素: ${bad.joinToString(",")}"))
                }
            }
        }

        val targetThreshold = (newThreshold ?: threshold).coerceIn(0.05f, 0.80f)
        return try {
            val t0 = System.currentTimeMillis()
            synchronized(spotterLock) {
                rebuildSpotterLocked(normalized, targetThreshold)
            }
            entries = normalized
            threshold = targetThreshold
            saveEntriesToPrefs(normalized, targetThreshold)
            val elapsed = System.currentTimeMillis() - t0
            Log.i(TAG, "KwsEngine hot-reloaded in ${elapsed}ms words=${getWords()} threshold=$threshold")
            Result.success(getWords())
        } catch (t: Throwable) {
            Log.e(TAG, "KwsEngine hot-reload failed: ${t.message}", t)
            Result.failure(t)
        }
    }

    fun updateThreshold(newThreshold: Float): Result<List<String>> {
        return updateEntries(entries, newThreshold)
    }

    fun release() {
        workerRunning = false
        workerThread?.interrupt()
        try {
            workerThread?.join(400)
        } catch (_: InterruptedException) {}
        workerThread = null
        pcmQueue.clear()
        synchronized(spotterLock) {
            releaseSpotterLocked()
        }
        ready = false
    }

    private fun startWorkerLocked() {
        if (workerRunning) return
        workerRunning = true
        workerThread = Thread({
            val reusableFloats = FloatArray(FRAME_SAMPLES)
            while (workerRunning) {
                val chunk = try {
                    pcmQueue.poll(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                if (!enabled) {
                    releaseFrameBuf(chunk)
                    continue
                }
                val floats = if (chunk.size == FRAME_SAMPLES) reusableFloats else FloatArray(chunk.size)
                for (i in chunk.indices) {
                    floats[i] = chunk[i] / 32768f
                }
                releaseFrameBuf(chunk)

                var detectedKeyword: String? = null
                synchronized(spotterLock) {
                    val sp = spotter ?: return@synchronized
                    val st = stream ?: return@synchronized
                    st.acceptWaveform(floats, SAMPLE_RATE)
                    while (sp.isReady(st)) {
                        sp.decode(st)
                        val res = sp.getResult(st)
                        val kw = res.keyword.trim()
                        if (kw.isNotEmpty()) {
                            sp.reset(st)
                            detectedKeyword = kw
                            break
                        }
                    }
                }

                val kw = detectedKeyword ?: continue
                val now = System.currentTimeMillis()
                if (now < mutedUntilMs) {
                    Log.d(TAG, "KWS ignored during mute: $kw")
                    continue
                }
                if (now - lastTriggerMs < COOLDOWN_MS) {
                    Log.d(TAG, "KWS ignored during cooldown: $kw")
                    continue
                }
                lastTriggerMs = now
                Log.i(TAG, "KWS triggered wake word: '$kw'")
                onWakeDetected(kw)
            }
        }, "x08a-kws").apply { start() }
    }

    private fun rebuildSpotterLocked(targetEntries: List<WakeEntry>, targetThreshold: Float) {
        if (!modelDir.exists()) modelDir.mkdirs()
        val lines = targetEntries.joinToString("\n") { entry ->
            val label = entry.text.replace(Regex("\\s+"), "_")
            "${entry.tokens} @$label"
        } + "\n"
        keywordsFile.writeText(lines, Charsets.UTF_8)

        val featCfg = FeatureConfig().apply {
            sampleRate = SAMPLE_RATE
            featureDim = 80
        }
        val transducerCfg = OnlineTransducerModelConfig().apply {
            encoder = encoderFile.absolutePath
            decoder = decoderFile.absolutePath
            joiner = joinerFile.absolutePath
        }
        val modelCfg = OnlineModelConfig().apply {
            transducer = transducerCfg
            tokens = tokensFile.absolutePath
            numThreads = 1
            provider = "cpu"
            debug = false
        }
        val kwsCfg = KeywordSpotterConfig().apply {
            featConfig = featCfg
            modelConfig = modelCfg
            maxActivePaths = 4
            keywordsFile = this@KwsEngine.keywordsFile.absolutePath
            keywordsScore = 1.5f
            keywordsThreshold = targetThreshold
            numTrailingBlanks = 1
        }

        val newSpotter = KeywordSpotter(null, kwsCfg)
        val newStream = newSpotter.createStream("")
        releaseSpotterLocked()
        spotter = newSpotter
        stream = newStream
    }

    private fun releaseSpotterLocked() {
        try {
            stream?.release()
        } catch (_: Throwable) {}
        stream = null
        try {
            spotter?.release()
        } catch (_: Throwable) {}
        spotter = null
    }

    private fun copyAssetsIfNeeded() {
        if (!modelDir.exists()) modelDir.mkdirs()
        val files = listOf("encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt")
        val am = context.assets
        for (name in files) {
            val dest = File(modelDir, name)
            val assetPath = "$ASSET_DIR/$name"
            val assetSize = am.open(assetPath).use { it.available().toLong() }
            if (dest.exists() && dest.length() > 0L && (assetSize <= 0L || dest.length() == assetSize)) {
                continue
            }
            am.open(assetPath).use { input ->
                FileOutputStream(dest).use { out ->
                    input.copyTo(out)
                }
            }
        }
    }

    private fun loadValidTokens(): Set<String> {
        val set = HashSet<String>(256)
        tokensFile.forEachLine(Charsets.UTF_8) { line ->
            val t = line.trim().split(' ').firstOrNull()
            if (!t.isNullOrEmpty()) set.add(t)
        }
        return set
    }

    private fun loadEntriesFromPrefs(): List<WakeEntry> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ENTRIES_JSON, null) ?: return DEFAULT_ENTRIES
        return try {
            val arr = gson.fromJson(raw, JsonArray::class.java) ?: return DEFAULT_ENTRIES
            val list = ArrayList<WakeEntry>()
            for (el in arr) {
                val obj = el.asJsonObject
                val text = obj.get("text")?.asString?.trim().orEmpty()
                val tokens = obj.get("tokens")?.asString?.trim().orEmpty()
                if (text.isNotEmpty() && tokens.isNotEmpty()) {
                    list.add(WakeEntry(text, tokens))
                }
            }
            if (list.isNotEmpty()) list else DEFAULT_ENTRIES
        } catch (_: Throwable) {
            DEFAULT_ENTRIES
        }
    }

    private fun saveEntriesToPrefs(list: List<WakeEntry>, savedThreshold: Float) {
        val arr = JsonArray()
        for (e in list) {
            arr.add(JsonObject().apply {
                addProperty("text", e.text)
                addProperty("tokens", e.tokens)
            })
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENTRIES_JSON, gson.toJson(arr))
            .putFloat(KEY_THRESHOLD, savedThreshold)
            .apply()
    }
}
