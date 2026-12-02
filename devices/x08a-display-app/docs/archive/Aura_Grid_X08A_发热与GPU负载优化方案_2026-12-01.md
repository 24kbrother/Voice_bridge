# Aura X08A Display App：发热与 GPU 高负载优化执行方案（2026-12-01）

- 目标工程：`x08a-display-app/`（当前 `versionName 0.9.4` / `versionCode 13`）
- 硬件：MT8167S（4×Cortex-A35，32 位）/ PowerVR GE8300 / 1280×800 / Android 9
- 执行对象：快速执行模型。**严格按批次执行，每批完成后编译、实机验证，再进入下一批。**

## 0. 执行铁律
1. 每批开始前，将 `x08a-display-app/app/src/main` 做时间戳备份到 `x08a-work/backups/x08a-display-app_src_YYYYMMDD_HHMMSS_pre_<批次名>/`，并请用户确认。
2. 禁止执行 `git reset` / `git checkout .` / `git clean`。
3. 编译与安装统一用 `bash x08a-display-app/build_and_install.sh`（远程编译机 10.0.0.60，设备 10.0.0.92:5555）。
4. 每批完成后递增版本号：`app/build.gradle.kts` 中的 `versionCode` +1、`versionName` +0.0.1。同步修改 `XiaozhiClient.kt` 和 `DeviceMcpHandler.kt` 里硬编码的版本字符串 `"0.9.1"`。
5. 不改服务端（Voice_bridge / AG Pro）任何代码。

## 1. 问题清单（根因摘要）
| # | 问题 | 位置 | 影响 |
|---|---|---|---|
| A | 待机时 `activeLayer` 仍 VISIBLE，`RobotFaceView.ticker` 每 33ms `invalidate()` 不停；`onPause` 也不停 | `RobotFaceView.kt` L110-130；`MainActivity.kt` `enterStandby`/`onPause` | 待机 GPU 30+ fps 满帧 |
| B | 麦克风每 60ms 回调 `onRmsLevel` → `updateState` → `onStateChanged` 全量刷新；`tvStandbyHint.text` 每次赋值，待机页 16.7Hz 重绘；`btnTalk.background = pillBg()` 每次新建 Drawable | `AudioEngine.kt` L403；`AuraVoiceService.kt` L274-276、L970-977；`MainActivity.kt` L529-625 | 主线程和 GPU 常驻负载 |
| C | `faceState`/`emotion`/`inFollowUp` 的 setter 无条件 `postInvalidate()` | `RobotFaceView.kt` L30-61 | 叠加重绘 |
| D | CLOUD/SPROUT 路径每帧重建；SPEAKING 每帧 `clipPath` | `RobotFaceView.kt` L250-298、L351-368 | GPU 细分和 stencil 开销 |
| E | 3–4 层全屏不透明背景（windowBackground + rootContainer + activeLayer） | `MainActivity.kt` L246-252；`styles.xml` | Overdraw，费带宽 |
| F | KWS Zipformer 24×7 无门控推理，`isListening` 期间也在跑；每帧 `copyOf` + `FloatArray` 新分配 | `KwsEngine.kt` L115-122、L187-232 | 待机 CPU 发热主因 |
| G | AEC 条件含 `refP2P > 200`，空闲底噪即可触发；非 speaking 也每 60ms 新分配 pre-roll 数组 | `BargeInEngine.kt` L171-188 | 空闲 CPU 空转 |
| H | TTS 正常播完不 `pause()` AudioTrack；播放线程 `poll(80ms)` 永久轮询；每帧新建 PCM 数组 | `AudioEngine.kt` L502-568 | 混音线程和功放常驻 |
| I | 光感每次回调都写 `window.attributes`；常驻注册 | `MainActivity.kt` L197-199、L798-832 | WMS / SurfaceFlinger 抖动 |
| J | 断网固定 3.5s 无限重连，无退避 | `XiaozhiClient.kt` L197-218 | Wi-Fi 射频功耗 |

## 2. 批次 1：GPU 待机清零与 UI 刷新风暴（低风险，最高收益）

### 1.1 RobotFaceView 动画开关 + 动态帧率（`RobotFaceView.kt`）
- 新增字段 `private var animating = true`，以及：
  ```kotlin
  fun setAnimating(on: Boolean) {
      if (animating == on) return
      animating = on
      removeCallbacks(ticker)
      if (on && attached && !isPreview) post(ticker) else { smoothedMicLevel = 0f; smoothedPlayLevel = 0f }
  }
  private fun frameIntervalMs(): Long = when (faceState) {
      State.LISTENING, State.SPEAKING -> 33L
      State.THINKING -> 50L
      State.ERROR -> 100L
      State.IDLE -> if (wakePulseStartMs > 0L && System.currentTimeMillis() - wakePulseStartMs < 400L) 33L else 66L
  }
  ```
