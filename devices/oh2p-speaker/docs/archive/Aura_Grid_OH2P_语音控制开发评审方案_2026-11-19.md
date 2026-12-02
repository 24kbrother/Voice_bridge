# Aura Grid × OH2P 语音控制开发评审方案

日期为 2026 年 11 月 19 日。状态为待 Claude Code 评审的开发草案。本文字段、端点、模块拆分和默认行为均为建议，尚未实现。

## 1. 用户目标与评审范围

目标一是在对话中设置自定义唤醒词，包括询问名字、确认、新增或替换、实际生效回执。

目标二是在用户说退下、结束对话、不需要你了，或在适当上下文说没什么时，结束当前对话，停止普通语音识别及自动续听，保留下一次唤醒能力。

本轮建议开发范围为 Aura Grid 后端和 OH2P 网关。固件、设备 Client、前端管理页和数据库结构不预设为必要改动。发现真实依赖时，应具体说明后调整范围。

本轮设计不负责撤销已经执行的家居动作。结束对话时应取消尚未确认的会话内请求，已提交动作和外部服务请求的执行状态需如实保留。

## 2. 接手基线与证据

| 组件 | 已核实位置或状态 |
| --- | --- |
| Aura Grid 源码 | /Users/24k/Gemini_Projects/Aura-Grid-Pro |
| 本地 Pro 基线 | bb5c4b2，分支 feature/media-content-manager，调研时工作树干净，接手需重新核查 |
| Pro 工程规则 | AGENTS.md 和 GEMINI.md，镜像构建另读 docs/BUILD_WORKFLOW.md |
| 自研网关源码 | /Users/24k/Gemini_Projects/Aura_Voice_Assistant/oh2p-gateway |
| 上游源码 | /Users/24k/Gemini_Projects/AI_Speaker/zongzhu-bot，工作基线 b91d7e2 |
| 现网网关 | root@10.0.0.7:/opt/oh2p-aura-gateway，容器 oh2p-aura-gateway |
| 现网网关镜像 | oh2p-aura-gateway:barge-in-pcm32 |
| 音箱 | OH2P，1.62.2，10.0.0.68，Client 1.0.0 |
| 唤醒词 | 尼克斯、Nixx、嘿尼克斯 |
| 当前行为 | 连续对话约 10 秒，follow_up=true |
| 稳定回退容器 | oh2p-aura-gateway-before-barge-20261119040532，接手先确认仍存在 |

现场采音格式已修复为原始 S32_LE 回传、网关缩放。重建镜像需保留 barge-in/protocol.py、server.py、barge.py 和 speaker-device-barge.py 挂载，并保留 Aura、TTS、提示音和 state 原有挂载。单独按上游 Dockerfile 重建会遗漏这些变化。

自然插话首轮曾被回声误触发，PCM32 修复已部署并通过实录离线重放。用户对修复版的最终现场验收尚未在当前记录中完成。不能在本功能验收中默认它已经完全稳定。

### 已核实代码入口

- Pro 的 backend/src/modules/agent/agent.controller.ts 为 JWT 聊天入口，当前将请求标为 web，按账号和 dto.sessionId 生成服务端会话键。
- dto/chat.dto.ts 只有 message 和 sessionId。
- agent.service.ts 的 AgentChatResult 没有终端控制字段。
- session-memory.service.ts 已有历史、确认和澄清槽位。clear(sessionId) 并未清理全部确认与瞬时选择，需要针对退出补齐。
- 网关 aura.py 是同步文字流 provider，通过 httpx 请求 Aura，当前仅转发 message/sessionId 并解读 reply/outcome/speak。
- speaker-device.py 的 _watch 在播放完成后根据 follow_up 重新开启监听。这里缺少当前会话已结束的优先分支。
- 上游 core/gateway/settings.py 支持格式校验和原子 JSON 写入；control.settings_action 支持 set_speaker_wake_words；xiaoai/server.py 支持 reload。
- 当前设置操作先保存再重载，且允许跳过不支持的词。语音设置应增加事务性候选验证和回退。
- 现有退出词入口 core/handle/intentHandler.py 使用完全匹配。直接扩大成包含“关闭”的子串匹配会干扰家居控制。

## 3. 建议用户交互与默认值

下列默认值待评审确认，用户尚未逐项指定。

- 明确的“退下／结束对话”结束整轮，结束确认默认一声短提示音。结束提示不提唤醒名字，避免播放自己的名字再次触发。
- 刚唤醒后说“没什么”可结束。在挂起设备操作确认时，“不用了”优先取消该请求。“不用关灯，帮我开窗帘”继续处理后半句。
- 改词时询问替换还是新增。只有用户明确要求替换，才替换现有名字；无明确模式时继续澄清。
- 候选词和修改模式在执行前复述确认。英文自造词需要确认拼写，不能从一次 ASR 结果直接猜定 Nixx 等拼法。
- 设置确认建议 60 秒过期。重试保持同一个操作编号。该时限为建议值。
- 首版适配当前单音箱部署，同时明确设置影响当前网关的共享词表。识别到多音箱共享且用户只想改一台时，应明确提示范围或实现设备级词表后再执行。

