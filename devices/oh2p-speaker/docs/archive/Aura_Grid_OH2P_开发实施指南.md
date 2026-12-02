# Aura Grid × Xiaomi 智能音箱 Pro（OH2P）开发实施指南
版本：2026-11-18 · 目标：绕过小智 AI 服务器，音箱直接接入现有 Aura Grid AI Agent。

## 1. 当前系统与目标
现状：ESP32-S3 → 小智 AI WebSocket 服务 → API → Aura Grid AI 管家。
目标：OH2P → Aura Grid Voice Gateway（可内置于 Aura Grid）→ 现有 Agent。
保留原厂 Linux、音频驱动与必要音频服务；不依赖原厂小爱云端对话；不在音箱运行第二套 LLM/Agent。保留可恢复原厂的 Plan B，但恢复能力需实机验证。

## 2. 关键开源资料（优先顺序）
1. Open-XiaoAI：https://github.com/idootop/open-xiaoai
   - OH2P/LX06 的刷机、Client/Server 结构和音频桥接参考。
   - 2026-04-04 已归档，不再维护。阅读 docs、packages、examples。
2. XiaoAI Agent：https://github.com/stevenjoezhang/xiaoai-agent
   - OH2P 1.62.2 已测试；Rust ARMv7、VPM 回调、VAD、AEC、唤醒与打断。
   - 重点阅读 deploy/README.md、deploy/OH2P_1.62.2_BUILD_NOTES.md、AGENTS.md、xiaoai-agent/。
   - 作者要求自行重打 SSH + /data/init.sh 补丁，**不要混用上游预构建补丁**。
3. Open-XiaoAI 小智示例：https://github.com/idootop/open-xiaoai/tree/main/examples/xiaozhi
   - 仅用于对照协议和排查音频，不是生产架构的必需组件。

## 3. 推荐系统架构
音箱端（OH2P）
- 原厂 Linux + 固件适配补丁 + SSH + 自启动钩子。
- 自定义 `auragrid-voice-client`：唤醒/音频采集、可选 VAD/AEC、播放、打断、心跳与重连。
- 只做音频终端；避免把 API Key、LLM 工具调用或业务记忆放在设备端。

Aura Grid 服务器
- `voice-gateway`：WebSocket 接入、设备身份、音频帧转换、会话状态、播放控制、断线重连。
- 复用现有 Aura Grid Agent：ASR → 对话/工具调用 → TTS。
- 如果现有 Agent 已支持流式语音，可由 Gateway 直接透传；否则按其现有 API 封装。
- 小智 AI 服务作为兼容测试路径，最终可移除。

## 4. 三条技术路线
A. **最快原型**：Open-XiaoAI 音箱 Client + 自写 Gateway → Aura Grid。优点：少改设备端；风险：原项目归档、协议与固件兼容性。
B. **推荐长期方向**：参考 XiaoAI Agent 的 VPM 音频接管机制，裁剪为自有 Rust 轻客户端 → Aura Grid WebSocket。优点：完全掌控唤醒、打断与音频；风险：需 ARMv7 交叉编译、固件 API 适配。
C. **暂时保留小智**：OH2P → 小智 AI → Aura Grid。仅作回归/故障定位，不是最终目标。

建议先 A 验证硬件音频链路，再逐步过渡 B；不要第一天就重写整个系统。

## 5. 设备到货后的只读核查
在米家/小爱 App 或设备信息中记录：
- 型号是否确为 OH2P；当前固件版本（截图）；设备 IP；网络是否正常。
- 是否开启自动更新；能否暂停更新（取决于 App/固件）。
- 底部接口与线缆类型、开发电脑系统、USB 连接是否识别。
- 项目文档明确支持的补丁版本；不匹配则先停止刷机，不要猜测镜像可通用。
**刷机前**：保存原厂镜像/分区备份（若工具支持）、校验和、恢复工具与流程；确认设备断电恢复方式。不要把 SSH 开放到公网。

## 6. 具体实施阶段与验收
### P0：固件与恢复方案
- 确认固件版本、对应补丁、工具链、恢复路径；记录 SHA256。
- 验收：能明确回答“刷错/刷坏后如何恢复”，否则不开始刷机。

### P1：设备音频
- 刷机、SSH、启动 Client；测试 30 秒录音、TTS/PCM 播放。
- 测试远场拾音、唤醒、静音、播放中打断、重启后自启。
- 验收：不接 Agent 也能稳定收发音频。