- `ticker.run()`：开头改为 `if (!attached || !animating) return`；`postDelayed(this, 33L)` 改为 `postDelayed(this, frameIntervalMs())`。
- `onAttachedToWindow`：`if (!isPreview && animating) post(ticker)`。
- 注意：IDLE 降到 66ms 后，眨眼窗口（`blinkPhase in 3.95..4.12`，170ms）仍能取到 2–3 帧，可以接受。不要改眨眼逻辑。

### 1.2 setter 去重（`RobotFaceView.kt`）
- `character`、`faceState`、`emotion`、`inFollowUp` 的 setter 先判断 `if (field == value) return`（emotion 比较 `value.lowercase()`），再赋值和 invalidate。

### 1.3 电平改为拉取模式（`AuraVoiceService.kt`、`RobotFaceView.kt`、`MainActivity.kt`）
- `AuraVoiceService` 新增：
  ```kotlin
  @Volatile var latestMicLevel = 0f; private set
  @Volatile var latestMicRaw = 0; private set
  @Volatile var latestPlaybackLevel = 0f; private set
  private var lastDebugRmsPushMs = 0L
  ```
- `onRmsLevel = { norm, raw -> latestMicLevel = norm; latestMicRaw = raw; if (uiState.showDebugInfo) { val now = System.currentTimeMillis(); if (now - lastDebugRmsPushMs >= 250L) { lastDebugRmsPushMs = now; updateState(uiState.copy(rmsNorm = norm, rmsRaw = raw)) } } }`
- `onPlaybackLevel = { level -> latestPlaybackLevel = level }`：不再调用 `updateState`。其他地方 `copy(playbackLevel = 0f)` 的写法保留无害，但 `UiState.playbackLevel` 不再驱动 UI。
- `RobotFaceView` 新增 `var levelProvider: (() -> FloatArray)? = null`（或两个 lambda）。在 `ticker` 里：`levelProvider?.invoke()?.let { audioLevel = it[0]; playbackLevel = it[1] }`，然后再做平滑。
- `MainActivity.onServiceConnected` 里设置 `faceView.levelProvider = { floatArrayOf(svc.latestMicLevel, svc.latestPlaybackLevel) }`；`onServiceDisconnected` / `onDestroy` 置为 null。
- 删除 `onStateChanged` 中 `faceView.audioLevel = ...` 和 `faceView.playbackLevel = ...` 两行。

### 1.4 onStateChanged 脏检查（`MainActivity.kt`）
- 新增扩展函数：`private fun TextView.setTextIfChanged(s: CharSequence) { if (text.toString() != s.toString()) text = s }`
- 所有 `.text = ` 改用 `setTextIfChanged`：`tvStandbyHint`、`tvUserText`、`tvBotText`、`btnTalk`、`tvMicLevel`、`tvSourceTag`、`tvConnStatus`、`tvDebugMeta`、`tvOfflineBadge`。
- `visibility` 赋值前先比较，不同才赋值。
- 预建 Drawable 常量（`by lazy`）：`bgTalkIdle = pillBg("#059669")`、`bgTalkListening = pillBg("#0284C7")`、`bgConnOk = pillBg("#065F46")`、`bgConnErr = pillBg("#7F1D1D")`、`bgConnPending = pillBg("#1E3A5F")`。赋值时用 `if (view.background !== target) view.background = target`。
- 调试面板的 `voiceService?.readCurrentSpeakerVolumePercent()` 缓存到字段，最多每 2000ms 刷新一次。

### 1.5 待机和后台停绘（`MainActivity.kt`）
- `enterStandby()` 在 `standbyOverlay.visibility = VISIBLE` 之后加：`activeLayer.visibility = View.GONE; faceView.setAnimating(false)`
- `exitStandby()` 在 `isStandby` 分支内加：`activeLayer.visibility = View.VISIBLE; faceView.setAnimating(true)`
- `onPause()`：`faceView.setAnimating(false)`
- `onResume()`：`if (!isStandby) faceView.setAnimating(true)`
- 坑：`hideSideMenu(immediate = true)` 和 `hideDialogCard(immediate = true)` 已经在 `enterStandby` 里调用，保持原样。`showDialogCard()` 已有 `if (isStandby) return`，保持原样。

### 批次 1 验收
- 待机静置 60 秒：`dumpsys gfxinfo com.auragrid.x08a reset` 之后再查 `Total frames rendered`，应少于 10（优化前约 1800+）。
- 主界面 IDLE 下眨眼、眼球晃动正常；LISTENING 波形随声音起伏；SPEAKING 嘴型随播报开合；唤醒脉冲动画正常。
- 设置页角色预览三个都能正常显示，点击切换生效。

## 3. 批次 2：音频与 AEC 空转 + 绘制成本（低风险）