## 4. 建议架构与信任边界

```text
音箱 Client → 网关 ASR → Aura 意图和上下文
                            ↓ 响应携带结构化 terminalActions
音箱播放／待机 ← 网关执行器 ← 类型、设备、会话与能力校验
                            ↓ 执行回执
                       Aura 更新确认状态
```

网关已有出站聊天请求，建议利用其响应传回控制意图，避免新增可公开访问的网关管理入口。设置执行在网关内部复用现有识别器和持久化逻辑。

设备编号和能力字段不能单凭请求自报就成为授权依据。评审需明确绑定机制。首个单实例版本可以评估使用受限的服务端配置绑定 JWT 账号、网关和音箱；若复用现有设备注册机制更合适，应优先复用。认证方式与存储位置尚待确定，不能把普通 web 客户端提交 speakerId 当成可信音箱身份。

## 5. 建议接口契约

以下 JSON 为设计样例。具体类型、字段命名和现有验证管线的兼容性需评审确认。

### 5.1 语音请求上下文

在现有 POST /api/v1/agent/chat 中增加可选 voiceContext，旧客户端省略时行为兼容。

```json
{
  "message": "把你的唤醒词改成小艺小艺",
  "sessionId": "oh2p:conversation-uuid",
  "voiceContext": {
    "protocolVersion": 1,
    "gatewayId": "configured-gateway-id",
    "speakerId": "configured-speaker-id",
    "conversationId": "conversation-uuid",
    "turnId": "turn-uuid",
    "requestId": "request-uuid",
    "capabilities": ["end_conversation", "set_wake_words"]
  }
}
```

gatewayId/speakerId 必须与认证绑定一致。conversationId 在重新唤醒后变化，turnId 标识单次用户发言，requestId 在网络重试时保持一致。沿用服务端当前按账号隔离会话键的机制。

### 5.2 Aura 返回控制意图

保留 AgentChatResult 现有字段，增加可选 terminalActions。

```json
{
  "reply": "",
  "speak": false,
  "terminalActions": [{
    "actionId": "action-uuid",
    "type": "set_wake_words",
    "speakerId": "configured-speaker-id",
    "conversationId": "conversation-uuid",
    "turnId": "turn-uuid",
    "expectedSettingsVersion": 4,
    "parameters": {"mode": "replace", "words": ["小艺小艺"]}
  }]
}
```

样例省略原有其他必需结果字段。新客户端应允许一次响应没有 terminalActions。旧网关不能因为 speak=false、空 reply 就把“等待终端执行”错误转换成设备控制成功提示音。新网关必须优先处理控制动作和实际回执，再走普通回复分支。

end_conversation 使用相同 envelope，parameters 可包含 acknowledgement="earcon"。有效结束指令到达时立即关闭当前续听资格，提示音由专用结束流程播放。

set_wake_words 的 type 只应在确认完成后返回。Aura 的工具／意图层应输出类型化结果，执行器仅接受允许的类型与参数，不能执行任意 shell 或信任回复文本中的标记。

### 5.3 终端回执

建议增加 POST /api/v1/agent/voice/action-results，复用认证并校验原动作归属。端点名称待评审。

```json
{
  "actionId": "action-uuid",
  "conversationId": "conversation-uuid",
  "status": "applied",
  "settingsVersion": 5,
  "effectiveWakeWords": ["小艺小艺"]
}
```

失败状态建议包含 rejected/failed/stale，错误码可包括 unsupported_word、scope_mismatch、version_conflict、expired、persist_failed。重复回执返回相同语义，不能重复执行家居工具。网络未确认时保持 pending，不能给用户播报 Aura 已确认成功。

网关已经本地成功应用但回执暂时失败时，可以准确播报“本机已改好”，后台以同一 actionId 重报。回执接口不自动发起新的 LLM 对话，避免回执循环和额外家居操作。

## 6. 网关结束状态机与并发

建议在设备状态机中增加会话代次 generation 和 closing 标志。所有 listen、LLM 返回、播放任务和控制动作关联捕获到的代次。

