package com.auragrid.x08a

import android.app.ActivityManager
import android.content.Context
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.roundToInt

class DeviceMcpHandler(
    private val context: Context,
    initialBrightness: Int = 75,
    private val onBrightnessChanged: (Int) -> Unit,
    private val onThemeChanged: (String) -> Unit,
    private val onGetWakeWords: () -> List<String> = { emptyList() },
    private val onSetWakeWords: (List<KwsEngine.WakeEntry>) -> Result<List<String>> = {
        Result.failure(UnsupportedOperationException("wake_words_not_supported"))
    }
) {
    companion object {
        private const val TAG = "AuraX08A"
    }

    @Volatile
    private var currentBrightness = initialBrightness.coerceIn(0, 100)

    @Volatile
    private var currentTheme = "dark"

    fun syncBrightness(percent: Int) {
        currentBrightness = percent.coerceIn(0, 100)
    }

    fun handleRequest(payload: JsonObject): JsonObject? {
        val method = payload.get("method")?.asString ?: return null
        val id = payload.get("id")
        val params = payload.getAsJsonObject("params")

        if (method == "notifications/initialized" || id == null || id.isJsonNull) {
            Log.d(TAG, "MCP notification: $method")
            return null
        }

        Log.i(TAG, "MCP req method=$method")
        val result: JsonObject = when (method) {
            "initialize" -> JsonObject().apply {
                addProperty("protocolVersion", "2024-11-05")
                add("capabilities", JsonObject().apply {
                    add("tools", JsonObject())
                })
                    add("serverInfo", JsonObject().apply {
                        addProperty("name", "Aura-X08A-Display")
                        addProperty("version", "0.9.8")
                    })
            }

            "tools/list" -> {
                val withUserTools = params?.get("withUserTools")?.asBoolean == true
                val toolsArr = JsonArray().apply {
                    add(toolDef(
                        "self.get_device_status",
                        "Get current speaker volume, screen brightness, theme and network status."
                    ))
                    add(toolDef(
                        "self.audio_speaker.set_volume",
                        "Set speaker volume (0-100).",
                        props = JsonObject().apply {
                            add("volume", intProp(0, 100, "Volume percentage 0 to 100"))
                        },
                        required = listOf("volume")
                    ))
                    add(toolDef(
                        "self.screen.set_brightness",
                        "Set screen brightness (0-100).",
                        props = JsonObject().apply {
                            add("brightness", intProp(0, 100, "Brightness percentage 0 to 100"))
                        },
                        required = listOf("brightness")
                    ))
                    add(toolDef(
                        "self.screen.set_theme",
                        "Set screen theme (dark or light).",
                        props = JsonObject().apply {
                            add("theme", stringProp("Theme name: dark or light"))
                        },
                        required = listOf("theme")
                    ))
                    if (withUserTools) {
                        add(toolDef(
                            "self.get_system_info",
                            "Get device hardware, memory, display, firmware and network info."
                        ))
                        add(toolDef(
                            "self.wake_words.get",
                            "Get active local offline wake words."
                        ))
                        add(toolDef(
                            "self.wake_words.set",
                            "Hot-reload local offline wake words (1-5 Chinese phrases) without rebooting.",
                            props = JsonObject().apply {
                                add("words", JsonObject().apply {
                                    addProperty("type", "array")
                                    addProperty("description", "Wake word texts (1-5 Chinese words)")
                                })
                                add("entries", JsonObject().apply {
                                    addProperty("type", "array")
                                    addProperty("description", "List of {text, tokens} entries for Sherpa-ONNX KWS")
                                })
                            },
                            required = listOf("entries")
                        ))
                        add(toolDef(
                            "self.reboot",
                            "Reboot device (disabled in MVP)."
                        ))
                    }
                }
                JsonObject().apply { add("tools", toolsArr) }
            }

            "tools/call" -> {
                val toolName = params?.get("name")?.asString ?: ""
                val args = params?.getAsJsonObject("arguments")
                Log.i(TAG, "MCP tools/call name=$toolName")
                val (text, isError) = handleToolCall(toolName, args)
                JsonObject().apply {
                    add("content", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("type", "text")
                            addProperty("text", text)
                        })
                    })
                    addProperty("isError", isError)
                }
            }

            else -> {
                return JsonObject().apply {
                    addProperty("jsonrpc", "2.0")
                    add("id", id)
                    add("error", JsonObject().apply {
                        addProperty("code", -32601)
                        addProperty("message", "Method not found: $method")
                    })
                }
            }
        }

        return JsonObject().apply {
            addProperty("jsonrpc", "2.0")
            add("id", id)
            add("result", result)
        }
    }

    private fun handleToolCall(name: String, args: JsonObject?): Pair<String, Boolean> {
        return when (name) {
            "self.get_device_status" -> {
                val vol = readSpeakerVolumePercent()
                val (ssid, _) = readWifiInfo()
                JsonObject().apply {
                    add("audio_speaker", JsonObject().apply { addProperty("volume", vol) })
                    add("screen", JsonObject().apply {
                        addProperty("brightness", currentBrightness)
                        addProperty("theme", currentTheme)
                    })
                    add("network", JsonObject().apply {
                        addProperty("type", "wifi")
                        addProperty("ssid", ssid)
                        addProperty("signal", "strong")
                    })
                }.toString() to false
            }

            "self.get_system_info" -> {
                val dm = context.resources.displayMetrics
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(memInfo)
                val ip = getLanIp()
                val (ssid, rssi) = readWifiInfo()
                val wakeArr = JsonArray().apply {
                    onGetWakeWords().forEach { add(it) }
                }
                JsonObject().apply {
                    addProperty("chip_model_name", "MT8167S (X08A)")
                    addProperty("flash_size", 8589934592L)
                    addProperty("minimum_free_heap_size", memInfo.availMem)
                    add("display", JsonObject().apply {
                        addProperty("width", dm.widthPixels)
                        addProperty("height", dm.heightPixels)
                    })
                    add("application", JsonObject().apply {
                        addProperty("version", "0.9.8")
                        addProperty("idf_version", "Android 9 (API 28)")
                    })
                    add("board", JsonObject().apply {
                        addProperty("type", "xiaomi-x08a")
                        addProperty("name", "Aura-X08A-Display")
                        addProperty("ip", ip)
                        addProperty("ssid", ssid)
                        addProperty("rssi", rssi)
                        addProperty("channel", 0)
                    })
                    add("wake_words", wakeArr)
                }.toString() to false
            }

            "self.wake_words.get" -> {
                val words = onGetWakeWords()
                JsonObject().apply {
                    add("words", JsonArray().apply { words.forEach { add(it) } })
                    addProperty("hot_reload", true)
                }.toString() to false
            }

            "self.wake_words.set" -> {
                val entriesArr = args?.getAsJsonArray("entries")
                if (entriesArr == null || entriesArr.size() == 0) {
                    return """{"success":false,"error":"missing entries"}""" to true
                }
                val parsed = ArrayList<KwsEngine.WakeEntry>()
                for (el in entriesArr) {
                    val obj = el.asJsonObject
                    val text = obj.get("text")?.asString?.trim().orEmpty()
                    val tokens = obj.get("tokens")?.asString?.trim().orEmpty()
                    if (text.isNotEmpty() && tokens.isNotEmpty()) {
                        parsed.add(KwsEngine.WakeEntry(text, tokens))
                    }
                }
                val res = onSetWakeWords(parsed)
                if (res.isSuccess) {
                    val updated = res.getOrDefault(emptyList())
                    JsonObject().apply {
                        addProperty("success", true)
                        addProperty("hot_reload", true)
                        add("words", JsonArray().apply { updated.forEach { add(it) } })
                    }.toString() to false
                } else {
                    val msg = res.exceptionOrNull()?.message ?: "hot_reload_failed"
                    JsonObject().apply {
                        addProperty("success", false)
                        addProperty("error", msg)
                    }.toString() to true
                }
            }

            "self.audio_speaker.set_volume" -> {
                val target = (args?.get("volume")?.asInt ?: 70).coerceIn(0, 100)
                setSpeakerVolumePercent(target)
                JsonObject().apply {
                    addProperty("success", true)
                    addProperty("volume", target)
                }.toString() to false
            }

            "self.screen.set_brightness" -> {
                val target = (args?.get("brightness")?.asInt ?: 70).coerceIn(0, 100)
                currentBrightness = target
                onBrightnessChanged(target)
                JsonObject().apply {
                    addProperty("success", true)
                    addProperty("brightness", target)
                }.toString() to false
            }

            "self.screen.set_theme" -> {
                val target = args?.get("theme")?.asString?.trim()?.lowercase()
                if (target == "dark" || target == "light") {
                    currentTheme = target
                    onThemeChanged(target)
                    "true" to false
                } else {
                    "false" to false
                }
            }

            "self.reboot" -> """{"success":false,"error":"disabled_in_mvp"}""" to false

            else -> """{"success":false,"error":"unknown_tool"}""" to true
        }
    }

    private fun readSpeakerVolumePercent(): Int {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 70
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (curVol * 100f / maxVol).roundToInt().coerceIn(0, 100)
    }

    private fun setSpeakerVolumePercent(percent: Int) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val idx = (percent * maxVol / 100f).roundToInt().coerceIn(0, maxVol)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0)
        Log.i(TAG, "Set STREAM_MUSIC volume=$idx/$maxVol ($percent%)")
    }

    @Suppress("DEPRECATION")
    private fun readWifiInfo(): Pair<String, Int> {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val info = wm?.connectionInfo
            if (info != null) {
                val rawSsid = info.ssid?.removeSurrounding("\"")?.trim().orEmpty()
                val ssid = if (rawSsid.isNotEmpty() && rawSsid != "<unknown ssid>") rawSsid else "LAN"
                val rssi = if (info.rssi in -120..-1) info.rssi else -45
                return ssid to rssi
            }
        } catch (_: Throwable) {}
        return "LAN" to -45
    }

    private fun getLanIp(): String {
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

    private fun toolDef(
        name: String,
        description: String,
        props: JsonObject = JsonObject(),
        required: List<String> = emptyList()
    ): JsonObject {
        val reqArr = JsonArray().apply { required.forEach { add(it) } }
        return JsonObject().apply {
            addProperty("name", name)
            addProperty("description", description)
            add("inputSchema", JsonObject().apply {
                addProperty("type", "object")
                add("properties", props)
                add("required", reqArr)
            })
        }
    }

    private fun intProp(min: Int, max: Int, desc: String) = JsonObject().apply {
        addProperty("type", "integer")
        addProperty("minimum", min)
        addProperty("maximum", max)
        addProperty("description", desc)
    }

    private fun stringProp(desc: String) = JsonObject().apply {
        addProperty("type", "string")
        addProperty("description", desc)
    }
}
