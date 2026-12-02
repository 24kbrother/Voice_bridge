# Aura Grid × Xiaomi OH2P 实机开发归档

记录时间：2026 年 11 月 18 日晚至 11 月 19 日凌晨（北京时间）  
设备：Xiaomi 智能音箱 Pro，型号 OH2P，局域网地址 `10.0.0.68`  
网关与 Aura Grid Pro 所在服务器：`10.0.0.7`

## 1. 目标与交付状态

目标是让 OH2P 只接电源和 Wi-Fi，听到自定义唤醒词后应答，把语音指令交给现有 Aura Grid AI 管家处理，再从 OH2P 播放结果。音箱日常使用无需连接 Mac。这里的“独立运行”指音箱不依赖 Mac 或其他有线外设，仍依赖局域网内的常开服务器。

实机已经跑通自定义唤醒、语音指令、管家回复和连续对话。音箱从补丁槽位 `boot0` 启动，原厂 `1.62.2` 槽位 `boot1` 已实际启动过。设备控制在 Aura Grid 日志中有成功记录，包括书柜灯等指令。后续将简单成功播报改成短提示音。提示音分支和音频文件在服务器侧通过了验证，部署后也有真实对话和续听日志。对话中没有单独记录每个提示音的现场听感。

当前唤醒词为 **尼克斯、Nixx、嘿尼克斯**，三项同时启用，模型加载和音箱重连已确认，现场唤醒效果待用户测试。此前已从「你好米洛」切换到「小艺小艺」，再切换为当前三项。连续对话的等待窗口是 **10 秒**，从播报结束并进入下一轮监听时开始计算。

## 2. 最终架构和职责

```text
OH2P 10.0.0.68（麦克风、扬声器、开机自启 Client）
  │  Wi-Fi / WebSocket，ws://10.0.0.7:4399，设备令牌
  ▼
10.0.0.7 的 oh2p-aura-gateway 容器
  │  本地 KWS 找唤醒词 → 本地 VAD 判断语音边界 → 本地 ASR 转写
  │  POST http://10.0.0.7:8125/api/v1/agent/chat，Aura Grid 登录令牌
  ▼
同一台服务器上的 Aura Grid AI 管家
  │  理解文字、调用设备工具、返回 reply / outcome / speak 等字段
  ▼
网关决定播报或提示音 → 音频经局域网发回 OH2P
```

- **OH2P**：保留小米的 Linux 和音频服务。补丁打开 SSH 和开机钩子。开机脚本启动客户端，客户端处理音箱端音频采集、回传和播放。
- **网关**：宗主项目的常驻后端，由本次部署新增为独立 Docker 容器。待机时用关键词识别（KWS）检测唤醒词。唤醒后使用 Silero VAD 检测语音边界，使用 Sherpa X-ASR 做转写。网关还管播报队列、回声等待、连续对话和超时。
- **Aura Grid AI 管家**：接收文字，拥有实际会话和设备权限，负责理解、工具调用以及返回执行状态。网关把宗主原来的 Bot 接入换成 Aura Grid 的现有聊天接口。
- **声音输出**：普通文字回复走 Edge TTS 在线合成。简单成功的「叮」从网关本地读取，不调用 TTS。OH2P 到网关的音频传输、唤醒检测和 ASR 都在局域网链路内。完整系统是否依赖外部服务还取决于在线 TTS 和 Aura Grid 自己配置的模型。

## 3. 探测和开发时间线

### 3.1 确定机型和固件

首份实施指南同时看了 Open-XiaoAI、XiaoAI Agent 和宗主项目。最终选宗主的 OH2P 音箱链路，因为上游公开验证了 OH2P `1.62.2`、独立唤醒称呼和音箱回放。XiaoAI Agent 的已验证版本也是 `1.62.2`，但它的端侧 Agent 架构与本次接现有 Aura Grid 的目标不同。

小米音箱 App 首次显示当前 `1.60.3`。固件升级页一度也显示目标 `1.60.3` 稳定版，按过升级后页面仍显示同一版本。公开问题里有人提到 OH2P `1.60.3`，未找到该版成功刷入并运行宗主的明确记录，附近版本的编译失败也不能用于判定这台设备。

