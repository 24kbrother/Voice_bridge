# Aura Grid × ESP32-S3-BOX-3 开发归档（2026-11-28）

> 本文档记录 2026 年 11 月 28 日凌晨针对 ESP32-S3-BOX-3 语音硬件（机器人动态双眼 UI + 中文 MultiNet7 多唤醒词 + AG Pro 网页与语音对话 OTA 修改）的完整开发、联调与验证过程。当前相关能力已联调跑通并归档，**`Voice_bridge` 与 `AI_Speaker` 侧暂未做正式镜像发版，后续正式发版时可按本文档第 5 节待办收尾**。

---

## 1. 背景与要解决的问题

1. **初始阻塞现象**：
   - 本地 `box3-robot-firmware`（分支 `box3/aura-robot-face`）为 ESP32-S3-BOX-3 接入了 `RobotDisplay` 动态双眼界面与中文 MultiNet7 唤醒词，但在 Aura Grid Pro（AG）唤醒词设置页无法编辑板端唤醒词（前端不显示输入框）。
2. **根因定位（`10.0.0.7` 线上排查）**：
   - AG 系统已具备多音箱/多语音硬件刷新管理能力，`GET /wake-words` 已同时返回 `OH2P` 与 BOX-3 两台设备；
   - 问题出在 `voice-bridge` 容器的 `wake_assets.py` 硬编码要求 BOX-3 上报 `variant (BOARD_NAME / serverInfo.name) == "esp-box-3-aura-wake"` 且 `version == "2.6.0"`；而 `box3-robot-firmware` 编译烧录时未指定对齐名称，上报了 `"esp-box-3"`，导致 `package_assets(...)` 返回 `None`、`editable: false`。
3. **扩展需求**：
   - 将 BOX-3 板端在线唤醒词从“单个”扩展为**多唤醒词（1–5 个中文词，每词 2–8 个汉字）**，实现网页批量管理并一次性重启下发；
   - 打通 **ESP32 语音对话中直接添加唤醒词 → 确认 → 播完语音提示后延迟自动重启并 OTA 下载新资源包** 的闭环。

---

## 2. ESP32-S3-BOX-3 固件对齐与实机烧录（`box3-robot-firmware`）

### 2.1 仓库修改与备份
- 仓库路径：`/Users/24k/Gemini_Projects/AI_Speaker/box3-robot-firmware`（分支 `box3/aura-robot-face`）
- 先行提交此前未提交的机器人 UI 改动作为备份：`ed6265d`（`backup: snapshot box3 robot UI before aura-wake alignment`）。
- 在 `main/boards/espressif/esp32-s3-box-3/config.json` 新增 `esp-box-3-aura-wake` 构建变体，并提交为 `a36a3a0`（`feat(box3): add esp-box-3-aura-wake robot UI build target`）：
  - `CONFIG_BOARD_TYPE_ESP32_S3_BOX_3=y`
  - `CONFIG_USE_DEVICE_AEC=y`
  - `CONFIG_USE_DEFAULT_MESSAGE_STYLE=y`
  - `CONFIG_BOX3_AURA_ROBOT_UI=y`
  - `CONFIG_USE_CUSTOM_WAKE_WORD=y`
  - `CONFIG_SR_MN_CN_MULTINET7_QUANT=y`
  - `CONFIG_CUSTOM_WAKE_WORD="hei ni ke si"` / `CONFIG_CUSTOM_WAKE_WORD_DISPLAY="嘿尼克斯"`

### 2.2 构建踩坑与正确编译方式
- **注意事项**：`scripts/build.py` 内的 `_wake_word_sdkconfig_options` 会强制注入 `CONFIG_USE_CUSTOM_WAKE_WORD=n` 并覆盖 `sdkconfig_append`，直接用 `scripts/build.py` 会关闭自定义 MultiNet7 唤醒词。
- **有效构建方式**：使用 ESP-IDF v6.1（`/Users/24k/esp/esp-idf-v6.1/export.sh`）直接通过 `SDKCONFIG_DEFAULTS` 与 `-DBOARD_NAME=esp-box-3-aura-wake` 构建：
  ```bash
  idf.py -DIDF_TARGET=esp32s3 \
    -DSDKCONFIG_DEFAULTS="sdkconfig.defaults;build/aura-wake-robot.sdkconfig.defaults" \
    -DBOARD_NAME=esp-box-3-aura-wake reconfigure build
  ```
- 产物归档：`/Users/24k/Gemini_Projects/AI_Speaker/firmware/box3-robot/esp-box-3-aura-wake-robot-app.bin`（`0x294480` 字节，约 2.6 MB）。

### 2.3 无损烧录与启动验证
- 仅烧录 `ota_0` 分区（`0x20000`）至 `/dev/cu.usbmodem1101`，保留 `nvs` Wi-Fi/授权配置与 4 MB MultiNet7 资源分区（`assets`）：
  ```bash
  python -m esptool --chip esp32s3 -p /dev/cu.usbmodem1101 -b 460800 \
    --before default-reset --after hard-reset write-flash 0x20000 build/xiaozhi.bin
  ```
