package com.auragrid.x08a

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.gson.JsonObject
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.roundToInt

class AuraVoiceService : Service(), XiaozhiClient.Listener {

    companion object {
        private const val TAG = "AuraX08A"
        private const val CHANNEL_ID = "aura_x08a_voice"
        private const val NOTIF_ID = 1001
        internal const val NATURAL_BARGE_IN_MAX_TTS_VOLUME_PERCENT = 65

        const val PREFS = "aura_x08a_prefs"
        const val KEY_URL = "ws_url"
        const val KEY_CLIENT_ID = "client_id"
        const val KEY_NORMAL_BRIGHTNESS = "normal_brightness"
        const val KEY_STANDBY_BRIGHTNESS = "standby_brightness"
        const val KEY_STANDBY_TIMEOUT_SEC = "standby_timeout_sec"
        const val KEY_AUTO_LIGHT_SENSOR = "auto_light_sensor"
        const val KEY_SHOW_DEBUG_INFO = "show_debug_info"
        const val KEY_SOURCE_MODE = "source_mode"
        const val KEY_KWS_ENABLED = "kws_enabled"
        const val KEY_KWS_THRESHOLD = "kws_threshold"
        const val KEY_KWS_POWER_SAVE = "kws_power_save"
        const val KEY_CONTINUOUS_DIALOG = "continuous_dialog"
        const val KEY_FOLLOW_UP_TIMEOUT_SEC = "follow_up_timeout_sec"
        const val KEY_BARGE_IN_ENABLED = "barge_in_enabled"
        const val KEY_NATURAL_BARGE_IN = "natural_barge_in"
        const val KEY_BARGE_IN_SENSITIVITY = "barge_in_sensitivity"
        const val KEY_MIGRATED_3CH_AEC = "migrated_3ch_aec_v080"
        const val KEY_VOL_SCHED_ENABLED = "vol_sched_enabled"
        const val KEY_DAY_START_HOUR = "vol_day_start_hour"
        const val KEY_NIGHT_START_HOUR = "vol_night_start_hour"
        const val KEY_DAY_VOL_PERCENT = "vol_day_percent"
        const val KEY_NIGHT_VOL_PERCENT = "vol_night_percent"

        const val DEFAULT_URL = "ws://10.0.0.7:8000/xiaozhi/v1/"
        const val DEVICE_ID = "aa:08:a2:54:16:08"
        const val DEFAULT_NORMAL_BRIGHTNESS = 75
        const val DEFAULT_STANDBY_BRIGHTNESS = 8
        const val DEFAULT_STANDBY_TIMEOUT_SEC = 60
        const val DEFAULT_KWS_THRESHOLD = 0.25f
        const val DEFAULT_FOLLOW_UP_TIMEOUT_SEC = 10
        const val INITIAL_LISTEN_TIMEOUT_SEC = 12
        const val THINKING_TIMEOUT_SEC = 20
        const val DEFAULT_DAY_START_HOUR = 7
        const val DEFAULT_NIGHT_START_HOUR = 22
        const val DEFAULT_DAY_VOL_PERCENT = 70
        const val DEFAULT_NIGHT_VOL_PERCENT = 35
        private val EXIT_UTTERANCE_REGEX = Regex(
            "^(?:请|好|好了|行|行了|那)?(?:你?退[下出]|退出(?:系统|对话)?|结束(?:本次|这次)?对话|不需要你了|没你(?:什么)?事了|你?休息吧|你不用管了|再见|拜拜|晚安|闭嘴|先退[下出])[吧啊呀啦呢哦]?$"
        )
    }

    data class UiState(
        val connected: Boolean = false,
        val connDetail: String = "连接中...",
        val connError: Boolean = false,
        val faceState: RobotFaceView.State = RobotFaceView.State.IDLE,
        val emotion: String = "neutral",
        val rmsNorm: Float = 0f,
        val rmsRaw: Int = 0,
        val userText: String = "喊「${KwsEngine.DEFAULT_WAKE_WORD}」或点击「唤醒对话」开始交互",
        val botText: String = "准备就绪",
        val isListening: Boolean = false,
        val sourceMode: AudioEngine.SourceMode = AudioEngine.SourceMode.VOICE_RECOGNITION,
        val xiaoAiStopped: Boolean = true,
        val wsUrl: String = DEFAULT_URL,
        val normalBrightness: Int = DEFAULT_NORMAL_BRIGHTNESS,
        val standbyBrightness: Int = DEFAULT_STANDBY_BRIGHTNESS,
        val standbyTimeoutSec: Int = DEFAULT_STANDBY_TIMEOUT_SEC,
        val autoLightSensor: Boolean = true,
        val showDebugInfo: Boolean = false,
        val deviceId: String = DEVICE_ID,
        val kwsEnabled: Boolean = true,
        val kwsPowerSave: Boolean = true,
        val kwsReady: Boolean = false,
        val kwsThreshold: Float = DEFAULT_KWS_THRESHOLD,
        val wakeWords: List<String> = listOf(KwsEngine.DEFAULT_WAKE_WORD),
        val continuousDialog: Boolean = true,
        val followUpTimeoutSec: Int = DEFAULT_FOLLOW_UP_TIMEOUT_SEC,
        val bargeInEnabled: Boolean = true,
        val naturalBargeIn: Boolean = true,
        val bargeInSensitivity: Int = BargeInEngine.Sensitivity.STANDARD.id,
        val vadReady: Boolean = false,
        val aecStatus: String = "初始化中...",
        val inFollowUp: Boolean = false,
        val volumeScheduleEnabled: Boolean = true,
        val dayStartHour: Int = DEFAULT_DAY_START_HOUR,
        val nightStartHour: Int = DEFAULT_NIGHT_START_HOUR,
        val dayVolumePercent: Int = DEFAULT_DAY_VOL_PERCENT,
        val nightVolumePercent: Int = DEFAULT_NIGHT_VOL_PERCENT,
        val fastStandbyHintSeq: Int = 0,
        val playbackLevel: Float = 0f,
        val wakePulseSeq: Int = 0
    )