### 2.1 AEC 只在播报期运行（`BargeInEngine.kt`）
- L171 改为：`val useAec = ref != null && speexAec.isAvailable && (isSpeakingNow || now < tailUntil)`
- `refP2P` 的计算只在 `isSpeakingNow` 时需要（用于 `playbackStarted` 判定），可以挪到判断后面或保留。
- pre-roll：只在 `speaking && naturalBargeInEnabled` 时写入。改为固定环形缓冲 `ShortArray(PRE_ROLL_MAX_FRAMES * AEC_FRAME)`，加写指针和有效长度；`snapshotPreRollLocked()` 按顺序拷出。`setSpeaking(true)` 时清空环。
- `AudioEngine.kt` L393-399 的 “HW EchoRef active” 日志加条件 `streamingToServer || playRunning && audioTrack?.playState == PLAYSTATE_PLAYING`。

### 2.2 AudioTrack 空闲暂停与播放线程休眠（`AudioEngine.kt`）
- `runPlaybackLoop()`：
  - poll 超时：`val timeout = if (ttsEndPending) 80L else 1000L`
  - 新增本地变量 `lastLevelZero`；`onPlaybackLevel(0f)` 只在从非 0 变为 0 时调用一次。
  - drained 分支在 `onPlaybackDrained?.invoke()` 之前加 `try { audioTrack?.pause() } catch (_: Throwable) {}`。
  - `pcmMono` 和 `pcmStereo` 提升为循环外的复用数组（大小 `PLAY_SAMPLE_RATE*120/1000` 和其 2 倍），写入时用 `track.write(pcmStereo, 0, decoded*2)`。
- 坑：`playWakeChime` / `playTestTone` 已有 `if (playState != PLAYING) play()`，pause 后仍可正常发声，无需修改。

### 2.3 静态路径预建与去除 clipPath（`RobotFaceView.kt`）
- 新增 `private val cloudBodyPath`、`cloudStarPath`、`sproutLeafPath`，在 `init {}` 里按现有坐标构建一次。`drawCharacter` 中改为直接 `drawPath`，删除每帧的 `reset/moveTo/cubicTo`。
- `drawSpeakingExpression`：mouth 路径依赖 `mouthOpen`，仍按帧构建（用 `facePath`）。舌头改为第二条路径 `tonguePath`：从 `(-halfWidth*0.8, top+depth*0.55)` 用 `cubicTo` 沿嘴底弧到 `(halfWidth*0.8, top+depth*0.55)`，再 `quadTo` 回起点闭合，直接 `drawPath`。删除 `canvas.save()/clipPath/restore()`。视觉上与原版接近即可。

### 2.4 去 Overdraw（`MainActivity.kt`）
- 删除 `rootContainer` 和 `activeLayer` 的 `setBackgroundColor("#080B10")`，保留 `styles.xml` 的 `windowBackground` 和 `standbyOverlay` 的黑底。

### 批次 2 验收
- 播报中用唤醒词打断、自然插话打断都正常。日志 `AEC diag` 只在 SPEAKING 期间出现。
- 播报结束后 `adb shell dumpsys media.audio_flinger`，本 App 的 track 不再是 ACTIVE。
- 开发者选项“调试 GPU 过度绘制”：主界面大部分是原色或蓝色（1x）。
- 小云童、小芽精灵在播报时嘴巴和舌头显示正常。

## 4. 批次 3：KWS 门控（中风险，需要实机调参）

### 3.1 状态门控（`AuraVoiceService.kt`）
- `onPcmFrame = { pcm, len -> if (!uiState.isListening) kwsEngine.feedPcm(pcm, len) }`
- 注意：SPEAKING / THINKING 期间**必须继续送帧**，唤醒词打断依赖它。

### 3.2 静音门控 + 预缓冲（`KwsEngine.kt`）
- 新增设置项 `kws_power_save`（SharedPreferences，默认 true），由 `@Volatile var powerSave` 控制。
- `feedPcm` 内计算帧 RMS（可由调用方传入，`AudioEngine` 已有 `rms`；可把签名扩展为 `feedPcm(pcm, count, rms: Int)`），并维护：
  - `noiseFloor`：仅在帧 RMS 低时做慢速 EMA（例如 `floor = floor*0.98 + rms*0.02`），初值 30。
  - `gateThreshold = max(noiseFloor * 2.5f, 60f)`。
  - 连续低于阈值超过 1500ms 后进入 `dormant = true`：帧只写入 12 帧（720ms）的环形预缓冲（复用 `ShortArray` 池），不送入 `pcmQueue`。
  - dormant 时一旦遇到 `rms >= gateThreshold`：把预缓冲帧按时间顺序全部 offer 进 `pcmQueue`，再送当前帧，然后 `dormant = false`，静音计时清零。
