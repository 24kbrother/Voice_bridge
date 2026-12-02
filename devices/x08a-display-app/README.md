# 悟空语音（Aura Voice）

[开发说明](docs/development.md) · [X08A 实机维护归档](docs/x08a-maintenance-2026-12-01.md)

专为小米小爱触屏音箱 Pro 8（`X08A`，32 位 `armeabi-v7a` / Android 9 / 963MB RAM）打造的**零 WebView** 超轻量原生 Kotlin 客户端，对接 `Voice_bridge` 实现语音识别、LLM 情绪表情、TTS 播报、双行字幕与 Aura Grid Pro 设备控制。

完整刷机流程、底层音频排坑与后续开发规划见总归档文档：
- [Aura Grid × X08A 实机开发与刷机归档（2026-11-30）](docs/archive/Aura_Grid_X08A_实机开发与刷机归档_2026-11-30.md)

## 实机推荐音源与唤醒词验证（2026-11-30）

- **优先推荐 `VOIP_AEC`**。在本次 X08A 实测中，它最符合日常使用需求。`VOICE_REC` 和 `MIC` 模式下都较难触发唤醒词。误唤醒尚未测试，这项推荐基于主动唤醒体验。
- **设置入口**：点击主屏打开侧栏，进入「系统设置 → 网关与音频工具」，点「声源」切换到 `VOIP_AEC`。APK 当前默认音源仍为 `VOICE_REC`。
- **唤醒词现状**：从 0.9.11 起，APK 内置默认词为「我的刀盾」。升级时沿用已保存的自定义词表，也可通过 Voice_bridge / AG Pro 网关热更新。

首轮候选为「小云小云」「你好云朵」「云朵云朵」，以「太乙真人」作对照。固定 `VOIP_AEC`、唤醒阈值和设备位置，每次只启用一个词。请实际使用的孩子和成人用自然音量，在近处和日常距离各试 10 次，记录首喊命中次数及是否需要刻意发音。对表现最好的候选，在正常聊天、电视背景声和设备自身播报下各观察一段固定时间，记录误唤醒次数及观察时长，再决定默认词。

## 目录结构

```text
x08a-display-app/
├── build_and_install.sh                    # 同步到 10.0.0.60 编译并无线安装到 10.0.0.92:5555
├── app/src/main/AndroidManifest.xml        # 横屏常亮、录音/网络权限、明文内网 HTTP 允许
└── app/src/main/java/com/auragrid/x08a/
    ├── MainActivity.kt                     # 黑曜石全屏 UI、时钟、字幕、按钮与生命周期协调
    ├── RobotFaceView.kt                    # 60fps 原生 Canvas 拟态眼睛与语音波形
    ├── AudioEngine.kt                      # AudioRecord 采集（3 声源切换）+ Opus 编解码 + 48kHz 立体声队列播放
    ├── XiaozhiClient.kt                    # /xiaozhi/ota/ Token 鉴权 + WebSocket 长连接与协议收发
    └── DeviceMcpHandler.kt                 # 标准小智 MCP 服务端（解锁 Voice_bridge 网页设备卡片与控制）
```

## 远程编译与无线部署

当前 Mac 不安装重型 Android SDK，使用内网无头编译机 `root@10.0.0.60` 构建：

```bash
bash build_and_install.sh
```

脚本会自动完成：源码增量 `rsync` → `gradle assembleDebug` → 拉回 `outputs/x08a-display-debug.apk` → `adb install -r` 到 `10.0.0.92:5555` → 授予录音权限并重启应用。

## 当前实机运行前置（尚未固化到开机脚本）

如果 X08A 刚刚断电重启，在进入持久化阶段前需确保以下两项已执行：

```bash
adb -s 10.0.0.92:5555 shell "su -c 'stop mivpm; tinymix 31 1'"
adb -s 10.0.0.92:5555 shell "media volume --show --stream 3 --set 14"
```

- `stop mivpm`：释放小爱原厂进程对麦克风的独占；
- `tinymix 31 1`：开启内核 `Ext Spk Amp Switch`（TAS5805M 功放外放开关）。