随后按宗主文档所述查询小米 OTA 接口。以这台设备和 `1.60.3` 为条件，接口返回目标 `1.62.2`、下载地址和校验值。原厂包从小米 CDN 下载并校验。用户后来解绑音箱，重新添加到家庭，App 显示当前已是 `1.62.2`。可确认的是重新添加后版本显示变了，没证据证明解绑本身触发了升级。

### 3.2 USB 原型走偏及其价值

Mac 把正常启动的音箱识别为 `智能音箱 Pro-9248`，音频输入和输出均为两声道、48 kHz。曾据此做过 Python 桥接和 Chrome 语音试验。桥接先要求手动粘 JWT，随后换成用正常账号登录获取令牌。浏览器能收到声音，但初版在关键词未命中时没有显示转写，用户看到的一直是「等待唤醒」。后来补了转写显示、同音词和模拟验证。

这一阶段只证明了部分音频能力和管家接口可用，无法满足音箱离开 Mac 工作的目标。后来回到宗主的设备改造路线。USB 数据线在最终方案里用于安装和维护。旧原型位于 `/Users/24k/Gemini_Projects/Aura_Voice_Assistant/oh2p-usb/`，现网语音链路不经过它。

### 3.3 准备镜像与备份

1. 在 Apple Silicon Mac 上取得宗主仓库，工作提交为 `b91d7e2`。安装 SquashFS、libusb、libusb-compat 和隔离环境里的 PyUSB。晶晨 macOS `update` 工具下载后与宗主 README 公布的 SHA-256 比对。
2. 使用宗主脚本生成 `1.62.2` 补丁 rootfs。脚本校验原厂包的 CRC32、MD5 和补丁后的文件差异。差异核对为 8 个预期文件，补丁镜像大小 32,047,104 字节，小于系统分区容量。
3. 首次重新上电，由 Mac 捕获 Amlogic USB 维护模式。只读备份 `bootloader`、`tpl`、`boot0`、`boot1`、`system0`、`system1` 六个分区并保存校验文件。这批备份不包含 `/data`。
4. 用官方包中的内核和 rootfs 分别对照两个槽位。槽位 1 两项都与官方 `1.62.2` 一致，选槽位 0 写入匹配的官方内核和补丁 rootfs。两项均经逐字节读回校验后，才保存启动参数为 `boot0`。

原厂固件校验：

- 文件：`mico_all_616cd9d93_1.62.2.bin`
- 大小：37,822,040 字节
- MD5：`bc81f5b40f3db5e9a9d5943616cd9d93`
- SHA-256：`08c6c0c5e7dfd3de59a7e37b4709ad90ab84e8025c799a642730e97ef53c0eba`

### 3.4 首次启动无灯，以及实际走通过的恢复

首次切到 `boot0` 后，用户重新上电，但音箱没灯也没声音。Mac 仍能识别维护模式并执行只读查询。我们的首要动作是保存启动槽位为原厂 `boot1`，保留两边分区，并再次读出 `boot1` 和 `system1`，确认与刷前备份逐字节一致。

上游说明提到，Mac 工具捕获维护模式后，设备会停在维护模式直到重新供电。Open-XiaoAI Issue #124 记录了另一台 OH2P 切回 `boot1` 并重新配网后恢复的情况。那台机器的固件版本和改动不同。XiaoAI Agent Issue #4 则描述 `1.62.2` 刷后 SSH 不通，也不能直接用来解释这次现象。

本机实际恢复步骤是 **先拔 USB 数据线，再拔电，等几秒后只插电源**。原厂槽位亮灯。随后再用 USB 捕获维护模式，只切回已经校验的 `boot0`，无需重写任何镜像。确认启动参数保存后，先拔 USB 再做一次冷启动。音箱发出启动声音，并在局域网出现 `10.0.0.68`。首次无灯的根因没有被独立证实，不过拔掉 USB 冷启动成功，排除了补丁槽位完全无法启动的判断。

**以后遇到同类现象**：先确定 USB 工具当前是否仍在写入。写入未完成时保持供电和连接。写入完成后才冷启动。若仍无声无灯，从能否重新捕获维护模式开始判断，优先用已经核实的原厂槽位恢复。原厂有启动灯效但 App 离线时，再查 Wi-Fi 或重新配网。

### 3.5 装客户端和部署常驻网关

