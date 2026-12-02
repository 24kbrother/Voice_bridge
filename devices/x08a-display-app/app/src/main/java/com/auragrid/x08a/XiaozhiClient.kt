package com.auragrid.x08a

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

class XiaozhiClient(
    private val deviceId: String,
    private val clientId: String,
    private val listener: Listener
) {
    interface Listener {
        fun onConnectionChanged(connected: Boolean, detail: String, isError: Boolean = !connected)
        fun onHelloAck(sessionId: String, serverSampleRate: Int)
        fun onSttText(text: String)
        fun onLlmEmotion(emotion: String, text: String)
        fun onTtsState(state: String, text: String?)
        fun onAudioOut(opusFrame: ByteArray)
        fun onRemoteConversationEnded()
        fun onMcpRequest(payload: JsonObject): JsonObject? = null
    }

    companion object {
        private const val TAG = "AuraX08A"
    }

    private val gson = Gson()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var ws: WebSocket? = null

    @Volatile
    private var otaCall: Call? = null

    @Volatile
    private var currentUrl: String = ""

    @Volatile
    private var sessionId: String = ""

    @Volatile
    private var shouldReconnect = false

    @Volatile
    private var lastCloseNormal = false

    @Volatile
    private var consecutiveFailures = 0

    @Volatile
    private var backoffMs = 1000L

    @Volatile
    var isConnected: Boolean = false
        private set

    private fun deriveOtaUrl(wsUrl: String): String {
        val host = try {
            URI(wsUrl).host?.takeIf { it.isNotBlank() } ?: "10.0.0.7"
        } catch (_: Throwable) {
            "10.0.0.7"
        }
        return "http://$host:18003/xiaozhi/ota/"
    }

    fun connect(url: String) {
        backoffMs = 1000L
        connectInternal(url)
    }

    private fun connectInternal(url: String) {
        currentUrl = url.trim()
        shouldReconnect = true
        mainHandler.removeCallbacksAndMessages(null)
        disconnectSocketOnly()

        val otaUrl = deriveOtaUrl(currentUrl)
        Log.i(TAG, "Fetching OTA token -> $otaUrl device=$deviceId client=$clientId")
        listener.onConnectionChanged(false, "鉴权中...", false)

        val bodyJson = """{"application":{"version":"0.9.8"},"board":{"type":"xiaomi-x08a","name":"Aura-X08A-Display"}}"""
        val otaReq = Request.Builder()
            .url(otaUrl)
            .addHeader("Device-Id", deviceId)
            .addHeader("Client-Id", clientId)
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val call = httpClient.newCall(otaReq)
        otaCall = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (call.isCanceled() || !shouldReconnect) return
                Log.w(TAG, "OTA failed: ${e.message}; fallback direct WS")
                openWebSocket(currentUrl, "")
            }

            override fun onResponse(call: Call, response: Response) {
                if (call.isCanceled() || !shouldReconnect) {
                    response.close()
                    return
                }
                response.use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "OTA failed: code=${resp.code}; fallback direct WS")
                        openWebSocket(currentUrl, "")
                        return
                    }
                    try {
                        val obj = gson.fromJson(rawBody, JsonObject::class.java)
                        val wsObj = obj?.getAsJsonObject("websocket")
                        val resolvedWsUrl = wsObj?.get("url")?.asString?.takeIf { it.isNotBlank() } ?: currentUrl
                        val token = wsObj?.get("token")?.asString ?: ""
                        Log.i(TAG, "OTA OK wsUrl=$resolvedWsUrl tokenLen=${token.length}")
                        openWebSocket(resolvedWsUrl, token)
                    } catch (t: Throwable) {
                        Log.w(TAG, "OTA failed: parse ${t.message}; fallback direct WS")
                        openWebSocket(currentUrl, "")
                    }
                }
            }
        })
    }

    private fun openWebSocket(wsUrl: String, token: String) {
        if (!shouldReconnect) return
        Log.i(TAG, "Connecting WS -> $wsUrl device=$deviceId client=$clientId")
        listener.onConnectionChanged(false, "连接中...", false)

        val reqBuilder = Request.Builder()
            .url(wsUrl)
            .addHeader("Device-Id", deviceId)
            .addHeader("Client-Id", clientId)
            .addHeader("Protocol-Version", "1")
        if (token.isNotBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer $token")
        }

        ws = httpClient.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                isConnected = true
                lastCloseNormal = false
                Log.i(TAG, "WebSocket opened: ${response.code}")
                listener.onConnectionChanged(true, "已连待握手", false)
                sendHello(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                handleTextMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== ws) return
                listener.onAudioOut(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                isConnected = false
                lastCloseNormal = (code == 1000)
                Log.i(TAG, "WebSocket closing: code=$code reason=$reason")
                try {
                    // Complete RFC 6455 close handshake immediately so OkHttp doesn't stall waiting for ping timeout
                    webSocket.close(1000, null)
                } catch (_: Throwable) {}
                if (code == 1000) {
                    listener.onConnectionChanged(false, "自动保活重连...", false)
                } else {
                    listener.onConnectionChanged(false, "断开($code)", true)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== ws) return
                isConnected = false
                val delayMs = if (code == 1000 || lastCloseNormal) {
                    1000L
                } else {
                    val d = backoffMs
                    backoffMs = (backoffMs * 2L).coerceAtMost(60_000L)
                    d
                }
                Log.i(TAG, "WebSocket closed: code=$code delay=${delayMs}ms")
                scheduleReconnect(delayMs)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                isConnected = false
                consecutiveFailures++
                val isErr = consecutiveFailures >= 2 || !lastCloseNormal
                Log.e(TAG, "WebSocket failure (#$consecutiveFailures): ${t.message} code=${response?.code}")
                val detail = if (isErr) "离线: ${t.message ?: "连接失败"}" else "自动保活重连..."
                listener.onConnectionChanged(false, detail, isErr)
                val delayMs = backoffMs
                backoffMs = (backoffMs * 2L).coerceAtMost(60_000L)
                scheduleReconnect(delayMs)
            }
        })
    }

    private fun scheduleReconnect(delayMs: Long = 3500L) {
        if (!shouldReconnect || currentUrl.isEmpty()) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            if (shouldReconnect && !isConnected) {
                connectInternal(currentUrl)
            }
        }, delayMs)
    }

    private fun sendHello(socket: WebSocket) {
        val hello = JsonObject().apply {
            addProperty("type", "hello")
            addProperty("version", 1)
            addProperty("transport", "websocket")
            add("features", JsonObject().apply {
                addProperty("mcp", true)
                addProperty("end_conversation", true)
            })
            add("audio_params", JsonObject().apply {
                addProperty("format", "opus")
                addProperty("sample_rate", AudioEngine.MIC_SAMPLE_RATE)
                addProperty("channels", 1)
                addProperty("frame_duration", AudioEngine.FRAME_DURATION_MS)
            })
        }
        socket.send(gson.toJson(hello))
    }

    fun sendListenStart(mode: String = "auto"): Boolean {
        val socket = ws ?: return false
        val msg = JsonObject().apply {
            if (sessionId.isNotEmpty()) addProperty("session_id", sessionId)
            addProperty("type", "listen")
            addProperty("state", "start")
            addProperty("mode", mode)
        }
        return socket.send(gson.toJson(msg))
    }

    fun sendListenStop(): Boolean {
        val socket = ws ?: return false
        val msg = JsonObject().apply {
            if (sessionId.isNotEmpty()) addProperty("session_id", sessionId)
            addProperty("type", "listen")
            addProperty("state", "stop")
        }
        return socket.send(gson.toJson(msg))
    }

    fun sendAbort(reason: String = "user_interrupt"): Boolean {
        val socket = ws ?: return false
        val msg = JsonObject().apply {
            if (sessionId.isNotEmpty()) addProperty("session_id", sessionId)
            addProperty("type", "abort")
            addProperty("reason", reason)
        }
        return socket.send(gson.toJson(msg))
    }

    fun sendOpusAudio(opus: ByteArray) {
        ws?.send(opus.toByteString(0, opus.size))
    }

    private fun handleTextMessage(raw: String) {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) {
            Log.w(TAG, "Server text notice: $trimmed")
            listener.onConnectionChanged(false, trimmed)
            return
        }
        try {
            val obj = gson.fromJson(trimmed, JsonObject::class.java) ?: return
            val type = obj.get("type")?.asString ?: return
            when (type) {
                "hello" -> {
                    consecutiveFailures = 0
                    backoffMs = 1000L
                    lastCloseNormal = false
                    sessionId = obj.get("session_id")?.asString ?: ""
                    val rate = obj.getAsJsonObject("audio_params")?.get("sample_rate")?.asInt ?: 24000
                    Log.i(TAG, "Server hello OK session=$sessionId sample_rate=$rate")
                    listener.onConnectionChanged(true, "已连 Voice_bridge", false)
                    listener.onHelloAck(sessionId, rate)
                }
                "stt" -> {
                    val txt = obj.get("text")?.asString ?: ""
                    Log.i(TAG, "STT: $txt")
                    listener.onSttText(txt)
                }
                "llm" -> {
                    val emo = obj.get("emotion")?.asString ?: "neutral"
                    val txt = obj.get("text")?.asString ?: ""
                    listener.onLlmEmotion(emo, txt)
                }
                "tts" -> {
                    val state = obj.get("state")?.asString ?: ""
                    val txt = obj.get("text")?.asString
                    Log.i(TAG, "TTS state=$state text=$txt")
                    listener.onTtsState(state, txt)
                }
                "end_conversation" -> {
                    if (sessionId.isNotEmpty() && obj.get("session_id")?.asString == sessionId) {
                        listener.onRemoteConversationEnded()
                    }
                }
                "mcp" -> {
                    val payload = obj.getAsJsonObject("payload") ?: return
                    val replyPayload = listener.onMcpRequest(payload) ?: return
                    val msg = JsonObject().apply {
                        addProperty("type", "mcp")
                        if (sessionId.isNotEmpty()) addProperty("session_id", sessionId)
                        add("payload", replyPayload)
                    }
                    ws?.send(gson.toJson(msg))
                }
                else -> {
                    Log.d(TAG, "Unhandled msg type=$type raw=$raw")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Parse error: ${t.message} raw=$raw")
        }
    }

    private fun disconnectSocketOnly() {
        try {
            otaCall?.cancel()
        } catch (_: Throwable) {}
        otaCall = null
        try {
            ws?.close(1000, "reconnect")
        } catch (_: Throwable) {}
        ws = null
        isConnected = false
    }

    fun disconnect() {
        shouldReconnect = false
        mainHandler.removeCallbacksAndMessages(null)
        disconnectSocketOnly()
    }
}