| 事件 | 预期动作 |
| --- | --- |
| 有效唤醒 | 创建新会话标识及代次，打开当前会话的续听资格 |
| 普通回复结束 | 仅在代次有效、未 closing、follow_up 开启时续听 |
| 明确结束 | 同步设置 closing 并递增代次，使旧异步结果立即失效，然后停止旧播放和后端输出 |
| 结束确认完成 | 清空麦克风缓存并进入 idle，关闭普通 ASR 投递 |
| 新唤醒到达 closing 期间 | 新唤醒取得新代次，取消旧结束提示，旧清理任务不得关闭新会话 |
| HTTP 结果晚到 | 代次或会话不符时丢弃，禁止播放和执行设置 |
| 音箱断线 | 取消该设备任务，清理 pending，重连从 idle 开始 |

不能仅把 follow_up 配置永久改为 false，否则后续所有会话的连续对话也会关闭。不能仅在看到“退下”文字时关一次麦克风，因为 _watch 和插话任务仍可能重新打开。

同步 provider 在工作线程运行。它应把类型化控制事件安全投递到主 asyncio loop，通过受控回调或队列交给设备状态机。所有权是实例级，禁止全局“最后一次控制动作”变量。退出确认和普通回复需要明确的播放入口，避免已关闭的输出通道阻止结束提示。

当前旧 provider 的同步 HTTP 请求可能无法立即取消。应立即停止其结果生效；已经发到 Aura 的设备控制若仍在执行，不能声称随退出自动撤回。

## 7. 唤醒词修改的一致性

建议抽出一个可复用的网关设置服务，由页面和语音调用共同使用。

1. 校验身份、设备范围、会话代次、确认时效、动作去重和 expectedSettingsVersion。
2. 串行化设置更新，读取当前版本；格式校验后在工作线程构建候选 Spotter。
3. 要求所有候选词均可转换，且有效词表非空。失败时不保存、不替换。
4. 再次核对会话是否仍有效、版本是否仍匹配，写入词表、版本与动作记录，然后在事件循环替换识别器。
5. 运行时替换失败时恢复旧配置和识别器，并记录明确失败。旧识别器仍被线程使用时不得提前销毁。
6. 成功后返回实际词表和设置版本，再播报结果并发送回执。

磁盘写入与内存替换无法做到进程崩溃下的单个原子操作。应明确恢复规则——重启以持久化的最后有效配置为准，按 actionId 查询已经应用的结果；回执丢失后重试不能再次增加别名或错误覆盖后续设置。

gateway_settings.json 已优先于 YAML 生效。不要把页面和语音分别写入不同配置来源。若需要多音箱独立识别器，应在实现前调整范围与数据结构。

## 8. Aura 会话和语义处理

明确结束的本地匹配应基于完整语句和可解释的语法规则，处理“不要退下”“他说了退下”“先别结束，我还有问题”。包含设备动作的复合句需要交给 Aura 结合上下文处理。

Aura 结束当前会话时，清理短期历史、确认槽位、规则澄清、瞬时选择和语音设置确认。要检查这些槽位的实际所有者与清理 API，不能只调用当前 clear() 就认为全部清理。

用户在“确认关灯”时说“不用了”，默认取消该请求；用户说“不用了，你退下吧”则取消请求并结束整轮。新唤醒创建新 conversationId，旧确认不能继承。长期习惯和持久记忆保持各自的生命周期。

本地结束在 Aura 离线时仍可使音箱回到待机。Aura 未确认清理时应使用新 conversationId 隔离下一轮，并在可恢复后补报旧会话结束。

## 9. 建议代码修改范围

| 文件或模块 | 计划修改 |
| --- | --- |
| Pro chat.dto.ts / agent.controller.ts | 可选终端上下文、验证、可信来源和兼容处理 |
| Pro agent.service.ts / AgentChatResult | 类型化终端意图输出，与普通设备结果区分 |
| Pro session-memory.service.ts | 语音设置 pending、过期和按会话完整清理；尽量复用现有确认机制 |
| Pro 终端动作回执处理 | 归属、去重、结果确认；具体放现有 agent 模块还是独立 service 待评审 |
| 网关 aura.py | 保留结构化结果并安全交给 loop，附终端上下文、回传 action result |
| 网关 speaker-device.py | 结束状态机、代次校验、队列清理、一次性结束确认、阻止续听 |
| 网关 server.py | 实例绑定、新唤醒与 closing 的协调、设备范围 |
| 网关设置与识别器管理 | 候选验证、版本与去重、原子持久化、失败恢复、页面复用 |

当前 AEC 和 PCM32 改动需要一并保留。优先在自研适配目录维护覆盖文件，避免只改本地上游却没有进入镜像或挂载。

## 10. 分阶段交付与验证

### 阶段一，结束对话

完成明确退出语句、结束状态机、新唤醒、新会话标识与迟到结果隔离。先在本地和测试实例验证，再做一台音箱联调。交付时确认 follow_up 仍可用于下一轮。

### 阶段二，终端控制协议