补丁槽位冷启动后，Mac 能连接 SSH。第一次认证失败，随后显式使用密码认证成功。读取设备信息确认机型 OH2P、固件 `1.62.2`、启动槽位 `boot0`。

用宗主安装脚本写入并校验：

- `/data/open-xiaoai/client`：音箱客户端。
- `/data/open-xiaoai/server.txt`：`ws://10.0.0.7:4399`。
- `/data/open-xiaoai/token.txt`：该客户端的设备令牌，文件权限为 `600`。
- `/data/init.sh`：开机启动，并在客户端退出后尝试拉起。

在 Aura Grid Pro 服务器 `10.0.0.7` 上部署独立的 `oh2p-aura-gateway` 容器。镜像按宗主的 Dockerfile 构建，依赖安装和解包耗时数分钟。首次等待镜像的任务比构建更早超时，镜像生成后重新启动部署流程即可。KWS 和 ASR 模型提前单独下载，避免等待镜像构建后才下载。容器启动后日志确认识别器加载了「你好米洛」，`10.0.0.68` 通过 Wi-Fi 接入，并持续送来麦克风音频。

Aura Grid 的 HTTP 接口使用正常账号鉴权。用户在终端输入账号密码，登录脚本从 Aura Grid 登录端点获得 JWT 并以受限权限保存。服务端以令牌访问 `/api/v1/agent/ping` 返回 200。网关内真实调用管家获得「语音网关已连通」的回复，唤醒应答「在」也能从 TTS 合成。随后用户在实机上确认了对话。

### 3.6 连续对话和提示音

- **只能说一轮**：原版宗主的音箱状态机在播报完回到待机。本次在 `SpeakerDevice._watch()` 里新增 `gateway.xiaoai.follow_up` 开关。播报结束且播放队列清空后，调用原有监听入口，沿用回声等待和 10 秒的监听超时。模拟状态机测试验证了续听和超时，用户随后确认实机连续对话成功。
- **每次读兜底句**：对照两个容器的日志，书柜灯等控制已经成功。Aura Grid 会给简单操作返回 `outcome=success`、空 `reply` 或明确的无需播报标记。旧适配器把空文本补成了「请在 Aura Grid 查看执行结果」。新适配器只对明确成功且无需文字播报的结果使用约 0.22 秒的本地提示音。失败、部分完成、被拦截和有内容的回答保留语音。提示音沿用原播放流程，因此结束后也会自动续听。

## 4. 唤醒词学习笔记

网关使用 Sherpa-ONNX 的关键词识别。宗主部署脚本从 `coderzc/open-xiaoai-bridge` 的模型发布包取出 `encoder.onnx`、`decoder.onnx`、`joiner.onnx`、`tokens.txt` 和 `bpe.model`。现场 ONNX 元数据标注了 `model_author: k2-fsa` 和 `model_type: zipformer`。公开发布页没有明确说明这份权重的原始训练数据和确切版本。

模型是预训练的。我们提供的词是运行时配置，不需要录音训练。现场实测的词表转换包括：

```text
你 好 米 洛 @你好米洛
小 艺 小 艺 @小艺小艺
▁HE Y ▁MI LO @hey_milo
```

管理接口允许最多 10 项，每项最多 20 个字符。支持汉字、英文字母、数字和词内空格。最终还要过模型词表检查。能加载仅表明模型可接受该词的表示，喊得远不远、会不会误触发需要在使用场景中验证。若设置「小艺小艺」，附近支持同一唤醒词的设备可能同时响应。

网关读取唤醒词时，优先采用 `state/data/gateway_settings.json` 中的 `speaker_wake_words`，其次采用 `state/data/.config.yaml` 的 `gateway.xiaoai.wake_words`，最后用上游默认值。宗主管理接口支持即时重载，当前部署只映射了音箱接入端口。可以通过服务器侧操作改词，改动不涉及音箱固件。

## 5. 接手和定位问题