    interface StateListener {
        fun onStateChanged(state: UiState)
    }

    inner class LocalBinder : Binder() {
        fun getService(): AuraVoiceService = this@AuraVoiceService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<StateListener>()

    private lateinit var audioEngine: AudioEngine
    private lateinit var kwsEngine: KwsEngine
    private lateinit var bargeInEngine: BargeInEngine
    private lateinit var wsClient: XiaozhiClient
    private lateinit var deviceMcp: DeviceMcpHandler
    private var wakeLock: PowerManager.WakeLock? = null
    private val bargeLock = Any()

    @Volatile
    private var uiState = UiState()

    @Volatile
    private var isUiForeground = false

    @Volatile
    private var uiWakeCallback: ((String) -> Unit)? = null

    @Volatile
    private var mcpBrightnessCallback: ((Int) -> Unit)? = null

    @Volatile
    private var pendingListenUntilMs = 0L

    @Volatile
    private var suppressAudioUntilNextTtsStart = false

    @Volatile
    private var checkVolumeOnNextTtsFrame = true

    @Volatile
    private var isInStandby = false

    @Volatile
    private var pendingVolumeResetOnWake = false

    @Volatile var latestMicLevel = 0f; private set
    @Volatile var latestMicRaw = 0; private set
    @Volatile var latestPlaybackLevel = 0f; private set
    private var lastDebugRmsPushMs = 0L

    @Volatile
    private var wokenFromStandby = false

    @Volatile
    private var skipFollowUpOnce = false

    @Volatile
    private var lastPeriodIsNight: Boolean? = null

    private val listenTimeoutRunnable = Runnable { onListenTimeout() }
    private val thinkingTimeoutRunnable = Runnable { onThinkingTimeout() }
    private val periodTicker = object : Runnable {
        override fun run() {
            val nowNight = isNightPeriod()
            val prev = lastPeriodIsNight
            if (prev != null && nowNight != prev) {
                lastPeriodIsNight = nowNight
                applyScheduledVolumeIfNeeded("period_changed")
            } else if (prev == null) {
                lastPeriodIsNight = nowNight
            }
            mainHandler.postDelayed(this, 60_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification())

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AuraX08A::VoiceWakeLock")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var clientId = prefs.getString(KEY_CLIENT_ID, null)
        if (clientId.isNullOrEmpty()) {
            clientId = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_CLIENT_ID, clientId).apply()
        }
        val wsUrl = prefs.getString(KEY_URL, DEFAULT_URL) ?: DEFAULT_URL
        val normalBri = prefs.getInt(KEY_NORMAL_BRIGHTNESS, DEFAULT_NORMAL_BRIGHTNESS).coerceIn(10, 100)
        val standbyBri = prefs.getInt(KEY_STANDBY_BRIGHTNESS, DEFAULT_STANDBY_BRIGHTNESS).coerceIn(2, 30)
        val standbySec = prefs.getInt(KEY_STANDBY_TIMEOUT_SEC, DEFAULT_STANDBY_TIMEOUT_SEC)
        val autoAls = prefs.getBoolean(KEY_AUTO_LIGHT_SENSOR, true)
        val showDebugInfo = prefs.getBoolean(KEY_SHOW_DEBUG_INFO, false)
        var savedModeName = prefs.getString(KEY_SOURCE_MODE, AudioEngine.SourceMode.VOICE_RECOGNITION.name)
        if (!prefs.getBoolean(KEY_MIGRATED_3CH_AEC, false)) {
            if (savedModeName == AudioEngine.SourceMode.VOICE_COMMUNICATION.name) {
                savedModeName = AudioEngine.SourceMode.VOICE_RECOGNITION.name
                prefs.edit()
                    .putString(KEY_SOURCE_MODE, savedModeName)
                    .putBoolean(KEY_MIGRATED_3CH_AEC, true)
                    .apply()
                Log.i(TAG, "Migrated source_mode to VOICE_RECOGNITION for 3ch HW EchoRef AEC")
            } else {
                prefs.edit().putBoolean(KEY_MIGRATED_3CH_AEC, true).apply()
            }
        }
        val savedMode = AudioEngine.SourceMode.values().firstOrNull { it.name == savedModeName }
            ?: AudioEngine.SourceMode.VOICE_RECOGNITION
        val kwsEnabled = prefs.getBoolean(KEY_KWS_ENABLED, true)
        val kwsPowerSave = prefs.getBoolean(KEY_KWS_POWER_SAVE, true)
        val continuousDialog = prefs.getBoolean(KEY_CONTINUOUS_DIALOG, true)
        val followUpTimeoutSec = prefs.getInt(KEY_FOLLOW_UP_TIMEOUT_SEC, DEFAULT_FOLLOW_UP_TIMEOUT_SEC).coerceIn(5, 30)
        val bargeInEnabled = prefs.getBoolean(KEY_BARGE_IN_ENABLED, true)
        val naturalBargeIn = prefs.getBoolean(KEY_NATURAL_BARGE_IN, true)
        val bargeInSensitivity = prefs.getInt(KEY_BARGE_IN_SENSITIVITY, BargeInEngine.Sensitivity.STANDARD.id).coerceIn(0, 2)
        val volSchedEnabled = prefs.getBoolean(KEY_VOL_SCHED_ENABLED, true)
        val dayStartHour = prefs.getInt(KEY_DAY_START_HOUR, DEFAULT_DAY_START_HOUR).coerceIn(0, 23)
        val nightStartHour = prefs.getInt(KEY_NIGHT_START_HOUR, DEFAULT_NIGHT_START_HOUR).coerceIn(0, 23)
        val dayVolPercent = prefs.getInt(KEY_DAY_VOL_PERCENT, DEFAULT_DAY_VOL_PERCENT).coerceIn(10, 100)
        val nightVolPercent = prefs.getInt(KEY_NIGHT_VOL_PERCENT, DEFAULT_NIGHT_VOL_PERCENT).coerceIn(5, 80)

        kwsEngine = KwsEngine(this) { word ->
            onWakeWordDetected(word)
        }.apply {
            enabled = kwsEnabled
            powerSave = kwsPowerSave
        }

        bargeInEngine = BargeInEngine(this) { leadingPcm ->
            onNaturalVoiceBargeIn(leadingPcm)
        }.apply {
            naturalBargeInEnabled = naturalBargeIn && bargeInEnabled
            sensitivity = BargeInEngine.Sensitivity.fromId(bargeInSensitivity)
        }

        uiState = uiState.copy(
            wsUrl = wsUrl,
            normalBrightness = normalBri,
            standbyBrightness = standbyBri,
            standbyTimeoutSec = standbySec,
            autoLightSensor = autoAls,
            showDebugInfo = showDebugInfo,
            sourceMode = savedMode,
            kwsEnabled = kwsEnabled,
            kwsPowerSave = kwsPowerSave,
            kwsThreshold = kwsEngine.threshold,
            wakeWords = kwsEngine.getWords(),
            continuousDialog = continuousDialog,
            followUpTimeoutSec = followUpTimeoutSec,
            bargeInEnabled = bargeInEnabled,
            naturalBargeIn = naturalBargeIn,
            bargeInSensitivity = bargeInSensitivity,
            volumeScheduleEnabled = volSchedEnabled,
            dayStartHour = dayStartHour,
            nightStartHour = nightStartHour,
            dayVolumePercent = dayVolPercent,
            nightVolumePercent = nightVolPercent,
            userText = "喊「${kwsEngine.getWords().firstOrNull() ?: KwsEngine.DEFAULT_WAKE_WORD}」或点击「唤醒对话」开始交互"
        )

        audioEngine = AudioEngine(
            onRmsLevel = { norm, rawRms ->
                latestMicLevel = norm
                latestMicRaw = rawRms
                if (uiState.showDebugInfo) {
                    val now = System.currentTimeMillis()
                    if (now - lastDebugRmsPushMs >= 250L) {
                        lastDebugRmsPushMs = now
                        updateState(uiState.copy(rmsNorm = norm, rmsRaw = rawRms))
                    }
                }
            },
            onOpusFrame = { opus ->
                wsClient.sendOpusAudio(opus)
            },
            onStatus = { status ->
                updateState(uiState.copy(botText = status))
            },
            onPcmFrame = { pcm, len ->
                if (!uiState.isListening) {
                    kwsEngine.feedPcm(pcm, len, latestMicRaw)
                }
            },
            onPlaybackDrained = {
                onTtsPlaybackDrained()
            },
            onPlaybackLevel = { level ->
                latestPlaybackLevel = level
            },
            onAudioFrame = { mic, ref, len, outClean ->
                bargeInEngine.processFrame(mic, ref, len, outClean)
            },
            onAecRefStatusChanged = { refStatus ->
                updateAecStatusLabel(refStatus)
            }
        ).apply {
            sourceMode = savedMode
        }

        deviceMcp = DeviceMcpHandler(
            context = this,
            initialBrightness = normalBri,
            onBrightnessChanged = { percent ->
                val clamped = percent.coerceIn(5, 100)
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_NORMAL_BRIGHTNESS, clamped)
                    .apply()
                updateState(uiState.copy(normalBrightness = clamped))
                mainHandler.post {
                    mcpBrightnessCallback?.invoke(clamped)
                }
                triggerWake("mcp_brightness")
            },
            onThemeChanged = { theme ->
                Log.i(TAG, "Theme changed via MCP: $theme")
            },
            onGetWakeWords = { kwsEngine.getWords() },
            onSetWakeWords = { entries ->
                val res = kwsEngine.updateEntries(entries)
                if (res.isSuccess) {
                    val words = res.getOrDefault(emptyList())
                    updateState(uiState.copy(
                        wakeWords = words,
                        botText = "唤醒词已热更新: ${words.joinToString("、")}"
                    ))
                }
                res
            }
        )

        wsClient = XiaozhiClient(DEVICE_ID, clientId, this)
        wsClient.connect(wsUrl)
        ensureMicStarted()
        lastPeriodIsNight = isNightPeriod()
        applyScheduledVolumeIfNeeded("service_start")
        mainHandler.postDelayed(periodTicker, 60_000L)
        kwsEngine.initAsync { ok, words ->
            updateState(uiState.copy(
                kwsReady = ok,
                wakeWords = words,
                botText = if (ok) "离线唤醒已就绪 (${words.joinToString("、")})" else "离线唤醒初始化失败"
            ))
        }
        bargeInEngine.initAsync { _, vadOk ->
            updateState(uiState.copy(vadReady = vadOk))
            updateAecStatusLabel(audioEngine.aecRefStatus)
        }
        Log.i(TAG, "AuraVoiceService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        bargeInEngine.setSpeaking(false)
        wsClient.disconnect()
        audioEngine.releaseAll()
        kwsEngine.release()
        bargeInEngine.release()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {}
        wakeLock = null
        Log.i(TAG, "AuraVoiceService destroyed")
        super.onDestroy()
    }

    fun addListener(listener: StateListener) {
        listeners.add(listener)
        mainHandler.post { listener.onStateChanged(uiState) }
    }

    fun removeListener(listener: StateListener) {
        listeners.remove(listener)
    }

    fun setUiForeground(foreground: Boolean) {
        isUiForeground = foreground
    }

    fun setUiWakeCallback(callback: ((String) -> Unit)?) {
        uiWakeCallback = callback
    }

    fun setMcpBrightnessCallback(callback: ((Int) -> Unit)?) {
        mcpBrightnessCallback = callback
    }

    fun getCurrentState(): UiState = uiState

    fun ensureMicStarted() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            audioEngine.startMicLoop()
        }
    }

    fun toggleTalk() {
        mainHandler.removeCallbacks(listenTimeoutRunnable)
        mainHandler.removeCallbacks(thinkingTimeoutRunnable)
        wokenFromStandby = false
        if (!wsClient.isConnected) {
            pendingListenUntilMs = System.currentTimeMillis() + 5000L
            updateState(uiState.copy(botText = "正在重连网关，随后自动开启拾音..."))
            wsClient.connect(uiState.wsUrl)
            return
        }
        if (!uiState.isListening) {
            updateState(uiState.copy(wakePulseSeq = uiState.wakePulseSeq + 1))
            startListeningInternal(isFollowUp = false)
        } else {
            audioEngine.streamingToServer = false
            wsClient.sendListenStop()
            updateState(uiState.copy(
                isListening = false,
                inFollowUp = false,
                faceState = RobotFaceView.State.THINKING
            ))
            mainHandler.postDelayed(thinkingTimeoutRunnable, THINKING_TIMEOUT_SEC * 1000L)
        }
    }

    private fun startListeningInternal(isFollowUp: Boolean) {
        mainHandler.removeCallbacks(listenTimeoutRunnable)
        mainHandler.removeCallbacks(thinkingTimeoutRunnable)
        skipFollowUpOnce = false
        audioEngine.stopPlaybackNow()
        audioEngine.streamingToServer = true
        wsClient.sendListenStart("auto")
        updateState(uiState.copy(
            isListening = true,
            inFollowUp = isFollowUp,
            faceState = RobotFaceView.State.LISTENING
        ))
        val timeoutSec = if (isFollowUp) uiState.followUpTimeoutSec else INITIAL_LISTEN_TIMEOUT_SEC
        mainHandler.postDelayed(listenTimeoutRunnable, timeoutSec * 1000L)
    }

    fun abortNow() {
        synchronized(bargeLock) {
            val wasInConversation = uiState.isListening ||
                uiState.faceState == RobotFaceView.State.THINKING ||
                uiState.faceState == RobotFaceView.State.SPEAKING
            mainHandler.removeCallbacks(listenTimeoutRunnable)
            mainHandler.removeCallbacks(thinkingTimeoutRunnable)
            wokenFromStandby = false
            skipFollowUpOnce = false
            pendingListenUntilMs = 0L
            suppressAudioUntilNextTtsStart = true
            bargeInEngine.setSpeaking(false)
            audioEngine.streamingToServer = false
            audioEngine.stopPlaybackNow()
            wsClient.sendAbort("manual_abort")
            updateState(uiState.copy(
                isListening = false,
                inFollowUp = false,
                faceState = RobotFaceView.State.IDLE,
                playbackLevel = 0f,
                botText = "已停止"
            ))
            if (wasInConversation) audioEngine.playEndChime()
        }
    }

    fun bargeInNow(reason: String, label: String) {
        synchronized(bargeLock) {
            mainHandler.removeCallbacks(listenTimeoutRunnable)
            mainHandler.removeCallbacks(thinkingTimeoutRunnable)
            wokenFromStandby = false
            skipFollowUpOnce = false
            suppressAudioUntilNextTtsStart = true
            bargeInEngine.setSpeaking(false)
            audioEngine.stopPlaybackNow()
            wsClient.sendAbort(reason)
            if (isInStandby || pendingVolumeResetOnWake) {
                pendingVolumeResetOnWake = false
                applyScheduledVolumeIfNeeded("wake_pre_chime")
            }
            kwsEngine.muteFor(700L)
            updateState(uiState.copy(
                isListening = false,
                inFollowUp = false,
                faceState = RobotFaceView.State.IDLE,
                playbackLevel = 0f,
                wakePulseSeq = uiState.wakePulseSeq + 1,
                userText = label,
                botText = "已打断，请讲..."
            ))
            triggerWake("barge_in:$reason")
            playWakeChimeThenListen()
        }
    }

    private fun onNaturalVoiceBargeIn(leadingPcm: ShortArray) {
        synchronized(bargeLock) {
            val cur = uiState
            if (cur.faceState != RobotFaceView.State.SPEAKING || !cur.bargeInEnabled || !cur.naturalBargeIn) {
                return
            }
            mainHandler.removeCallbacks(listenTimeoutRunnable)
            mainHandler.removeCallbacks(thinkingTimeoutRunnable)
            wokenFromStandby = false
            skipFollowUpOnce = false
            suppressAudioUntilNextTtsStart = true
            bargeInEngine.setSpeaking(false)
            audioEngine.stopPlaybackNow()
            kwsEngine.muteFor(500L)

            if (wsClient.isConnected) {
                wsClient.sendAbort("voice_barge_in")
                wsClient.sendListenStart("auto")
                audioEngine.sendPreRollPcm(leadingPcm)
                audioEngine.streamingToServer = true
                updateState(cur.copy(
                    isListening = true,
                    inFollowUp = false,
                    faceState = RobotFaceView.State.LISTENING,
                    playbackLevel = 0f,
                    userText = "正在聆听插话...",
                    botText = "请讲..."
                ))
                triggerWake("natural_barge_in")
                mainHandler.postDelayed(listenTimeoutRunnable, INITIAL_LISTEN_TIMEOUT_SEC * 1000L)
            } else {
                pendingListenUntilMs = System.currentTimeMillis() + 5000L
                updateState(cur.copy(
                    isListening = false,
                    inFollowUp = false,
                    faceState = RobotFaceView.State.IDLE,
                    playbackLevel = 0f,
                    botText = "正在重连网关，随后自动开启拾音..."
                ))
                wsClient.connect(cur.wsUrl)
            }
        }
    }

    fun playTestTone() {
        audioEngine.playTestTone()
    }

    fun setSourceMode(mode: AudioEngine.SourceMode) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SOURCE_MODE, mode.name)
            .apply()
        updateState(uiState.copy(sourceMode = mode))
        audioEngine.restartMicWithMode(mode)
    }

    fun toggleXiaoAi() {
        val targetEnable = uiState.xiaoAiStopped
        audioEngine.setStockXiaoAiEnabled(targetEnable) { ok, msg ->
            val nextStopped = if (ok) !targetEnable else uiState.xiaoAiStopped
            updateState(uiState.copy(xiaoAiStopped = nextStopped, botText = msg))
        }
    }

    fun updateWsUrl(url: String) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URL, trimmed)
            .apply()
        updateState(uiState.copy(wsUrl = trimmed))
        wsClient.connect(trimmed)
    }

    fun reconnectNow() {
        wsClient.connect(uiState.wsUrl)
    }

    fun updateDisplayPrefs(
        normalBrightness: Int,
        standbyBrightness: Int,
        standbyTimeoutSec: Int,
        autoLightSensor: Boolean,
        showDebugInfo: Boolean
    ) {
        val nBri = normalBrightness.coerceIn(10, 100)
        val sBri = standbyBrightness.coerceIn(2, 30)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_NORMAL_BRIGHTNESS, nBri)
            .putInt(KEY_STANDBY_BRIGHTNESS, sBri)
            .putInt(KEY_STANDBY_TIMEOUT_SEC, standbyTimeoutSec)
            .putBoolean(KEY_AUTO_LIGHT_SENSOR, autoLightSensor)
            .putBoolean(KEY_SHOW_DEBUG_INFO, showDebugInfo)
            .apply()
        deviceMcp.syncBrightness(nBri)
        updateState(uiState.copy(
            normalBrightness = nBri,
            standbyBrightness = sBri,
            standbyTimeoutSec = standbyTimeoutSec,
            autoLightSensor = autoLightSensor,
            showDebugInfo = showDebugInfo
        ))
    }

    fun updateKwsPrefs(enabled: Boolean, threshold: Float, powerSave: Boolean = uiState.kwsPowerSave) {
        val clamped = threshold.coerceIn(0.05f, 0.80f)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_KWS_ENABLED, enabled)
            .putFloat(KEY_KWS_THRESHOLD, clamped)
            .putBoolean(KEY_KWS_POWER_SAVE, powerSave)
            .apply()
        kwsEngine.enabled = enabled
        kwsEngine.powerSave = powerSave
        updateState(uiState.copy(kwsEnabled = enabled, kwsThreshold = clamped, kwsPowerSave = powerSave))
        if (kotlin.math.abs(kwsEngine.threshold - clamped) > 0.005f) {
            Thread({
                kwsEngine.updateThreshold(clamped)
            }, "x08a-kws-thresh").start()
        }
    }

    fun updateDialogPrefs(
        continuousDialog: Boolean,
        followUpTimeoutSec: Int,
        bargeInEnabled: Boolean,
        naturalBargeIn: Boolean,
        bargeInSensitivity: Int
    ) {
        val clampedSec = followUpTimeoutSec.coerceIn(5, 30)
        val clampedSens = bargeInSensitivity.coerceIn(0, 2)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CONTINUOUS_DIALOG, continuousDialog)
            .putInt(KEY_FOLLOW_UP_TIMEOUT_SEC, clampedSec)
            .putBoolean(KEY_BARGE_IN_ENABLED, bargeInEnabled)
            .putBoolean(KEY_NATURAL_BARGE_IN, naturalBargeIn)
            .putInt(KEY_BARGE_IN_SENSITIVITY, clampedSens)
            .apply()
        bargeInEngine.naturalBargeInEnabled = bargeInEnabled && naturalBargeIn
        bargeInEngine.sensitivity = BargeInEngine.Sensitivity.fromId(clampedSens)
        updateState(uiState.copy(
            continuousDialog = continuousDialog,
            followUpTimeoutSec = clampedSec,
            bargeInEnabled = bargeInEnabled,
            naturalBargeIn = naturalBargeIn,
            bargeInSensitivity = clampedSens
        ))
    }

    private fun updateAecStatusLabel(refStatus: AudioEngine.AecRefStatus) {
        val aecPart = if (bargeInEngine.aecAvailable) "SpeexDSP AEC (${refStatus.label})" else "原生库未加载"
        mainHandler.post {
            updateState(uiState.copy(aecStatus = aecPart))
        }
    }

    fun updateVolumeSchedulePrefs(
        enabled: Boolean,
        dayStartHour: Int,
        nightStartHour: Int,
        dayVolumePercent: Int,
        nightVolumePercent: Int
    ) {
        val dHour = dayStartHour.coerceIn(0, 23)
        val nHour = nightStartHour.coerceIn(0, 23)
        val dVol = dayVolumePercent.coerceIn(10, 100)
        val nVol = nightVolumePercent.coerceIn(5, 80)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_VOL_SCHED_ENABLED, enabled)
            .putInt(KEY_DAY_START_HOUR, dHour)
            .putInt(KEY_NIGHT_START_HOUR, nHour)
            .putInt(KEY_DAY_VOL_PERCENT, dVol)
            .putInt(KEY_NIGHT_VOL_PERCENT, nVol)
            .apply()
        updateState(uiState.copy(
            volumeScheduleEnabled = enabled,
            dayStartHour = dHour,
            nightStartHour = nHour,
            dayVolumePercent = dVol,
            nightVolumePercent = nVol
        ))
        lastPeriodIsNight = isNightPeriod(dHour, nHour)
        if (enabled) {
            applyScheduledVolumeIfNeeded("prefs_updated")
        }
    }

    fun onStandbyStateChanged(inStandby: Boolean) {
        if (inStandby) {
            isInStandby = true
            pendingVolumeResetOnWake = true
        } else {
            isInStandby = false
            if (pendingVolumeResetOnWake) {
                pendingVolumeResetOnWake = false
                applyScheduledVolumeIfNeeded("wake_from_standby")
            }
        }
    }

    fun isNightPeriod(
        dayStart: Int = uiState.dayStartHour,
        nightStart: Int = uiState.nightStartHour
    ): Boolean {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when {
            nightStart > dayStart -> hour >= nightStart || hour < dayStart
            nightStart < dayStart -> hour >= nightStart && hour < dayStart
            else -> false
        }
    }

    fun readCurrentSpeakerVolumePercent(): Int {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 70
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (curVol * 100f / maxVol).roundToInt().coerceIn(0, 100)
    }

    private fun currentScheduledVolumePercent(): Int =
        if (isNightPeriod()) uiState.nightVolumePercent else uiState.dayVolumePercent

    private fun applyScheduledVolumeIfNeeded(reason: String) {
        if (!uiState.volumeScheduleEnabled) return
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val targetPercent = currentScheduledVolumePercent()
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val idx = (targetPercent * maxVol / 100f).roundToInt().coerceIn(0, maxVol)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0)
        val period = if (isNightPeriod()) "NIGHT" else "DAY"
        Log.i(TAG, "Volume schedule applied ($reason): $targetPercent% ($idx/$maxVol, period=$period)")
    }

    private fun capTtsVolumeForNaturalBargeIn(state: UiState) {
        if (!state.bargeInEnabled || !state.naturalBargeIn) return

        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val stream = AudioManager.STREAM_MUSIC
        val maxVolume = am.getStreamMaxVolume(stream)
        val cappedVolume = maxVolume * NATURAL_BARGE_IN_MAX_TTS_VOLUME_PERCENT / 100
        val currentVolume = am.getStreamVolume(stream)
        if (currentVolume <= cappedVolume) return

        am.setStreamVolume(stream, cappedVolume, 0)
        Log.i(TAG, "Natural barge-in TTS volume capped: $currentVolume/$maxVolume -> $cappedVolume/$maxVolume")
    }

    private fun onWakeWordDetected(word: String) {
        if (uiState.isListening) return
        if (uiState.faceState == RobotFaceView.State.SPEAKING || uiState.faceState == RobotFaceView.State.THINKING) {
            if (!uiState.bargeInEnabled) return
            bargeInNow("wake_word_detected", "打断唤醒: 「$word」")
            return
        }
        mainHandler.removeCallbacks(listenTimeoutRunnable)
        mainHandler.removeCallbacks(thinkingTimeoutRunnable)
        wokenFromStandby = isInStandby
        if (isInStandby || pendingVolumeResetOnWake) {
            pendingVolumeResetOnWake = false
            applyScheduledVolumeIfNeeded("wake_pre_chime")
        }
        kwsEngine.muteFor(700L)
        updateState(uiState.copy(
            userText = "唤醒: 「$word」",
            botText = "我在，请讲...",
            wakePulseSeq = uiState.wakePulseSeq + 1
        ))
        triggerWake("kws:$word")
        playWakeChimeThenListen()
    }

    private fun playWakeChimeThenListen() {
        audioEngine.playWakeChime {
            mainHandler.post {
                if (uiState.isListening) return@post
                if (wsClient.isConnected) {
                    startListeningInternal(isFollowUp = false)
                } else {
                    pendingListenUntilMs = System.currentTimeMillis() + 5000L
                    updateState(uiState.copy(botText = "正在重连网关，随后自动开启拾音..."))
                    wsClient.connect(uiState.wsUrl)
                }
            }
        }
    }

    private fun onTtsPlaybackDrained() {
        mainHandler.post {
            bargeInEngine.setSpeaking(false)
            val shouldSkipFollowUp = skipFollowUpOnce
            skipFollowUpOnce = false
            if (suppressAudioUntilNextTtsStart) return@post
            if (uiState.faceState != RobotFaceView.State.SPEAKING) return@post
            if (!shouldSkipFollowUp && uiState.continuousDialog && wsClient.isConnected) {
                startListeningInternal(isFollowUp = true)
                val sec = uiState.followUpTimeoutSec
                updateState(uiState.copy(botText = "请继续说（${sec}秒内免唤醒）"))
            } else {
                audioEngine.streamingToServer = false
                updateState(uiState.copy(
                    isListening = false,
                    inFollowUp = false,
                    playbackLevel = 0f,
                    faceState = RobotFaceView.State.IDLE
                ))
                audioEngine.playEndChime()
            }
        }
    }

    private fun onListenTimeout() {
        if (!uiState.isListening) return
        val wasFollowUp = uiState.inFollowUp
        val fastStandby = wokenFromStandby && !wasFollowUp
        wokenFromStandby = false
        audioEngine.streamingToServer = false
        wsClient.sendListenStop()
        val wakeHint = uiState.wakeWords.firstOrNull() ?: KwsEngine.DEFAULT_WAKE_WORD
        val msg = if (wasFollowUp) "本轮对话已结束，喊「$wakeHint」随时唤醒" else "未听到有效指令，已返回待机"
        Log.i(TAG, "Listen timeout (followUp=$wasFollowUp, fastStandby=$fastStandby) -> IDLE")
        updateState(uiState.copy(
            isListening = false,
            inFollowUp = false,
            faceState = RobotFaceView.State.IDLE,
            botText = msg,
            fastStandbyHintSeq = uiState.fastStandbyHintSeq + if (fastStandby) 1 else 0
        ))
        audioEngine.playEndChime()
    }

    private fun onThinkingTimeout() {
        if (uiState.faceState != RobotFaceView.State.THINKING) return
        Log.w(TAG, "Thinking timeout (${THINKING_TIMEOUT_SEC}s) -> IDLE")
        wokenFromStandby = false
        updateState(uiState.copy(
            isListening = false,
            inFollowUp = false,
            faceState = RobotFaceView.State.IDLE,
            botText = "等待响应超时，已恢复待机"
        ))
    }

    override fun onRemoteConversationEnded() {
        synchronized(bargeLock) {
            val cur = uiState
            if (!cur.isListening && cur.faceState != RobotFaceView.State.THINKING &&
                cur.faceState != RobotFaceView.State.SPEAKING
            ) return

            mainHandler.removeCallbacks(listenTimeoutRunnable)
            mainHandler.removeCallbacks(thinkingTimeoutRunnable)
            pendingListenUntilMs = 0L
            wokenFromStandby = false
            skipFollowUpOnce = false
            suppressAudioUntilNextTtsStart = true
            bargeInEngine.setSpeaking(false)
            audioEngine.streamingToServer = false
            audioEngine.stopPlaybackNow()
            updateState(cur.copy(
                isListening = false,
                inFollowUp = false,
                faceState = RobotFaceView.State.IDLE,
                playbackLevel = 0f,
                botText = "本轮对话已结束"
            ))
            Log.i(TAG, "Aura end_conversation applied: microphone uplink stopped")
            audioEngine.playEndChime()
        }
    }

    override fun onConnectionChanged(connected: Boolean, detail: String, isError: Boolean) {
        if (!connected) checkVolumeOnNextTtsFrame = true
        val cur = uiState
        val nextFace = when {
            !connected && isError -> RobotFaceView.State.ERROR
            !connected -> RobotFaceView.State.IDLE
            connected && !cur.isListening && cur.faceState == RobotFaceView.State.ERROR -> RobotFaceView.State.IDLE
            else -> cur.faceState
        }
        val sessionEnded = !connected && !isError && (
            cur.isListening || cur.faceState == RobotFaceView.State.THINKING ||
                cur.faceState == RobotFaceView.State.SPEAKING
        )
        var nextBotText = cur.botText
        if (!connected) {
            mainHandler.removeCallbacks(listenTimeoutRunnable)
            mainHandler.removeCallbacks(thinkingTimeoutRunnable)
            wokenFromStandby = false
            skipFollowUpOnce = false
            bargeInEngine.setSpeaking(false)
            audioEngine.streamingToServer = false
            audioEngine.clearTtsStreamEnded()
            if (sessionEnded) {
                Log.i(TAG, "Session closed by server (code=1000) -> stopped streaming & returned to IDLE")
                nextBotText = "本轮对话已结束"
            }
        }
        updateState(cur.copy(
            connected = connected,
            connDetail = detail,
            connError = isError,
            isListening = if (!connected) false else cur.isListening,
            inFollowUp = if (!connected) false else cur.inFollowUp,
            playbackLevel = if (!connected) 0f else cur.playbackLevel,
            botText = nextBotText,
            faceState = nextFace
        ))
        if (sessionEnded) audioEngine.playEndChime()
    }

    override fun onHelloAck(sessionId: String, serverSampleRate: Int) {
        audioEngine.configurePlayback(serverSampleRate)
        if (System.currentTimeMillis() <= pendingListenUntilMs) {
            pendingListenUntilMs = 0L
            startListeningInternal(isFollowUp = false)
            return
        }
        pendingListenUntilMs = 0L
        updateState(uiState.copy(botText = "网关就绪 (${serverSampleRate}Hz)"))
    }

    private fun isExitUtterance(raw: String): Boolean {
        val cleaned = raw.replace(Regex("[\\s，,。！？!?.~～、]+"), "")
        if (cleaned.isEmpty() || cleaned.length > 14) return false
        return EXIT_UTTERANCE_REGEX.matches(cleaned)
    }

    override fun onSttText(text: String) {
        mainHandler.removeCallbacks(listenTimeoutRunnable)
        wokenFromStandby = false
        audioEngine.streamingToServer = false
        skipFollowUpOnce = isExitUtterance(text)
        if (skipFollowUpOnce) {
            Log.i(TAG, "Exit utterance detected ('$text') -> will return to IDLE after TTS")
        }
        updateState(uiState.copy(
            isListening = false,
            inFollowUp = false,
            userText = "我: $text",
            faceState = RobotFaceView.State.THINKING
        ))
        mainHandler.removeCallbacks(thinkingTimeoutRunnable)
        mainHandler.postDelayed(thinkingTimeoutRunnable, THINKING_TIMEOUT_SEC * 1000L)
        triggerWake("stt")
    }

    override fun onLlmEmotion(emotion: String, text: String) {
        updateState(uiState.copy(emotion = emotion))
    }

    override fun onTtsState(state: String, text: String?) {
        val cur = uiState
        when (state) {
            "start" -> {
                mainHandler.removeCallbacks(listenTimeoutRunnable)
                mainHandler.removeCallbacks(thinkingTimeoutRunnable)
                wokenFromStandby = false
                if (isInStandby || pendingVolumeResetOnWake) {
                    pendingVolumeResetOnWake = false
                    applyScheduledVolumeIfNeeded("wake_pre_tts")
                }
                checkVolumeOnNextTtsFrame = true
                suppressAudioUntilNextTtsStart = false
                audioEngine.clearTtsStreamEnded()
                audioEngine.streamingToServer = false
                audioEngine.resetTtsDiag()
                updateState(cur.copy(
                    isListening = false,
                    inFollowUp = false,
                    faceState = RobotFaceView.State.SPEAKING
                ))
                bargeInEngine.setSpeaking(true)
                triggerWake("tts_start")
            }
            "sentence_start" -> {
                if (!text.isNullOrBlank()) {
                    updateState(cur.copy(botText = text))
                }
            }
            "stop" -> {
                checkVolumeOnNextTtsFrame = true
                audioEngine.logTtsSummary()
                if (!suppressAudioUntilNextTtsStart) {
                    audioEngine.notifyTtsStreamEnded()
                }
            }
        }
    }

    override fun onAudioOut(opusFrame: ByteArray) {
        if (suppressAudioUntilNextTtsStart) return
        if (checkVolumeOnNextTtsFrame) {
            checkVolumeOnNextTtsFrame = false
            capTtsVolumeForNaturalBargeIn(uiState)
        }
        audioEngine.playOpusFrame(opusFrame)
    }

    override fun onMcpRequest(payload: JsonObject): JsonObject? {
        return deviceMcp.handleRequest(payload)
    }

    private fun triggerWake(reason: String) {
        mainHandler.post {
            uiWakeCallback?.invoke(reason)
            if (!isUiForeground) {
                try {
                    val i = Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    startActivity(i)
                } catch (t: Throwable) {
                    Log.w(TAG, "Bring to foreground failed: ${t.message}")
                }
            }
        }
    }

    private fun updateState(next: UiState) {
        uiState = next
        mainHandler.post {
            for (l in listeners) {
                l.onStateChanged(next)
            }
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Aura X08A 语音服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            description = "保持与 Voice_bridge 长连接及语音唤醒"
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Aura Grid 语音中枢运行中")
            .setContentText("正在保持网关连接与音频通道")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }
}