完成可选请求上下文、响应动作、可信绑定、执行回执与去重。验证旧 web 客户端和旧网关不会收到无法处理的控制结果；未协商相应能力的客户端不下发动作。

### 阶段三，语音设置

完成多轮候选询问、替换／新增确认、模型预验证、事务恢复、实际回执及重启持久化。最后加入上下文结束语与设置取消的组合场景。

### 必须覆盖的回归与实机验收

| 用例 | 通过条件 |
| --- | --- |
| 唤醒后“没什么” | 一次结束确认，随后闲聊不进入 ASR／Aura |
| 讲长回答时“退下” | 旧播放停止，旧音频不复活，退出后不自动续听 |
| 退出后再次唤醒 | 正常响应，下一轮仍有连续对话 |
| 退出与 _watch／barge-in 同时发生 | 只有新有效会话可以重新开始监听 |
| 退出时 HTTP 仍运行 | 晚到回复和设置动作均被旧代次过滤 |
| “不要退下”“不用关灯，开窗帘” | 保持正确语义，禁止误结束 |
| 完整设置流程与明确拼写 | 实际词表等于确认内容，成功后再播报 |
| 模型不支持、空词表、写入失败、重载失败 | 原唤醒能力保留，失败真实可见 |
| 同一 action 重试、重启后重试 | 返回已有结果，禁止二次应用 |
| 设置期间退出／过期／新会话 | 旧确认和晚到设置无效 |
| 页面和语音并发修改 | 版本冲突可检测，避免无声覆盖 |
| 多账号／多音箱上下文 | 拒绝错误归属，明确共享词表范围 |
| 普通问答、提示音、ASR、插话 | 保持可用，长播报无自触发停播 |

Pro 后端按 package.json 运行 npm run build，并运行受影响的 Agent、session 和新增协议专项测试。网关使用现有测试工具和针对状态机竞争条件的回归，保留 check_barge.py 的真实采音回归。实机验收记录输入句、预期、实际、容器日志和版本。

## 11. 部署与回退

评审阶段仅形成意见。开发和部署分别以用户后续指令为准。跨仓库接手先重读工程规则和状态。生产更新遵守 Pro 的物理数据库备份与镜像发布流程，具体执行前复核当前规则。

网关更新前保存配置、动作记录和完整容器挂载清单。Pro 与网关采用能力协商，先部署向后兼容的 Pro，再部署新版网关。网关回退时检查新设置文件对旧版本的可读性，保留可用词表。Pro 回退前确认旧版本忽略新增字段的行为。

不要用此功能的清理动作删除原厂槽位、固件备份或早期稳定容器。

## 12. 请 Claude Code 重点评审

1. 按现有代码逐项核实基线，有无遗漏已存在的终端协议、确认机制或退出控制。
2. 结构化控制放在 AgentChatResult 是否合适，有无更小且兼容的实现方式。
3. JWT 到网关、音箱的可信绑定怎样落地，是否可以复用现有注册和权限机制。
4. 同步 provider 与 asyncio loop 的桥接是否可靠，退出和新唤醒的竞争条件是否完整。
5. 设置持久化、热重载、回执及重试在崩溃情况下是否一致。
6. 共享词表范围、退出语义、确认时限和结束提示这些建议默认值是否合理。
7. 挂起确认与长期记忆的清理边界，已发设备动作的取消边界是否准确。
8. 旧客户端兼容、部署顺序、回退以及测试是否覆盖真实故障。

请给出按严重程度排序的问题、对应文件与代码证据、建议修订和可以开始开发的条件。区分阻断缺陷与可选改进。评审可以否定或简化本方案，避免为了遵循本文引入不必要的新组件。

## 13. 可直接交给 Claude Code 的评审提示词

请先评审本方案，核对实际源码，输出问题和修订建议。

主方案文件为 `/Users/24k/Gemini_Projects/AI_Speaker/Aura_Grid_OH2P_语音控制开发评审方案_2026-11-19.md`。

背景材料为同目录 `Aura_Grid_OH2P_语音设置与会话结束调研_2026-11-19.md` 和 `Aura_Grid_OH2P_实机开发归档_2026-11-19.md`，后者第 8、9 节记录了插话、PCM 格式及当前部署差异。

源码为 `/Users/24k/Gemini_Projects/Aura-Grid-Pro`、`/Users/24k/Gemini_Projects/Aura_Voice_Assistant/oh2p-gateway` 和 `/Users/24k/Gemini_Projects/AI_Speaker/zongzhu-bot`。请先读适用的 AGENTS.md、GEMINI.md 并核查工作树。

本次任务为只读评审。请重点检查终端控制契约、会话结束与迟到回调、原子改词与回退、身份和多设备范围、向后兼容、测试与上线顺序。给出 P0/P1/P2 问题、代码依据和可执行修订。生产部署与代码实现待后续指令。