| 项目 | 位置或状态 |
| --- | --- |
| 原始实施指南 | `/Users/24k/Gemini_Projects/AI_Speaker/Aura_Grid_OH2P_开发实施指南.md` |
| Mac 上的宗主源码 | `/Users/24k/Gemini_Projects/AI_Speaker/zongzhu-bot`，提交 `b91d7e2` |
| 原厂固件 | `/Users/24k/Gemini_Projects/AI_Speaker/firmware/mico_all_616cd9d93_1.62.2.bin` |
| 备份及校验 | 宗主目录下 `zongzhu-speaker/work/backup-oh2p-1.62.2/` |
| 补丁镜像及读回记录 | 宗主目录下 `zongzhu-speaker/work/build/` |
| 网关适配源文件 | `/Users/24k/Gemini_Projects/Aura_Voice_Assistant/oh2p-gateway/` |
| 连续对话源文件 | 宗主目录下 `xiaozhi-esp32-server/main/xiaozhi-server/core/gateway/xiaoai/device.py` |
| 服务器部署根目录 | `root@10.0.0.7:/opt/oh2p-aura-gateway/` |
| 当前网关镜像和容器 | `oh2p-aura-gateway:b91d7e2`，容器名 `oh2p-aura-gateway`，重启策略 `unless-stopped` |
| 当前容器覆盖文件 | `aura-earcon.py`、`speaker-device.py`、`speaker-edge.py`、`success.mp3` |
| 网关配置 | 服务器部署目录下 `state/data/.config.yaml` |
| Aura Grid JWT | 服务器部署目录下 `state/private/aura-grid-token` |
| 音箱设备令牌 | 服务器部署目录下 `state/private/open-xiaoai-token.txt`，音箱副本见 §3.5 |
| 音箱 root 密码 | Mac 上宗主目录下 `zongzhu-speaker/work/ssh-password`，仅本机保存 |

部署的区别在于，当前容器把这些覆盖文件挂到了对应的 Python 模块位置。以后如果重建容器，需要保留四个挂载和 `state:/zongzhu`，否则会回到上游默认行为。服务器目前保留了之前的容器作为软件回退点。音箱固件回退用原厂槽位，网关功能回退用旧容器，两者属于不同故障域。

检查现场状态：

```bash
ssh root@10.0.0.7 'docker ps --filter name=oh2p-aura-gateway'
ssh root@10.0.0.7 'docker logs --since 10m oh2p-aura-gateway'
ssh root@10.0.0.7 'docker logs --since 10m aura-grid-pro'
```

- **网关没收到音频**：先看是否有「小米音箱已连接」。如果没有，查音箱 IP、`4399`、客户端日志和设备令牌。
- **有音频但叫不醒**：看服务器启动日志实际加载了哪个词、有没有模型跳过记录，再检查叫唤现场。
- **有唤醒但指令没执行**：看 ASR 文本、网关的 Aura Grid 调用结果和 `aura-grid-pro` 的执行日志。
- **管家令牌过期**：在 Mac 终端执行 `ssh -t root@10.0.0.7 python3 /opt/oh2p-aura-gateway/login.py`，用正常 Aura Grid 账号重新登录。适配器每次请求读取令牌文件。
- **回复太啰嗦或没播报**：先看 Aura Grid 返回是否带内容，再查网关的提示音分支及 TTS 日志。
- **续听异常**：检查有效配置是否仍有 `follow_up: true`，以及日志里是否出现「音箱播报结束，继续听下一句」。

后续开发可从这个已运行的基线继续。优先考虑给 Aura Grid 增加清晰的音箱管理入口，显式展示网关状态、当前唤醒词和续听时间。部署侧可把当前容器启动参数固化到版本化的 Compose 配置，并梳理语音入口的账号归属与令牌续期。当前网关使用登录账号的权限，改变家庭内能听到的话时也应考虑这个权限边界。

## 6. 参考资料