- worker 中的 `FloatArray` 改为复用一个 `FloatArray(960)`（按 chunk.size 使用）。`feedPcm` 的 `copyOf` 改为从 16 个 `ShortArray(960)` 的对象池中取（取不到时退回新建）。
- 设置页 KWS 卡片新增开关“静音时省电（可能降低远场小声唤醒率）”，接入 `updateKwsPrefs`。

### 批次 3 验收
- 安静房间待机 5 分钟后，在近处和 3 米处用正常音量喊唤醒词各 10 次，命中率与优化前持平（差距不超过 1 次）。命中率下降就调低 `gateThreshold` 系数或下限。
- `top -H -n 3 -d 5 | grep x08a-kws`：静音待机时 CPU 占用应明显下降（记录前后数值）。

## 5. 批次 4：外围收尾（低风险）
- **光感**（`MainActivity.kt`）：新增 `lastAppliedBrightness = -1`，`applyWindowBrightness` 中百分比相同时直接 return（MCP 和设置页拖动走同一函数，不受影响）。传感器只在 `enterStandby` 且 `autoLightSensor` 时注册，`exitStandby` / `onPause` 时注销；`onResume` 不再无条件注册。
- **重连退避**（`XiaozhiClient.kt`）：新增 `backoffMs = 1000L`。`onFailure` 和非 1000 的 close 使用 `scheduleReconnect(backoffMs)` 后 `backoffMs = min(backoffMs*2, 60000)`；收到 `hello` 时重置为 1000；code=1000 的正常关闭保持 1000ms。公开的 `connect()`（手动重连）重置为 1000。
- **可选（需用户拍板，默认不做）**：环境光低于 5 lux 时待机亮度降到 2%。

## 6. 统一测量方法（每批前后各测一次，写入本文档末尾的记录表）
```bash
D=10.0.0.92:5555
adb -s $D shell dumpsys gfxinfo com.auragrid.x08a reset; sleep 60; adb -s $D shell dumpsys gfxinfo com.auragrid.x08a | grep -i "total frames"
adb -s $D shell top -H -n 3 -d 5 | grep -E "x08a|RenderThread"
adb -s $D shell 'for z in /sys/class/thermal/thermal_zone*; do echo $z $(cat $z/type) $(cat $z/temp); done'
```
- 温度：待机 30 分钟，每 5 分钟记录一次。

## 7. 全量回归清单
- [ ] 冷启动后自动连接网关，状态正常
- [ ] 唤醒词唤醒、触屏唤醒、侧栏“唤醒对话”
- [ ] 连续对话续听、退出语（“退下”）回待机
- [ ] 唤醒词打断、自然插话打断、手动“打断”按钮
- [ ] 待机进入和退出，待机时钟防烧屏位移，光感调节亮度
- [ ] MCP：网关页调节音量、亮度、唤醒词热更新
- [ ] 断网后恢复能自动重连
- [ ] 设置页三个角色预览和切换

## 8. 测量记录表
| 批次 | 待机 60s 帧数 | x08a-kws CPU% | RenderThread CPU% | 30min 待机温度 | 备注 |
|---|---|---|---|---|---|
| 基线 0.9.4 | 2724 | 36.1%~57.6% | 8.5%~11.6% | 未测(30min) | 45.4fps 待机满帧空转 |
| 批次 1 | 1 | 47.0%~53.4% | 0.0% | 瞬时 CPU 71.8°C | v0.9.5 (code 14)；待机仅时钟分钟刷新 1 帧，RenderThread 清零 |
| 批次 2 | 184 (含入待机前12s尾段) | 38.4%~42.2% | 0.0%~0.8% | 瞬时 CPU 64.7°C | v0.9.6 (code 15)；AudioTrack 空闲 Standby(0 active)，CPU 较批次 1 降 7.1°C |
| 批次 3 | - | 9.0%~30.6% (休眠时 0%) | - | 瞬时 CPU 71.5°C (刚编译启动) | v0.9.7 (code 16)；已启用状态+静音门控与720ms预缓冲，待实机唤醒率验收 |
| 批次 4 | 1 | 0.0%~32.8% (静音休眠时 0.0%) | 0.0% | CPU 61.9°C / PMIC 57.0°C / AP 51.0°C | v0.9.8 (code 17) 纯待机实测：AudioTrack Standby(0 active)，CPU 较初期降 9.9°C |

## 9. 出现以下情况立即停止并回报（不要自行发挥）
- 批次 1 之后待机帧数仍超过 100：说明存在其他重绘源，需要重新排查。
- 批次 3 之后唤醒命中率明显下降，调参两轮仍不能恢复。
- 远程编译失败，且原因涉及 sherpa-onnx AAR 或 NDK 环境。
- 需要修改 Voice_bridge / AG Pro 服务端才能继续。