### P2：Gateway
- 记录实际客户端音频格式：PCM/Opus、采样率、位深、声道、每帧毫秒数。
- 建立 WebSocket 连接、心跳、断线重连、会话 ID、播放结束 ACK。
- 验收：音箱说话可到服务器，服务器音频可回放；打断能停止旧 TTS。

### P3：接入 Aura Grid
- Gateway 转发音频至现有 ASR/Agent，接收流式 TTS。
- 保持现有记忆、工具、HA 控制逻辑不变。
- 验收：可完成问答、设备控制、连续对话，异常断网可恢复。

### P4：工程化
- 自启动与 watchdog；设备鉴权；LAN TLS（可选）；日志脱敏；版本管理；升级回滚。
- 量测：唤醒成功率、误唤醒、首包延迟、打断延迟、CPU/内存、72 小时稳定性。
- 验收：重启、断网、Agent 重启、TTS 故障后可自动恢复。

### P5：Plan B
- 单独验证停止自有 Client 后原厂语音服务是否恢复。
- 如果不能，研究恢复原厂镜像或切换系统槽位；不要承诺一键切回。

## 7. 建议的 WebSocket 协议草案（自定义设计，非开源项目既有协议）
连接：`wss://<auragrid-host>/api/voice/ws`（局域网调试可先用 ws）。
握手 JSON：
```json
{"type":"hello","device_id":"oh2p-lab-01","protocol":"auragrid-voice/1","audio":{"codec":"pcm_s16le","sample_rate":16000,"channels":1}}
```
事件示例：
```json
{"type":"wake","session_id":"s1","keyword":"Aura Grid"}
{"type":"audio.start","session_id":"s1"}
{"type":"audio.end","session_id":"s1"}
{"type":"tts.start","session_id":"s1","codec":"pcm_s16le","sample_rate":16000}
{"type":"interrupt","session_id":"s1"}
{"type":"tts.end","session_id":"s1"}
{"type":"ping","ts":0}
```
二进制帧：音频 payload；实际需定义方向、分帧、序号、时间戳和背压机制。
注：16k PCM 只是草案示例；音箱真实 VPM 输出与 TTS 输入格式必须实测，不能直接假设兼容。建议以 session_id + turn_id 防止打断后旧音频串流。

## 8. 音箱端开发环境
XiaoAI Agent 文档列出 ARMv7 Linux、Rust 1.96.0、`armv7-unknown-linux-gnueabihf`、Zig 与 `cargo-zigbuild`；具体构建目标还涉及 glibc 2.25。先运行原项目的已验证程序，再裁剪为轻量 Client。固件版本不同可能导致 VPM 回调偏移、ABI 或库依赖不兼容。
建议工程结构：
```
auragrid-voice/
  speaker-client/     # Rust：音频采集/播放/唤醒/WebSocket
  voice-gateway/      # Node.js 或 Python：协议转换与 Agent 连接
  docs/               # 固件矩阵、抓包与音频格式
  tests/              # 延迟、打断、断网、重启测试
```

## 9. 风险与合规
- 固件刷写存在变砖风险；型号相同不代表任意固件通用。
- 原厂系统仍在 ≠ 原厂小爱可与自有 Agent 同时使用；音频资源接管需验证。
- Open-XiaoAI 虽标注 MIT，但 README 另有“仅研究/个人测试、禁止商业服务”的声明；商业化需独立审查其条款、第三方组件许可证和小米固件权利。
- XiaoAI Agent 标注 LGPL-3.0；改造与分发时需审查履约义务。
- 默认仅在可信局域网部署；SSH、API 密钥、设备凭据不得硬编码或上传仓库。

## 10. 需要从现有 Aura Grid 收集的接口资料
- Agent WebSocket URL、鉴权方式、握手/事件 JSON、音频编码与采样率。
- 是客户端发送 PCM/Opus，还是服务端 ASR；TTS 输出是流式 PCM、Opus 还是文件 URL。
- 唤醒词检测在端侧还是服务器；VAD 和打断由谁负责。
- 设备控制/多轮会话 ID 的现有机制。
拿到这些信息后即可把第 7 节草案替换为实际协议定义。

## 11. 开发决策
- 首先确定 OH2P 实际固件版本。
- 优先打通音频闭环，再接 Aura Grid Agent。
- 将小智 AI 完全从正式链路移除，但保留短期调试能力。
- 长期沉淀自有轻量 Client + Gateway，不重造音箱操作系统。

资料核对日期：2026-11-18。所有刷机命令应以与实际固件版本匹配的上游文档为准。
