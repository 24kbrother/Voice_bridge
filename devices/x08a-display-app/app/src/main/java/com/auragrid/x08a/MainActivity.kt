package com.auragrid.x08a

import android.Manifest
import android.app.ActivityManager
import android.app.Dialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), AuraVoiceService.StateListener, SensorEventListener {

    companion object {
        private const val TAG = "AuraX08A"
        private const val SETTINGS_FONT_SCALE = 1.5f
        private const val CHARACTER_KEY = "character"
        private const val REQ_AUDIO = 1001
        private const val SIDE_MENU_TIMEOUT_MS = 5000L
        private const val DIALOG_CARD_IDLE_TIMEOUT_MS = 6000L
    }

    private lateinit var activeLayer: FrameLayout
    private lateinit var edgeGlow: WindowEdgeGlowView
    private lateinit var standbyOverlay: FrameLayout
    private lateinit var standbyClockBox: LinearLayout
    private lateinit var tvStandbyClock: TextView
    private lateinit var tvStandbyDate: TextView
    private lateinit var tvStandbyHint: TextView

    private val appearancePrefs by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    private lateinit var faceView: RobotFaceView
    private lateinit var tvClock: TextView
    private lateinit var tvDate: TextView
    private lateinit var debugPanel: LinearLayout
    private lateinit var tvSourceTag: TextView
    private lateinit var tvMicLevel: TextView
    private lateinit var rmsBar: ProgressBar
    private lateinit var tvConnStatus: TextView
    private lateinit var tvDebugMeta: TextView
    private lateinit var tvOfflineBadge: TextView

    private lateinit var subCard: LinearLayout
    private lateinit var tvUserText: TextView
    private lateinit var tvBotText: TextView
    private lateinit var sideMenu: LinearLayout
    private lateinit var btnTalk: Button

    private var voiceService: AuraVoiceService? = null
    private var serviceBound = false
    private var currentState = AuraVoiceService.UiState()

    private var sensorManager: SensorManager? = null
    private var lightSensor: Sensor? = null
    @Volatile
    private var lastLux: Float = -1f
    private var isStandby = false
    private var burnInStep = 0
    private var lastFastStandbySeq = 0
    private var lastWakePulseSeq = 0
    private var sideMenuVisible = false
    private var dialogCardVisible = false
    private var lastBotTextSeen = ""
    private var cachedVolPct = 70
    private var lastVolReadMs = 0L
    private var lastAppliedBrightness = -1
    private var lastSideMenuToggleMs = 0L

    private val bgTalkIdle by lazy { pillBg("#059669") }
    private val bgTalkListening by lazy { pillBg("#0284C7") }
    private val bgConnOk by lazy { pillBg("#065F46") }
    private val bgConnErr by lazy { pillBg("#7F1D1D") }
    private val bgConnPending by lazy { pillBg("#1E3A5F") }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("MM月dd日 EEEE", Locale.CHINA)

    private val clockTicker = object : Runnable {
        override fun run() {
            val now = Date()
            val timeStr = clockFmt.format(now)
            val dateStr = dateFmt.format(now)
            tvClock.text = timeStr
            tvDate.text = dateStr
            tvStandbyClock.text = timeStr
            tvStandbyDate.text = dateStr
            if (isStandby) {
                shiftStandbyBurnIn()
            }
            uiHandler.postDelayed(this, 60_000L - (System.currentTimeMillis() % 60_000L) + 50L)
        }
    }

    private val standbyRunnable = Runnable {
        enterStandbyIfEligible()
    }
    private val hideSideMenuRunnable = Runnable {
        hideSideMenu()
    }
    private val hideDialogRunnable = Runnable {
        hideDialogCard()
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as? AuraVoiceService.LocalBinder)?.getService() ?: return
            voiceService = svc
            serviceBound = true
            svc.setUiForeground(true)
            svc.setUiWakeCallback { reason ->
                Log.d(TAG, "Wake triggered by service: $reason")
                exitStandby(resetTimer = true)
            }
            svc.setMcpBrightnessCallback { percent ->
                if (!isStandby) {
                    applyWindowBrightness(percent)
                }
            }
            svc.addListener(this@MainActivity)
            faceView.levelProvider = { floatArrayOf(svc.latestMicLevel, svc.latestPlaybackLevel) }
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) {
                svc.ensureMicStarted()
            }
            applyEffectiveBrightness()
            resetIdleTimer()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            faceView.levelProvider = null
            voiceService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveMode()

        buildUi()

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

        val svcIntent = Intent(this, AuraVoiceService::class.java)
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, serviceConn, Context.BIND_AUTO_CREATE)

        requestAudioPermissionIfNeeded()
        uiHandler.post(clockTicker)
        resetIdleTimer()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        exitStandby(resetTimer = true)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveMode()
        voiceService?.setUiForeground(true)
        edgeGlow.setForegroundActive(true)
        if (!isStandby) {
            faceView.setAnimating(true)
        }
        applyEffectiveBrightness()
        resetIdleTimer()
    }

    override fun onPause() {
        edgeGlow.setForegroundActive(false)
        faceView.setAnimating(false)
        voiceService?.setUiForeground(false)
        sensorManager?.unregisterListener(this)
        uiHandler.removeCallbacks(standbyRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        if (::faceView.isInitialized) {
            faceView.levelProvider = null
        }
        voiceService?.let { svc ->
            svc.setUiWakeCallback(null)
            svc.setMcpBrightnessCallback(null)
            svc.removeListener(this)
        }
        if (serviceBound) {
            unbindService(serviceConn)
            serviceBound = false
        }
        super.onDestroy()
    }

    @Deprecated("Dedicated HOME launcher ignores Back")
    override fun onBackPressed() {
        // Dedicated Aura terminal ignores hardware/system Back
    }

    private fun requestAudioPermissionIfNeeded() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            voiceService?.ensureMicStarted()
        }
    }

    private fun buildUi() {
        val rootContainer = FrameLayout(this)

        activeLayer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#080B10"))
        }

        edgeGlow = WindowEdgeGlowView(this).apply {
            playbackLevel = { voiceService?.latestPlaybackLevel ?: 0f }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        activeLayer.addView(edgeGlow, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Layer 0: Full-Screen Robot Face Canvas
        faceView = RobotFaceView(this).apply {
            val savedCharacter = appearancePrefs.getString(CHARACTER_KEY, null)
            character = RobotFaceView.Character.entries.firstOrNull { it.name == savedCharacter }
                ?: RobotFaceView.Character.ROBOT
            setOnClickListener {
                val now = SystemClock.uptimeMillis()
                if (now - lastSideMenuToggleMs < 250L) return@setOnClickListener
                lastSideMenuToggleMs = now
                if (sideMenuVisible) {
                    hideSideMenu()
                } else {
                    showSideMenu()
                }
            }
        }
        activeLayer.addView(faceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Layer 1: Minimal Top-Left Clock & Date
        val clockBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        tvClock = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            paint.isFakeBoldText = true
            text = "--:--"
        }
        tvDate = TextView(this).apply {
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        clockBox.addView(tvClock)
        clockBox.addView(tvDate)
        activeLayer.addView(clockBox, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        ).apply {
            marginStart = dp(28)
            topMargin = dp(20)
        })

        // Layer 2: Top-Right Debug Overlay (Hidden unless enabled in Settings) + Offline Fallback Pill
        debugPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC0F172A"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            setPadding(dp(14), dp(9), dp(14), dp(9))
            visibility = View.GONE
        }
        val debugRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvSourceTag = TextView(this).apply {
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            text = "VOICE_REC"
            background = pillBg("#0B1220")
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                val modes = AudioEngine.SourceMode.values()
                val next = modes[(currentState.sourceMode.ordinal + 1) % modes.size]
                voiceService?.setSourceMode(next)
                Toast.makeText(this@MainActivity, "已切换声源: ${next.label}", Toast.LENGTH_SHORT).show()
            }
        }
        tvMicLevel = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            text = "RMS 0"
            setPadding(0, 0, dp(8), 0)
        }
        rmsBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        tvConnStatus = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            text = "连接中..."
            background = pillBg("#1E293B")
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                voiceService?.reconnectNow()
                Toast.makeText(this@MainActivity, "正在重新连接网关...", Toast.LENGTH_SHORT).show()
            }
        }
        debugRow1.addView(tvSourceTag, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) })
        debugRow1.addView(tvMicLevel)
        debugRow1.addView(rmsBar, LinearLayout.LayoutParams(dp(84), dp(8)).apply { marginEnd = dp(10) })
        debugRow1.addView(tvConnStatus)

        tvDebugMeta = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            text = "IDLE · AEC 初始化中"
            setPadding(0, dp(5), 0, 0)
        }
        debugPanel.addView(debugRow1)
        debugPanel.addView(tvDebugMeta)
        activeLayer.addView(debugPanel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            marginEnd = dp(24)
            topMargin = dp(18)
        })

        tvOfflineBadge = TextView(this).apply {
            setTextColor(Color.parseColor("#FEE2E2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            text = "网关离线 · 点此重连"
            background = pillBg("#B91C1C")
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
            setOnClickListener {
                voiceService?.reconnectNow()
                Toast.makeText(this@MainActivity, "正在重新连接网关...", Toast.LENGTH_SHORT).show()
            }
        }
        activeLayer.addView(tvOfflineBadge, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply {
            marginEnd = dp(24)
            topMargin = dp(20)
        })

        // Layer 3: Larger Floating Dialog Subtitle Card (auto-shows during dialog, fades after idle)
        subCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D9111827"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            setPadding(dp(22), dp(14), dp(22), dp(16))
            visibility = View.GONE
            alpha = 0f
            translationY = dp(16).toFloat()
        }
        tvUserText = TextView(this).apply {
            setTextColor(Color.parseColor("#6EE7B7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            text = ""
        }
        tvBotText = TextView(this).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(6), 0, 0)
            text = ""
        }
        subCard.addView(tvUserText)
        subCard.addView(tvBotText)
        val subCardWidth = (resources.displayMetrics.widthPixels * 0.80f).toInt()
        activeLayer.addView(subCard, FrameLayout.LayoutParams(
            subCardWidth,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = dp(22)
        })

        // Layer 4: Right-Side Touch-Activated Auto-Hide Control Dock
        sideMenu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60F172A"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            setPadding(dp(10), dp(12), dp(10), dp(12))
            visibility = View.GONE
            alpha = 0f
            translationX = dp(160).toFloat()
        }

        btnTalk = makeBtn("唤醒对话", "#059669") {
            voiceService?.toggleTalk()
            showSideMenu()
        }
        val btnAbort = makeBtn("打断", "#B91C1C") {
            voiceService?.abortNow()
            hideSideMenu()
        }
        val btnStandby = makeBtn("暗夜待机", "#1E293B") {
            hideSideMenu(immediate = true)
            enterStandby(force = true)
        }
        val btnSettings = makeBtn("系统设置", "#1E293B") {
            hideSideMenu(immediate = true)
            showSettingsDialog()
        }

        sideMenu.addView(btnTalk, sideBtnLp())
        sideMenu.addView(btnAbort, sideBtnLp())
        sideMenu.addView(btnStandby, sideBtnLp())
        sideMenu.addView(btnSettings, sideBtnLp())
        activeLayer.addView(sideMenu, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL
        ).apply {
            marginEnd = dp(18)
        })

        // Standby Dark Clock Overlay
        standbyOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener {
                exitStandby(resetTimer = true)
            }
        }
        standbyClockBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        tvStandbyClock = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 112f)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            text = "--:--"
        }
        tvStandbyDate = TextView(this).apply {
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        tvStandbyHint = TextView(this).apply {
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            text = "说「${KwsEngine.DEFAULT_WAKE_WORD}」或轻触屏幕唤醒"
            setPadding(0, dp(28), 0, 0)
        }
        standbyClockBox.addView(tvStandbyClock)
        standbyClockBox.addView(tvStandbyDate)
        standbyClockBox.addView(tvStandbyHint)

        standbyOverlay.addView(
            standbyClockBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        rootContainer.addView(activeLayer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        rootContainer.addView(standbyOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(rootContainer)
        window.setBackgroundDrawable(null)
    }

    override fun onStateChanged(state: AuraVoiceService.UiState) {
        val prevFaceState = currentState.faceState
        val prevIsListening = currentState.isListening
        val wasActive = prevFaceState != RobotFaceView.State.IDLE && prevFaceState != RobotFaceView.State.ERROR || prevIsListening
        currentState = state
        faceView.faceState = state.faceState
        faceView.emotion = state.emotion
        faceView.inFollowUp = state.inFollowUp
        val justWoke = state.wakePulseSeq != lastWakePulseSeq
        edgeGlow.updateConversation(state, justWoke)
        if (justWoke) {
            lastWakePulseSeq = state.wakePulseSeq
            faceView.triggerWakePulse()
        }

        val wakeHint = state.wakeWords.firstOrNull() ?: KwsEngine.DEFAULT_WAKE_WORD
        tvStandbyHint.setTextIfChanged("说「$wakeHint」或轻触屏幕唤醒")

        // Top-right Debug Overlay visibility & telemetry
        if (state.showDebugInfo) {
            if (debugPanel.visibility != View.VISIBLE) debugPanel.visibility = View.VISIBLE
            rmsBar.progress = (state.rmsNorm * 100).toInt()
            tvMicLevel.setTextIfChanged("RMS ${state.rmsRaw}")
            tvSourceTag.setTextIfChanged(state.sourceMode.label)
            tvConnStatus.setTextIfChanged(state.connDetail)
            val connBg = when {
                state.connected -> bgConnOk
                state.connError -> bgConnErr
                else -> bgConnPending
            }
            if (tvConnStatus.background !== connBg) tvConnStatus.background = connBg
            val vadText = if (state.vadReady) "VAD就绪" else "VAD加载中"
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastVolReadMs >= 2000L) {
                lastVolReadMs = nowMs
                cachedVolPct = voiceService?.readCurrentSpeakerVolumePercent() ?: cachedVolPct
            }
            val luxPart = if (lastLux >= 0f) String.format(Locale.US, "%.0flux", lastLux) else "--lux"
            tvDebugMeta.setTextIfChanged("${state.faceState.name} · ${state.aecStatus} · $vadText · KWS:$wakeHint · VOL $cachedVolPct% · $luxPart")
        } else {
            if (debugPanel.visibility != View.GONE) debugPanel.visibility = View.GONE
        }

        val offlineVis = if (!state.showDebugInfo && !state.connected && state.connError) {
            tvOfflineBadge.setTextIfChanged("${state.connDetail} · 点此重连")
            View.VISIBLE
        } else {
            View.GONE
        }
        if (tvOfflineBadge.visibility != offlineVis) tvOfflineBadge.visibility = offlineVis

        tvUserText.setTextIfChanged(state.userText)
        tvBotText.setTextIfChanged(state.botText)

        val isActive = (state.faceState != RobotFaceView.State.IDLE && state.faceState != RobotFaceView.State.ERROR) || state.isListening
        if (isActive) {
            uiHandler.removeCallbacks(hideDialogRunnable)
            showDialogCard()
        } else {
            val botChangedNotice = state.botText != lastBotTextSeen && lastBotTextSeen.isNotEmpty() && !isRoutineStatus(state.botText)
            if (wasActive || botChangedNotice) {
                showDialogCard()
                uiHandler.removeCallbacks(hideDialogRunnable)
                uiHandler.postDelayed(hideDialogRunnable, DIALOG_CARD_IDLE_TIMEOUT_MS)
            }
        }
        lastBotTextSeen = state.botText

        if (state.isListening) {
            btnTalk.setTextIfChanged(if (state.inFollowUp) "续听中(停止)" else "倾听中(停止)")
            if (btnTalk.background !== bgTalkListening) btnTalk.background = bgTalkListening
            uiHandler.removeCallbacks(standbyRunnable)
            if (isStandby) {
                exitStandby(resetTimer = false)
            }
        } else {
            btnTalk.setTextIfChanged("唤醒对话")
            if (btnTalk.background !== bgTalkIdle) btnTalk.background = bgTalkIdle
        }

        val fastHintTriggered = state.fastStandbyHintSeq != lastFastStandbySeq
        if (fastHintTriggered) {
            lastFastStandbySeq = state.fastStandbyHintSeq
        }

        if (state.faceState != RobotFaceView.State.IDLE || state.isListening) {
            uiHandler.removeCallbacks(standbyRunnable)
            if (isStandby && (state.faceState == RobotFaceView.State.LISTENING || state.faceState == RobotFaceView.State.SPEAKING)) {
                exitStandby(resetTimer = false)
            }
        } else if (!isStandby) {
            if (fastHintTriggered && state.standbyTimeoutSec > 0) {
                val fastSec = minOf(15, state.standbyTimeoutSec)
                uiHandler.removeCallbacks(standbyRunnable)
                uiHandler.postDelayed(standbyRunnable, fastSec * 1000L)
            } else if (prevFaceState != RobotFaceView.State.IDLE || prevIsListening) {
                // Only restart standby countdown when returning from active speech/listening to IDLE,
                // never on every 60ms RMS refresh.
                resetIdleTimer()
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.action == MotionEvent.ACTION_DOWN) {
            if (isStandby) {
                exitStandby(resetTimer = true)
                return true
            }
            if (sideMenuVisible) {
                uiHandler.removeCallbacks(hideSideMenuRunnable)
                uiHandler.postDelayed(hideSideMenuRunnable, SIDE_MENU_TIMEOUT_MS)
            }
            resetIdleTimer()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isRoutineStatus(text: String): Boolean {
        val t = text.trim()
        return t.isEmpty() ||
            t.startsWith("准备就绪") ||
            t.startsWith("网关就绪") ||
            t.startsWith("Mic就绪") ||
            t.startsWith("离线唤醒已就绪")
    }

    private fun showSideMenu() {
        uiHandler.removeCallbacks(hideSideMenuRunnable)
        sideMenu.animate().cancel()
        if (!sideMenuVisible) {
            sideMenuVisible = true
            if (sideMenu.visibility != View.VISIBLE) {
                sideMenu.alpha = 0f
                sideMenu.translationX = dp(160).toFloat()
                sideMenu.visibility = View.VISIBLE
            }
            sideMenu.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction(null)
                .start()
        }
        uiHandler.postDelayed(hideSideMenuRunnable, SIDE_MENU_TIMEOUT_MS)
    }

    private fun hideSideMenu(immediate: Boolean = false) {
        uiHandler.removeCallbacks(hideSideMenuRunnable)
        if (!sideMenuVisible && sideMenu.visibility != View.VISIBLE) return
        sideMenu.animate().cancel()
        sideMenuVisible = false
        val offX = dp(160).toFloat()
        if (immediate) {
            sideMenu.alpha = 0f
            sideMenu.translationX = offX
            sideMenu.visibility = View.GONE
            return
        }
        if (sideMenu.visibility == View.VISIBLE) {
            sideMenu.animate()
                .alpha(0f)
                .translationX(offX)
                .setDuration(200L)
                .withEndAction {
                    if (!sideMenuVisible) {
                        sideMenu.alpha = 0f
                        sideMenu.translationX = offX
                        sideMenu.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    private fun showDialogCard() {
        if (isStandby) return
        subCard.animate().cancel()
        if (!dialogCardVisible) {
            dialogCardVisible = true
            subCard.visibility = View.VISIBLE
            subCard.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(240L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction(null)
                .start()
        }
    }

    private fun hideDialogCard(immediate: Boolean = false) {
        uiHandler.removeCallbacks(hideDialogRunnable)
        subCard.animate().cancel()
        dialogCardVisible = false
        val offY = dp(16).toFloat()
        if (immediate) {
            subCard.alpha = 0f
            subCard.translationY = offY
            subCard.visibility = View.GONE
            return
        }
        if (subCard.visibility == View.VISIBLE) {
            subCard.animate()
                .alpha(0f)
                .translationY(offY)
                .setDuration(420L)
                .withEndAction {
                    if (!dialogCardVisible) {
                        subCard.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    private fun resetIdleTimer() {
        uiHandler.removeCallbacks(standbyRunnable)
        val timeoutSec = currentState.standbyTimeoutSec
        if (timeoutSec > 0 && !isStandby) {
            uiHandler.postDelayed(standbyRunnable, timeoutSec * 1000L)
        }
    }

    private fun enterStandbyIfEligible() {
        if (currentState.standbyTimeoutSec <= 0) return
        if (currentState.faceState == RobotFaceView.State.IDLE && !currentState.isListening) {
            enterStandby(force = false)
        } else {
            resetIdleTimer()
        }
    }

    private fun enterStandby(force: Boolean) {
        if (isStandby) return
        if (!force && (currentState.faceState != RobotFaceView.State.IDLE || currentState.isListening)) return
        isStandby = true
        Log.i(TAG, "Entering standby dark clock (force=$force)")
        uiHandler.removeCallbacks(standbyRunnable)
        hideSideMenu(immediate = true)
        hideDialogCard(immediate = true)
        voiceService?.onStandbyStateChanged(true)
        standbyOverlay.visibility = View.VISIBLE
        activeLayer.visibility = View.GONE
        faceView.setAnimating(false)
        if (currentState.autoLightSensor) {
            lightSensor?.let {
                sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
        shiftStandbyBurnIn()
        applyEffectiveBrightness()
    }

    private fun exitStandby(resetTimer: Boolean) {
        if (isStandby) {
            isStandby = false
            Log.i(TAG, "Exiting standby")
            sensorManager?.unregisterListener(this)
            standbyOverlay.visibility = View.GONE
            activeLayer.visibility = View.VISIBLE
            faceView.setAnimating(true)
            voiceService?.onStandbyStateChanged(false)
            applyEffectiveBrightness()
        }
        if (resetTimer) {
            resetIdleTimer()
        }
    }

    private fun shiftStandbyBurnIn() {
        burnInStep = (burnInStep + 1) % 6
        val dx = when (burnInStep) {
            1 -> dp(10).toFloat()
            2 -> dp(-10).toFloat()
            3 -> dp(6).toFloat()
            4 -> dp(-6).toFloat()
            else -> 0f
        }
        val dy = when (burnInStep) {
            1 -> dp(-6).toFloat()
            2 -> dp(6).toFloat()
            3 -> dp(8).toFloat()
            4 -> dp(-8).toFloat()
            else -> 0f
        }
        standbyClockBox.translationX = dx
        standbyClockBox.translationY = dy
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_LIGHT) return
        val lux = event.values.firstOrNull() ?: return
        lastLux = lux
        if (isStandby && currentState.autoLightSensor) {
            applyEffectiveBrightness()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Not needed
    }

    private fun applyEffectiveBrightness() {
        val percent = if (isStandby) {
            if (currentState.autoLightSensor && lastLux >= 0f) {
                when {
                    lastLux < 5f -> 4
                    lastLux < 30f -> currentState.standbyBrightness
                    else -> 18
                }
            } else {
                currentState.standbyBrightness
            }
        } else {
            currentState.normalBrightness
        }
        applyWindowBrightness(percent)
    }

    private fun applyWindowBrightness(percent: Int) {
        if (percent == lastAppliedBrightness) return
        lastAppliedBrightness = percent
        val lp = window.attributes
        lp.screenBrightness = (percent / 100f).coerceIn(0.02f, 1.0f)
        window.attributes = lp
    }

    private fun showSettingsDialog() {
        val state = voiceService?.getCurrentState() ?: currentState
        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val rootDialog = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#151618"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#2A2D31"))
            }
        }

        // Top Header Bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1D1F22"))
            setPadding(dp(24), dp(8), dp(16), dp(8))
        }
        val tvTitle = TextView(this).apply {
            text = "Aura Voice Agent"
            setSettingsTextSize(18f)
            setTextColor(Color.parseColor("#EFF0F1"))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        val btnClose = TextView(this).apply {
            text = "✕"
            setSettingsTextSize(18f)
            setTextColor(Color.parseColor("#BEC3C9"))
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(48)
            contentDescription = "关闭系统设置"
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setOnClickListener { dlg.dismiss() }
        }
        header.addView(tvTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(btnClose)
        rootDialog.addView(header)

        // Scrollable Cards Container
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#151618"))
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }

        container.addView(buildCharacterCard(), cardLp())

        // 1. Device Telemetry Card
        val cardTelemetry = cardBox()
        val curVol = voiceService?.readCurrentSpeakerVolumePercent() ?: 70
        val periodName = if (voiceService?.isNightPeriod() == true) "夜间时段" else "白天时段"
        val luxText = if (lastLux >= 0f) String.format(Locale.US, "%.1f lux", lastLux) else "N/A"
        cardTelemetry.addView(sectionLabel("设备运行状态"))
        cardTelemetry.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(settingsReading("当前音量 · $periodName", "$curVol%"), readingLp(1.2f))
            addView(settingsReading("可用内存", "${readAvailMemMb()} MB"), readingLp(1f))
            addView(settingsReading("环境光", luxText), readingLp(1f))
            addView(settingsReading("局域网 IP", readLanIp()), readingLp(1.2f))
            addView(settingsReading("设备标识", state.deviceId), readingLp(1.6f))
        })
        container.addView(cardTelemetry, cardLp())

        // 2. Time-Scheduled Volume Control Card
        val cardVolume = cardBox()
        cardVolume.addView(sectionLabel("分时音量"))
        val swVolSched = styleSwitch(Switch(this).apply {
            text = "启用分时音量"
            isChecked = state.volumeScheduleEnabled
        })
        cardVolume.addView(swVolSched)

        val hourLabels = Array(24) { h -> String.format(Locale.US, "%02d:00", h) }
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val tvDayLbl = TextView(this).apply {
            text = "白天开始"
            setSettingsTextSize(14f)
            setTextColor(Color.parseColor("#EFF0F1"))
            setPadding(0, 0, dp(8), 0)
        }
        val spDayStart = Spinner(this).apply {
            adapter = darkSpinnerAdapter(hourLabels)
            background = inputBg()
            setSelection(state.dayStartHour.coerceIn(0, 23))
        }
        val tvNightLbl = TextView(this).apply {
            text = "夜间开始"
            setSettingsTextSize(14f)
            setTextColor(Color.parseColor("#EFF0F1"))
            setPadding(dp(20), 0, dp(8), 0)
        }
        val spNightStart = Spinner(this).apply {
            adapter = darkSpinnerAdapter(hourLabels)
            background = inputBg()
            setSelection(state.nightStartHour.coerceIn(0, 23))
        }
        timeRow.addView(tvDayLbl)
        timeRow.addView(spDayStart, LinearLayout.LayoutParams(dp(112), LinearLayout.LayoutParams.WRAP_CONTENT))
        timeRow.addView(tvNightLbl)
        timeRow.addView(spNightStart, LinearLayout.LayoutParams(dp(112), LinearLayout.LayoutParams.WRAP_CONTENT))
        cardVolume.addView(timeRow)

        var selectedDayVol = state.dayVolumePercent.coerceIn(10, 100)
        val tvDayVol = itemLabel("白天正常音量: $selectedDayVol%")
        val sbDayVol = styleSeekBar(SeekBar(this).apply {
            max = 90 // 10..100
            progress = selectedDayVol - 10
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    selectedDayVol = p + 10
                    tvDayVol.text = "白天正常音量: $selectedDayVol%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        cardVolume.addView(tvDayVol)
        cardVolume.addView(sbDayVol)

        var selectedNightVol = state.nightVolumePercent.coerceIn(5, 80)
        val tvNightVol = itemLabel("夜间护眠音量: $selectedNightVol%")
        val sbNightVol = styleSeekBar(SeekBar(this).apply {
            max = 75 // 5..80
            progress = selectedNightVol - 5
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    selectedNightVol = p + 5
                    tvNightVol.text = "夜间护眠音量: $selectedNightVol%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        cardVolume.addView(tvNightVol)
        cardVolume.addView(sbNightVol)
        cardVolume.addView(helperNote("待机唤醒时恢复当前时段的预设音量"))
        container.addView(cardVolume, cardLp())

        // 3. Offline KWS & Dialog Card
        val cardKws = cardBox()
        val kwsReadyLabel = if (state.kwsReady) "已就绪" else "加载中"
        val wakeText = if (state.wakeWords.isNotEmpty()) state.wakeWords.joinToString("、") else KwsEngine.DEFAULT_WAKE_WORD
        cardKws.addView(sectionLabel("唤醒与对话"))
        cardKws.addView(TextView(this).apply {
            setSettingsTextSize(13f)
            setTextColor(Color.parseColor("#BEC3C9"))
            text = "本地唤醒 $kwsReadyLabel · 唤醒词 $wakeText\n可在 Voice_bridge 或 AG 网页更新词表"
            setPadding(0, 0, 0, dp(6))
        })

        val swKws = styleSwitch(Switch(this).apply {
            text = "启用离线唤醒"
            isChecked = state.kwsEnabled
        })
        cardKws.addView(swKws)

        val swKwsPowerSave = styleSwitch(Switch(this).apply {
            text = "静音省电（可能降低远场唤醒率）"
            isChecked = state.kwsPowerSave
        })
        cardKws.addView(swKwsPowerSave)

        val swContinuous = styleSwitch(Switch(this).apply {
            text = "连续对话（回复后自动续听）"
            isChecked = state.continuousDialog
        })
        cardKws.addView(swContinuous)

        cardKws.addView(itemLabel("连续对话等待超时"))
        val followValues = intArrayOf(8, 10, 15)
        val followLabels = arrayOf("8 秒", "10 秒 (推荐)", "15 秒")
        val spFollowTimeout = Spinner(this).apply {
            adapter = darkSpinnerAdapter(followLabels)
            background = inputBg()
            val idx = followValues.indexOf(state.followUpTimeoutSec).let { if (it >= 0) it else 1 }
            setSelection(idx)
        }
        cardKws.addView(spFollowTimeout)

        cardKws.addView(TextView(this).apply {
            setSettingsTextSize(12f)
            setTextColor(Color.parseColor("#BEC3C9"))
            val vadText = if (state.vadReady) "Silero VAD 已就绪" else "VAD 加载中"
            text = "回声消除: ${state.aecStatus} · $vadText"
            setPadding(0, 0, 0, dp(8))
        })

        val swBargeIn = styleSwitch(Switch(this).apply {
            text = "允许打断回复（唤醒词、触屏或语音）"
            isChecked = state.bargeInEnabled
        })
        cardKws.addView(swBargeIn)

        val naturalBargeInVolumeLimit = AuraVoiceService.NATURAL_BARGE_IN_MAX_TTS_VOLUME_PERCENT
        val naturalBargeInVolumeNotice = "开启自然插话打断，限制语音回复最大音量至${naturalBargeInVolumeLimit}%"
        val swNaturalBargeIn = styleSwitch(Switch(this).apply {
            text = "自然插话打断（直接开口即可打断）"
            isChecked = state.naturalBargeIn
        })
        var naturalBargeInConfirmed = false
        swNaturalBargeIn.setOnCheckedChangeListener { button, checked ->
            if (checked && !naturalBargeInConfirmed) {
                button.isChecked = false
                AlertDialog.Builder(this)
                    .setTitle("开启自然插话打断？")
                    .setMessage("$naturalBargeInVolumeNotice，同时将白天正常音量设为${naturalBargeInVolumeLimit}%。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认") { _, _ ->
                        naturalBargeInConfirmed = true
                        button.isChecked = true
                        naturalBargeInConfirmed = false
                        sbDayVol.progress = naturalBargeInVolumeLimit - 10
                    }
                    .show()
            }
        }
        cardKws.addView(swNaturalBargeIn)
        cardKws.addView(TextView(this).apply {
            setSettingsTextSize(13f)
            setTextColor(Color.parseColor("#FCD34D"))
            text = naturalBargeInVolumeNotice
            setPadding(0, dp(4), 0, dp(8))
        })

        cardKws.addView(itemLabel("自然打断灵敏度"))
        val sensLabels = BargeInEngine.Sensitivity.values().map { it.label }.toTypedArray()
        val spBargeSensitivity = Spinner(this).apply {
            adapter = darkSpinnerAdapter(sensLabels)
            background = inputBg()
            setSelection(state.bargeInSensitivity.coerceIn(0, sensLabels.size - 1))
        }
        cardKws.addView(spBargeSensitivity)

        var selectedThreshold = ((Math.round(state.kwsThreshold / 0.05f)) * 0.05f).coerceIn(0.10f, 0.50f)
        val tvThreshold = itemLabel(String.format(Locale.US, "唤醒灵敏度阈值: %.2f（越低越灵敏，越高越防误触）", selectedThreshold))
        val sbThreshold = styleSeekBar(SeekBar(this).apply {
            max = 8 // 0.10 .. 0.50 step 0.05
            progress = Math.round((selectedThreshold - 0.10f) / 0.05f).coerceIn(0, 8)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    selectedThreshold = 0.10f + p * 0.05f
                    tvThreshold.text = String.format(Locale.US, "唤醒灵敏度阈值: %.2f（越低越灵敏，越高越防误触）", selectedThreshold)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        cardKws.addView(tvThreshold)
        cardKws.addView(sbThreshold)
        container.addView(cardKws, cardLp())

        // 4. Display & Standby Card
        val cardDisplay = cardBox()
        cardDisplay.addView(sectionLabel("显示与待机"))
        var selectedNormalBri = state.normalBrightness.coerceIn(10, 100)
        val tvNormalBri = itemLabel("正常显示亮度: $selectedNormalBri%")
        val sbNormalBri = styleSeekBar(SeekBar(this).apply {
            max = 90
            progress = selectedNormalBri - 10
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    selectedNormalBri = p + 10
                    tvNormalBri.text = "正常显示亮度: $selectedNormalBri%"
                    if (fromUser && !isStandby) applyWindowBrightness(selectedNormalBri)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        cardDisplay.addView(tvNormalBri)
        cardDisplay.addView(sbNormalBri)

        var selectedStandbyBri = state.standbyBrightness.coerceIn(2, 30)
        val tvStandbyBri = itemLabel("暗夜待机亮度: $selectedStandbyBri%")
        val sbStandbyBri = styleSeekBar(SeekBar(this).apply {
            max = 28
            progress = selectedStandbyBri - 2
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    selectedStandbyBri = p + 2
                    tvStandbyBri.text = "暗夜待机亮度: $selectedStandbyBri%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        cardDisplay.addView(tvStandbyBri)
        cardDisplay.addView(sbStandbyBri)

        cardDisplay.addView(itemLabel("自动进入暗夜待机超时"))
        val timeoutValues = intArrayOf(30, 60, 180, 0)
        val timeoutLabels = arrayOf("30 秒", "60 秒 (推荐)", "180 秒", "关闭自动待机")
        val spTimeout = Spinner(this).apply {
            adapter = darkSpinnerAdapter(timeoutLabels)
            background = inputBg()
            val idx = timeoutValues.indexOf(state.standbyTimeoutSec).let { if (it >= 0) it else 1 }
            setSelection(idx)
        }
        cardDisplay.addView(spTimeout)

        val swAls = styleSwitch(Switch(this).apply {
            text = "按环境光调整待机亮度"
            isChecked = state.autoLightSensor
        })
        cardDisplay.addView(swAls)

        val swDebugInfo = styleSwitch(Switch(this).apply {
            text = "显示调试信息（声源、RMS、网关和引擎）"
            isChecked = state.showDebugInfo
        })
        cardDisplay.addView(swDebugInfo)
        container.addView(cardDisplay, cardLp())

        // 5. Gateway & Tools Card
        val cardGateway = cardBox()
        cardGateway.addView(sectionLabel("网关与音频工具"))
        cardGateway.addView(itemLabel("Voice_bridge WebSocket 地址"))
        val etUrl = EditText(this).apply {
            setText(state.wsUrl)
            setSingleLine(true)
            setTextColor(Color.parseColor("#EFF0F1"))
            setHintTextColor(Color.parseColor("#A1A8AF"))
            setSettingsTextSize(14f)
            background = inputBg()
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        cardGateway.addView(etUrl)

        val toolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(8))
        }
        val modes = AudioEngine.SourceMode.values()
        var currentModeIdx = modes.indexOf(state.sourceMode).coerceAtLeast(0)
        val btnMode = makeSettingsButton("声源: ${modes[currentModeIdx].label}", "#2A2D31") {}
        btnMode.setOnClickListener {
            currentModeIdx = (currentModeIdx + 1) % modes.size
            val next = modes[currentModeIdx]
            btnMode.text = "声源: ${next.label}"
            voiceService?.setSourceMode(next)
        }
        val btnTone = makeSettingsButton("测音", "#2A2D31") {
            voiceService?.playTestTone()
        }
        val btnXiaoAi = makeSettingsButton(if (state.xiaoAiStopped) "小爱已停(麦自由)" else "释放麦(停小爱)", "#2A2D31") {
            voiceService?.toggleXiaoAi()
        }
        toolsRow.addView(btnMode, btnLp())
        toolsRow.addView(btnTone, btnLp())
        toolsRow.addView(btnXiaoAi, btnLp())
        cardGateway.addView(toolsRow)

        val btnWifi = makeSettingsButton("打开 Wi-Fi / 原厂网络设置", "#2A2D31") {
            openWifiSettings()
        }
        cardGateway.addView(btnWifi, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(4)
        })
        container.addView(cardGateway, cardLp())

        val cardAbout = cardBox()
        cardAbout.addView(sectionLabel("关于"))
        cardAbout.addView(settingsReading("已适配机型", "小米小爱触屏音箱 Pro 8（X08A）"))
        container.addView(cardAbout)

        scroll.addView(container)
        rootDialog.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        // Sticky Bottom Bar
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1D1F22"))
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        val btnCancel = makeSettingsButton("取消", "#2A2D31") {
            applyEffectiveBrightness()
            dlg.dismiss()
        }
        val btnSave = makeSettingsButton("保存并应用", "#EFF0F1") {
            val newTimeout = timeoutValues[spTimeout.selectedItemPosition]
            voiceService?.updateDisplayPrefs(
                normalBrightness = selectedNormalBri,
                standbyBrightness = selectedStandbyBri,
                standbyTimeoutSec = newTimeout,
                autoLightSensor = swAls.isChecked,
                showDebugInfo = swDebugInfo.isChecked
            )
            voiceService?.updateVolumeSchedulePrefs(
                enabled = swVolSched.isChecked,
                dayStartHour = spDayStart.selectedItemPosition,
                nightStartHour = spNightStart.selectedItemPosition,
                dayVolumePercent = selectedDayVol,
                nightVolumePercent = selectedNightVol
            )
            voiceService?.updateKwsPrefs(
                enabled = swKws.isChecked,
                threshold = selectedThreshold,
                powerSave = swKwsPowerSave.isChecked
            )
            voiceService?.updateDialogPrefs(
                continuousDialog = swContinuous.isChecked,
                followUpTimeoutSec = followValues[spFollowTimeout.selectedItemPosition],
                bargeInEnabled = swBargeIn.isChecked,
                naturalBargeIn = swNaturalBargeIn.isChecked,
                bargeInSensitivity = spBargeSensitivity.selectedItemPosition
            )
            val newUrl = etUrl.text.toString().trim()
            if (newUrl.isNotEmpty() && newUrl != state.wsUrl) {
                voiceService?.updateWsUrl(newUrl)
            }
            applyEffectiveBrightness()
            resetIdleTimer()
            dlg.dismiss()
        }
        footer.addView(btnCancel, btnLp())
        footer.addView(btnSave, btnLp())
        rootDialog.addView(footer)

        dlg.setContentView(rootDialog)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            val dm = resources.displayMetrics
            setLayout((dm.widthPixels * 0.90f).toInt(), (dm.heightPixels * 0.88f).toInt())
        }
        dlg.setOnDismissListener {
            applyImmersiveMode()
            resetIdleTimer()
        }
    }

    private fun buildCharacterCard(): LinearLayout {
        val card = cardBox()
        card.addView(sectionLabel("屏幕角色"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val choices = RobotFaceView.Character.entries.map { character ->
            val label = TextView(this).apply {
                gravity = Gravity.CENTER
                setSettingsTextSize(14f)
                setTextColor(Color.parseColor("#EFF0F1"))
                setPadding(dp(4), 0, dp(4), dp(12))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val choice = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isFocusable = true
                contentDescription = character.label
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_selected), characterCardBackground(selected = true))
                    addState(intArrayOf(), characterCardBackground(selected = false))
                }
                addView(RobotFaceView(this@MainActivity, isPreview = true).apply {
                    this.character = character
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(112)))
                addView(label)
            }
            row.addView(choice, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (character.ordinal > 0) marginStart = dp(8)
            })
            Triple(character, choice, label)
        }

        fun showSelection() {
            for ((character, choice, label) in choices) {
                choice.isSelected = character == faceView.character
                label.text = if (choice.isSelected) "✓ ${character.label}" else character.label
            }
        }

        for ((character, choice) in choices) {
            choice.setOnClickListener {
                if (faceView.character != character) {
                    faceView.character = character
                    appearancePrefs.edit().putString(CHARACTER_KEY, character.name).apply()
                    showSelection()
                }
            }
        }
        showSelection()
        card.addView(row)
        return card
    }

    private fun characterCardBackground(selected: Boolean) = GradientDrawable().apply {
        setColor(Color.parseColor(if (selected) "#282C2D" else "#191B1D"))
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), Color.parseColor(if (selected) "#A9D4C6" else "#34383D"))
    }

    private fun TextView.setSettingsTextSize(baseSp: Float) {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, baseSp * SETTINGS_FONT_SCALE)
    }

    private fun makeSettingsButton(label: String, bgHex: String, onClick: () -> Unit) =
        makeBtn(label, bgHex, onClick).apply {
            setSettingsTextSize(14f)
            minHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextColor(Color.parseColor(if (bgHex == "#EFF0F1") "#151618" else "#EFF0F1"))
            background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(Color.parseColor(if (bgHex == "#EFF0F1") "#26000000" else "#26FFFFFF")),
                GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = dp(8).toFloat()
                },
                null
            )
        }

    private fun settingsReading(label: String, value: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, dp(8), 0)
        addView(TextView(this@MainActivity).apply {
            text = label
            setSettingsTextSize(12f)
            setTextColor(Color.parseColor("#A1A8AF"))
        })
        addView(TextView(this@MainActivity).apply {
            text = value
            setSettingsTextSize(13f)
            setTextColor(Color.parseColor("#EFF0F1"))
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, 0)
        })
    }

    private fun readingLp(weight: Float) =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)

    private fun cardBox() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#1D1F22"))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), Color.parseColor("#2A2D31"))
        }
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    private fun cardLp() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply {
        bottomMargin = dp(12)
    }

    private fun inputBg() = GradientDrawable().apply {
        setColor(Color.parseColor("#191B1D"))
        cornerRadius = dp(8).toFloat()
        setStroke(dp(1), Color.parseColor("#34383D"))
    }

    private fun itemLabel(label: String) = TextView(this).apply {
        text = label
        setSettingsTextSize(14f)
        setTextColor(Color.parseColor("#EFF0F1"))
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun helperNote(textStr: String) = TextView(this).apply {
        text = textStr
        setSettingsTextSize(12f)
        setTextColor(Color.parseColor("#A1A8AF"))
        setPadding(0, dp(4), 0, 0)
    }

    private fun styleSwitch(sw: Switch): Switch = sw.apply {
        setTextColor(Color.parseColor("#EFF0F1"))
        setSettingsTextSize(14f)
        minHeight = dp(48)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(Color.parseColor("#A9D4C6"), Color.parseColor("#A1A8AF")))
        trackTintList = ColorStateList(states, intArrayOf(Color.parseColor("#46685F"), Color.parseColor("#34383D")))
        setPadding(0, dp(8), 0, dp(8))
    }

    @Suppress("DEPRECATION")
    private fun styleSeekBar(sb: SeekBar): SeekBar = sb.apply {
        val accent = Color.parseColor("#A9D4C6")
        progressTintList = ColorStateList.valueOf(accent)
        thumbTintList = ColorStateList.valueOf(Color.parseColor("#EFF0F1"))
        progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#34383D"))
        progressDrawable?.setColorFilter(accent, PorterDuff.Mode.SRC_IN)
        setPadding(dp(4), dp(4), dp(4), dp(8))
    }

    private fun darkSpinnerAdapter(items: Array<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.setTextColor(Color.parseColor("#EFF0F1"))
                tv.setSettingsTextSize(14f)
                tv.minHeight = dp(48)
                tv.setPadding(dp(12), dp(8), dp(12), dp(8))
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.setTextColor(Color.parseColor("#EFF0F1"))
                tv.setBackgroundColor(Color.parseColor("#1D1F22"))
                tv.setSettingsTextSize(14f)
                tv.minHeight = dp(48)
                tv.setPadding(dp(12), dp(8), dp(12), dp(8))
                return tv
            }
        }
    }

    private fun openWifiSettings() {
        try {
            val intent = Intent().apply {
                component = ComponentName(
                    "com.xiaomi.mico.settings",
                    "com.xiaomi.mico.settings.bigscreen.BigSettingActivity"
                )
            }
            startActivity(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to open MicoSettings: ${t.message}")
            Toast.makeText(this, "无法打开网络设置: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun sectionLabel(label: String) = TextView(this).apply {
        text = label
        setSettingsTextSize(15f)
        setTextColor(Color.parseColor("#EFF0F1"))
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setPadding(0, 0, 0, dp(8))
    }

    private fun readAvailMemMb(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem / (1024L * 1024L)
    }

    private fun readLanIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "10.0.0.92"
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: "10.0.0.92"
                    }
                }
            }
        } catch (_: Throwable) {}
        return "10.0.0.92"
    }

    private fun makeBtn(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = pillBg(bgHex)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { onClick() }
        }
    }

    private fun TextView.setTextIfChanged(s: CharSequence) {
        if (text.toString() != s.toString()) text = s
    }

    private fun pillBg(hex: String) = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(12).toFloat()
    }

    private fun btnLp() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply {
        marginStart = dp(8)
    }

    private fun sideBtnLp() = LinearLayout.LayoutParams(
        dp(120),
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply {
        topMargin = dp(5)
        bottomMargin = dp(5)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    @Suppress("DEPRECATION")
    private fun applyImmersiveMode() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }
}