- [宗主项目与音箱端安装和恢复说明](https://github.com/Liu-zhongxian/zongzhu-bot/blob/main/zongzhu-speaker/README.md)
- [宗主 Docker 部署说明](https://github.com/Liu-zhongxian/zongzhu-bot/blob/main/deploy/docker/README.md)
- [Open-XiaoAI 中提到 OH2P 1.60.3 的讨论](https://github.com/idootop/open-xiaoai/issues/126)
- [Open-XiaoAI 回到原厂槽位的案例](https://github.com/idootop/open-xiaoai/issues/124)
- [XiaoAI Agent 的 OH2P 1.62.2 构建与排障记录](https://github.com/stevenjoezhang/xiaoai-agent/blob/main/deploy/OH2P_1.62.2_BUILD_NOTES.md)
- [XiaoAI Agent 同版本 SSH 问题](https://github.com/stevenjoezhang/xiaoai-agent/issues/4)
- [唤醒词模型文件发布页](https://github.com/coderzc/open-xiaoai-bridge/releases/tag/vad-kws-asr-models)
- [Sherpa-ONNX 预训练关键词模型文档](https://k2-fsa.github.io/sherpa/onnx/kws/pretrained_models/)


## 7. 同晚追加记录——商用核查与唤醒词切换

记录日期为 2026 年 11 月 19 日凌晨（北京时间）。本节补充首次归档后的同一会话工作。

### 7.1 二次开发和商业化方向

用户希望利用成熟小爱音箱降低自研 ESP32-S3 硬件的投入，以自研 Aura Grid AI 管家为核心，为 C 端用户提供小规模定制和音箱改造服务。当前属于产品方向讨论，尚未完成商业交付授权审查。

本次核查的来源链为宗主 zongzhu-bot → Open-XiaoAI 客户端和固件补丁。宗主说明客户端取自 coderzc/open-xiaoai 的 `14e1034`，本地宗主工作基线为 `b91d7e2`。

- 宗主根目录 LICENSE、本地 xiaozhi-esp32-server/LICENSE 及 LICENSE.open-xiaoai 均为 MIT 文本。MIT 覆盖的代码允许商业使用、修改和分发，分发时需保留相应版权及许可声明。
- Open-XiaoAI 同时存在 MIT LICENSE 与限制商业服务的 agreement.md。实际使用的 coderzc/open-xiaoai `14e1034` 也包含该协议。两份文件存在授权表述冲突，其效力和适用范围需结合实际使用方式进一步判断。当前不能确认整套链路已取得完整商用许可。
- 如继续沿用相关客户端或补丁，可向相关权利人取得覆盖商业部署、收费改造、修改与分发的书面许可或澄清。宗主的授权无法自动解决其他权利人的授权问题。
- 独立实现相同功能有可行性。中国大陆《计算机软件保护条例》第六条明确，保护不延及思想、处理过程、操作方法和数学概念。参考通用架构后独立实现，与逐行翻译、换名或复制详细实现，在授权判断上存在区别。继续安装上游 Client、补丁或二进制的部分仍需核查授权。
- 收费 DIY、用户自带设备和小规模经营均不能单独证明授权充分。淘宝已有同类商品也不能证明其具体实现已获许可。
- 当前仍待核实的部分包括小米固件及分发条件、实际解锁步骤是否涉及著作权法规定的技术措施、具体 KWS/ASR 模型权重许可，以及 Microsoft Edge 在线 TTS 的商业服务使用条件。未作整套依赖审计或最终法律结论。

核查资料：

- 宗主许可：https://github.com/Liu-zhongxian/zongzhu-bot/blob/main/LICENSE
- 上游许可：https://github.com/idootop/open-xiaoai/blob/main/LICENSE
- 上游用户协议：https://github.com/idootop/open-xiaoai/blob/main/agreement.md
- 实际 fork 对应协议：https://github.com/coderzc/open-xiaoai/blob/14e1034/agreement.md
- 模型发布：https://github.com/coderzc/open-xiaoai-bridge/releases/tag/vad-kws-asr-models
- 软件保护条例：https://xzfg.moj.gov.cn/front/law/detail?LawID=581
- 著作权法：https://www.ncac.gov.cn/xxfb/flfg/flfg_532/202103/t20210309_50530.html

### 7.2 唤醒词配置变更

1. 将服务器持久化配置的 `gateway.xiaoai.wake_words` 从 `[你好米洛]` 改为 `[小艺小艺]`，重启网关。日志确认「音箱唤醒词：小艺小艺」，设备 `10.0.0.68` 重新连接并传入麦克风音频。未收到用户对该词现场效果的明确反馈。
2. 根据用户要求，将唤醒词改为三项同时启用：`[尼克斯, Nixx, 嘿尼克斯]`。「嘿，尼克斯」配置时去掉标点，使用「嘿尼克斯」。
3. 修改前在实际容器中运行原有 `keyword_lines` 和 `Spotter`，三项均通过转换并成功创建识别器，skipped 为空。
4. 重启后日志确认「音箱唤醒词：尼克斯、Nixx、嘿尼克斯」，音箱重新连接并传入音频。现场准确率、远场效果和误唤醒率仍待测试。

实际模型转换结果：

```text
尼 克 斯 @尼克斯
▁ N I X X @nixx
嘿 尼 克 斯 @嘿尼克斯
```

Nixx 的拼写可加载不代表一定能匹配预期英文读音。三项并行适合体验测试，但「嘿尼克斯」包含「尼克斯」，长句可能由短词触发。要比较各词准确率，应逐项单独启用。连续对话窗口中直接说话也可能获得回复，测试唤醒需等音箱回到待机。

### 7.3 当前配置及回退位置

- 实际配置在服务器 `root@10.0.0.7:/opt/oh2p-aura-gateway/state/data/.config.yaml`。
- 容器内对应 `/zongzhu/data/.config.yaml`。
- 核查时服务器持久化目录没有 `gateway_settings.json`，本次直接修改 YAML。
- 切到小艺小艺之前的配置备份为同目录 `.config.yaml.before-xiaoyixiaoyi`，其中唤醒词为你好米洛。
- 切到 Nixx 三词之前的备份为同目录 `.config.yaml.before-nixx`，其中唤醒词为小艺小艺。
- 当前变更已保存到服务器持久化配置。Mac 的 `Aura_Voice_Assistant/oh2p-gateway/configure.py` 仍含最初的你好米洛设置，重新运行该初始化脚本前需检查，避免覆盖现网唤醒词。
- 本次修改后通过 `docker restart oh2p-aura-gateway` 生效。归档记录的三词状态以本次日志验证时为准。


## 8. 自然插话开发——网关全双工链路

用户反馈连续对话中必须等播报完成才能说下一句，并明确选择「直接说话就打断」。原有实现只在 listening 状态向后端发送语音，speaking 时仅继续检测唤醒词，因此普通说话无法打断。

本次在独立 Docker 网关实现自然插话，音箱 Client 沿用原版。复用 Client 的四声道录音（前三声道为麦克风、第四声道为硬件播放参考）和 stop_play 命令。

- 新增 SpeexDSP 回声消除和残余回声抑制，处理后的音频进入唤醒词识别与 ASR。
- 复用现有 Silero ONNX session，为插话检测维护独立的 recurrent state 和 context。
- 持续检测到较高置信度的人声且残余音量满足条件时，直接执行后端 abort、清理播放队列、停止音箱播放，并开启新一轮监听。
- 保留约 320 ms 的检测前音频及停止播放过程中的输入，避免丢掉插话开头。
- 阻止被取消回复的晚到音频重新进入播放队列，新 STT 到来后解除屏蔽。
- 使用从播放参考声道检测到实际出声起计算的 0.8 秒播报起始保护，以及约 160 ms 的连续人声条件，减少回声误触发。该初始参数需要结合实机体验调整。

### 8.1 文件和部署

本地改动在 `/Users/24k/Gemini_Projects/Aura_Voice_Assistant/oh2p-gateway/`。

- `speaker-device.py` 为连续对话及自然插话状态机。
- `barge-in/barge.py` 为 SpeexDSP ctypes 封装和独立 Silero 插话检测。
- `barge-in/server.py` 将原始四声道录音接入处理链。
- `barge-in/Dockerfile` 基于原镜像增加 libspeexdsp1，并复制 barge.py 和 server.py。
- `barge-in/check_barge.py` 为针对本次回归的离线验证脚本。

服务器镜像改为 `oh2p-aura-gateway:barge-in`，容器名仍为 `oh2p-aura-gateway`。当前设备模块挂载源改为 `/opt/oh2p-aura-gateway/speaker-device-barge.py`，容器内目标仍为 `core/gateway/xiaoai/device.py`。原有 Aura、TTS、提示音及 state 挂载均保留。

持久化配置新增 `gateway.xiaoai.barge_in: true`。配置回退副本为服务器 `state/data/.config.yaml.before-barge-in`。

部署前容器保留为 `oh2p-aura-gateway-before-barge-20261119040532`，名字也记在服务器 `/opt/oh2p-aura-gateway/barge-in/previous-container.txt` 中。回退时停止新容器、恢复旧容器名称及配置备份，再启动旧容器。当前固件和音箱客户端无需回退。

### 8.2 首轮验证与后续发现

离线用生成的语音模拟延迟、多径回声与用户插话。纯回声场景没有触发打断，模拟回声段抑制约 31 dB；叠加用户语音后约 0.2 秒触发。状态机回归验证了 abort 先完成、音箱 stop_play 被调用、晚到音频和 tts start 被阻止。

新网关已启动，日志确认三个唤醒词加载、设备重新连接及「音箱自然插话已开启」。麦克风持续传入。实际房间的自然插话、误触发率及首字完整性仍待用户实测，离线结果不能替代现场验收。


部署后观察到真实会话中的插话检测、abort 和新一轮 ASR 日志。首轮实现的保护时间按 speaking 状态计时，TTS 等待期间可能提前耗尽，因此已改为从硬件播放参考首次出声开始计时并重新部署。检测日志增加 VAD 置信度与音量指标，方便区分人声与回声。真实插话是否符合用户听感仍待确认。


## 9. 修复首轮自然插话的误打断

用户实测反馈笑话只播放约一秒就中止，普通声音也容易打断。对应日志显示，完整文字和 TTS 已生成，随后由新增插话逻辑主动 abort。第一版自然插话未通过现场验收。

### 9.1 实际原因与测量

读取本机 `/etc/asound.conf` 确认 Capture 为 48 kHz、四声道 S32_LE，由 ALSA 转为请求的 16 kHz。现有 Client 请求 16 位时，内部仍采 32 位，再统一执行右移 8 位及限幅。该转换的低 24 位数据假设与本机实测不符。

使用本机并行 dsnoop 采集一段 16 秒的原始 32 位录音，其中播放一段测试语音。在播放段，前三麦克风声道按旧右移 8 位转换时，约 51%–54% 的采样超出 16 位范围，第四播放参考声道约 72% 超出范围。原始右移 16 位后的 RMS 约为麦克风 348–415、播放参考 2034。严重削波使参考信号和真实回声失去线性关系，SpeexDSP 无法有效消除，导致机器人把自己的播报误判为用户插话。

### 9.2 网关侧修复

现有 Client 已支持请求原始 32 位录音。因此在网关协议层把 `start_recording.bits_per_sample` 改为 32，绕开 Client 的旧转换，无需替换设备端二进制。

新增 `barge-in/protocol.py`。网关对麦克风声道右移 13 位，保留约 18 dB 增益与余量；播放参考右移 16 位保持线性。完整处理原生帧和拆分数据包后，仍向其他模块提供四声道 16 位音频。SpeexDSP 在这份无严重削波的数据上消除回声，再送 KWS、ASR 和插话检测。

播报初始保护从硬件参考实际出声起计算，前两秒采用更严格的残余回声条件，之后放宽以接收正常音量插话。

### 9.3 验证及当前部署

- 原始采样缩放、正负值和跨消息拆分帧回归通过。
- 合成多径回声的纯播报未触发，叠加用户语音可触发。
- 本机实录回声离线重放时，无新增人声没有触发打断，选定回声段抑制约 24.8 dB。叠加两档模拟用户语音均触发，首次分别约在插话后 1.06 秒与 0.52 秒。
- 旧音频阻止、abort 和停止播放的状态机回归通过。
- 当前镜像为 `oh2p-aura-gateway:barge-in-pcm32`，容器名仍为 `oh2p-aura-gateway`，`barge_in: true`。
- Dockerfile 现同时复制 `barge.py`、`server.py` 和 `protocol.py`。设备状态机仍使用服务器 `speaker-device-barge.py` 挂载。
- 已确认新网关启动和音箱连接。用户已收到复测请求，完整播报、实际自然插话和远场准确率尚待现场反馈。

稳定的早期回退容器仍为第 8 节记录的 `oh2p-aura-gateway-before-barge-20261119040532`。实验版容器名称带 `barge-first-pass` 和 `barge-pcm16-disabled`，均不作为通过实机验收的版本。


## 10. 语音设置与自然结束对话调研

新增 [语音设置与会话结束调研](Aura_Grid_OH2P_语音设置与会话结束调研_2026-11-19.md)。已核查 Aura Grid 聊天接口、网关 provider、续听状态机、上游唤醒词热重载和退出命令。两个功能可主要在 Aura Grid 后端及网关完成。当前处于调研阶段，尚未修改现网功能。