- 串口验证关键日志：
  - `Board: UUID=e8a3f257-8b65-4937-8ca4-b8d1b9cd8a86 SKU=esp-box-3-aura-wake`
  - `RobotDisplay: Aura face initialized (320x240)`
  - `MCP: Add tool: self.assets.set_download_url [user]`
  - `CustomWakeWord: Command: ni ke si, Text: 尼克斯, Action: wake`
  - `AfeAudioEngine: Initialized FD AFE, detector: MultiNet`
- 固件底层确认：`main/audio/wake_words/custom_wake_word.cc` 原生遍历 `index.json -> multinet_model.commands` 全部条目注册到 MultiNet7，**无需修改固件即可支持多唤醒词**。

---

## 3. 多唤醒词扩展（1–5 个中文词，网页批量修改）

### 3.1 `Voice_bridge` 网关侧扩展
修改路径：`/Users/24k/Gemini_Projects/Aura_Voice_Assistant/Voice_bridge/overlays/xiaozhi-server/`
- `core/gateway/wake_assets.py`：
  - 新增 `MAX_BOARD_WAKE_WORDS = 5`、`normalize_wake_words`、`set_wake_words`、`change_wake_words`（兼容保留 `set_wake_word` / `change_wake_word`）。
  - 批量校验 1–5 个中文词（每词 2–8 汉字）与转拼音，写入资源包 `index.json -> multinet_model.commands`。
- `core/gateway/control.py`：
  - `board_wake_word` 支持多词表下发并保存 `wake_words_new` 待确认列表。
- `core/connection.py`：
  - `_record_board_wake_word` 在板子用新词表中任意一个词唤醒时，确认整组 `wake_words` 生效并清理待确认状态。
- `core/gateway/xiaoai/server.py`：
  - `GET /wake-words` 返回板端完整 `words` 列表；
  - `PUT /wake-words/{voiceDeviceId}` 支持 `words: string[]`（兼容旧 `word: string`）。

### 3.2 `Aura-Grid-Pro` 前后端扩展
- 后端 `WakeWordController` / `WakeWordConfigService` 支持 `words: string[]`（1–5 个中文词，每词 2–8 汉字，自动去重）。
- 前端 `AgentWakeWordsPanel.vue` 及三语词典（`zh-CN.ts` / `zh-TW.ts` / `en.ts`）提供可编辑板端唤醒词标签增删与统一「保存并重启」按钮（改好多个词后一次重启下载生效）。
- 实机测试验证：已通过 AG 成功将板端唤醒词更新为「猪八戒」并完成在线唤醒确认。

---

## 4. 语音对话直接添加唤醒词 + 延迟重启 OTA 闭环

- **`Voice_bridge` 延迟重启支持**：
  - `PUT /wake-words/{voiceDeviceId}` 支持可选参数 `rebootDelayMs`（0–15000 ms）；
  - `wake_assets.change_wake_words` 在传入 `reboot_delay > 0` 时，先下发 `self.assets.set_download_url`，再通过异步定时任务延迟执行 `self.reboot`，确保设备完整播完确认回复后再重启下载资源包。
- **`Aura-Grid-Pro` 对话意图分流（`VoiceWakeWordService`）**：
  - 识别到当前 `voice.speakerId` 对应 `source === 'board'` 时，自动走板端分流校验（`editable`、2–8 汉字、最多 5 词、不重复）；
  - 用户说「添加唤醒词 XXX」➔「确认添加」后，合并既有词表并调用 `updateBoard(..., { rebootDelayMs: 4500 })`，播报“已添加唤醒词「XXX」，设备马上重启下载资源包，请勿断电”，随后约 4.5 秒设备自动重启拉取新资源包生效；
  - 小爱音箱（`source === 'gateway'`）保持原有服务端热重载流程不变。

---

## 5. 当前状态与后续发版待办

| 模块 | 当前状态 | 说明 |
| --- | --- | --- |
| `box3-robot-firmware` | 已提交至分支 `box3/aura-robot-face`（`a36a3a0`） | 已刷写运行在实机 BOX-3（MAC `e8:f6:0a:a8:cf:78` / `10.0.0.51`） |
| `Aura-Grid-Pro` | 已提交至 `style/settings-appearance`（`13ac52f`）并推至私有仓库 `Aura-Grid-Pro-dev`；`v1.9.24-pro` 双架构镜像已构建并晋升 ACR/GHCR `:latest` | 同步运行于 `10.0.0.7` 测试环境 |
| `Voice_bridge` | 改动已热更新至 `10.0.0.7` 容器内联调验证通过；**本地源码工作区尚未 `git commit` 且未重新构建 `voice-bridge` 镜像** | 待后续准备正式发布 `voice-bridge` 镜像时，需提交 `overlays/` 改动并运行 `deploy/build.sh` 重新打包推送 |
| `AI_Speaker/zongzhu-bot` | `device.py` 有历史未提交修改（非本次 BOX-3 变更） | 后续按需整理 |
