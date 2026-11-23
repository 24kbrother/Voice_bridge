# 2026-11-23 悟空语音（Voice_bridge）一键部署改造交接（第一轮 P0 + P1）

## 一、本轮变更摘要

1. **可复现源码构建（P0-1）**：
   - 新增 `deploy/Dockerfile`、`deploy/Dockerfile.dockerignore`、`deploy/build.sh`（不改动 `upstream/` 快照）。
   - 构建时从 `AI_Speaker/zongzhu-bot` 暂存并校验音箱客户端 `client`（SHA-256: `ec2a78a80d3ea71b8df584526a332b1872fc65aecd15f89aaee7b96ccb7101bd`）、`init.sh`、`examples/backend.config.yaml` 以及 `models/snakers4_silero-vad/src/silero_vad/data/silero_vad.onnx`（解决 `upstream/` 快照缺失静态配置文件与 VAD 模型导致的容器重启问题）。
   - 默认构建参数 `PIP_INDEX_URL=https://mirrors.aliyun.com/pypi/simple/`，在 `10.0.0.60` 上构建速度从 ~93 分钟降至 ~6 分钟。
2. **入口与模型下载增强（`deploy/voice_bridge.py`）**：
   - 保留既有 `barge_in: True` 改动。
   - 支持 `VOICE_MODEL_BASE_URL` 环境变量优先走国内高速源（`hf-mirror.com` 兜底，`github.com` 最终兜底），逐文件校验 SHA-256，支持重试。
   - 启动 `serve` 时若 `VOICE_AG_CA_FILE` 为空或对应文件不存在，自动移除环境变量，确保 `ag-ca.crt` 彻底可选、不阻塞容器启动。
3. **两套 Compose 模板（P1）**：
   - `deploy/compose.ag-net.yaml.tpl`：同机 Bridge 模式 AG Pro，接入 `aura-grid-pro_aura-pro-internal` 内部网络。
   - `deploy/compose.host-ag.yaml.tpl`：无内部网络（Host 模式 AG Pro 或异机部署）。
   - 均已移除默认 `18003` HTTP 映射；`4399` 与 `19443` 绑定局域网 IP；挂载整个 `tls/` 目录。
4. **一键部署与更新脚本（P1）**：
   - `deploy/INSTALL_VOICE.sh`：架构门禁（首发仅 `x86_64`）、Docker/Compose 双轨探测、过滤 Docker 网桥后的局域网 IP 选择、端口占用检查、AG Pro 网络与 CA 探测、`openssl` 自动签发自签证书（SAN 含局域网 IP）、模型校验与重试、容器健康等待、打印 10 分钟一次性设置码；重复执行自动进入幂等更新模式并备份 `state/private/`。
   - `deploy/UPDATE_VOICE.sh`：固化在安装目录，更新前对 `state/private/` 做时间戳备份，保留 `state/` 数据与口令。

---

## 二、构建信息与镜像 Digest（P0-1 / P0-2）

- **构建机**：Debian `10.0.0.60`（`Docker 28.3.3`，`buildx`）
- **`linux/amd64` 候选镜像（最新 `v0.1.0-beta2`，含 P2 overlay 改动）**：
  - 本地标签：`voice-bridge:v0.1.0-beta2`
  - Image ID：`sha256:8eac5f5425f7d5c1511f1f896b3a6a69ea3c3cb7373916b329f333400d7d6308`
  - 私有 ACR / GHCR 统一 RepoDigest：`sha256:5c5389c86fce7a70574026a1d7ec30c057f01073e9d9af88534b841655d45f63`
  - *(早期 `v0.1.0-beta1` Digest：`sha256:633b663ee80604401b3434d68552c763fc2509ef72d4bc00bc85746e86e94c19`)*
- **`linux/arm64` 构建与实测状态（P0-3）**：
  - 构建已通过（`10.0.0.60` `shadow-builder`）：
    - 本地标签：`voice-bridge:v0.1.0-beta1-arm64`
    - Image ID：`sha256:2fe3593addb184ec9e6b42d468c6731c9c2afddcfff3beddf724bd0d81a38b7d`
    - Manifest Digest：`sha256:ade971ec03b7b300c3f83be8e37f748f144a0567ec8074bf3bc7bd5f6fb702e3`
  - **支持矩阵结论**：可编译通过，但当前缺少真实 ARM64 Linux 测试设备测量唤醒延迟与 ASR 实时率；遵循决策 Q3，首发**仅支持 `x86_64`（`amd64`）**，ARM64 标为「待实测 / 实验性」，待提供 ARM64 测试机后补充实测数据。

### P0-2 私有仓库推送结果（已完成，未打 `:latest`）

- **已推送的不可变版本标签与 RepoDigest**：
  1. 阿里云私有 ACR：`crpi-z60uur6y0xgl3fgs.cn-chengdu.personal.cr.aliyuncs.com/aura-grid/voice-bridge:v0.1.0-beta2`（及 `v0.1.0-beta1`）
  2. GitHub 私有 GHCR：`ghcr.io/24kbrother/voice-bridge:v0.1.0-beta2`（及 `v0.1.0-beta1`）
  - **`v0.1.0-beta2` 双仓库统一 Digest**：`sha256:5c5389c86fce7a70574026a1d7ec30c057f01073e9d9af88534b841655d45f63`（size: `5334`）

---

## 三、P0-4 模型清单与 `auragrid.cn` 国内加速源（已上传并校验通过）

### 1. X-ASR 语音识别模型（`sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03`，总计约 168 MB）

| 文件名 | 大小 | SHA-256 |
| :--- | :--- | :--- |
| `encoder-epoch-99-avg-1.int8.onnx` | 155 MB | `fe0198b52626f2a1012ebb6d6a7259c5137c4c964f3a524135e353f4687b5d14` |
| `decoder-epoch-99-avg-1.onnx` | 11 MB | `a9fe7c320337e6f510809c028a8accf074d45f42aab852e2d29830babc41a3f9` |
| `joiner-epoch-99-avg-1.int8.onnx` | 2.5 MB | `aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3` |
| `tokens.txt` | 58 KB | `b818a60878b9aae978cbb8ad594acbd403d76d1af2e31ef4197c84e2dbdba27c` |
| `bpe.model` | 117 KB | `f87a38025a5fdd1e4e9591f6a44bb81295097ce0b80df6f4ab9f44e52c64ca5f` |

### 2. KWS 音箱唤醒词模型（`sherpa-onnx-kws-open-xiaoai`，总计约 118 MB，直传 5 个文件免拉 493 MB 压缩包）

| 文件名 | 大小 | SHA-256 |
| :--- | :--- | :--- |
| `encoder.onnx` | 101 MB | `f559f422d970323e0c266aaa3c56cf6d1a3a4bc0c0822124727686c1e43e9447` |
| `decoder.onnx` | 14 MB | `2e3b5ec371f8899ee6acd829fd753ba45772df57a91bdf37cde3136354e7db7d` |
| `joiner.onnx` | 3.1 MB | `1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0` |
| `tokens.txt` | 55 KB | `a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3` |
| `bpe.model` | 240 KB | `bcae393dbc5611be5ffa4c7ae0841558978a5a4f484008cb9dff3a2cc97ebe01` |

### 3. 待批准上传到 `auragrid.cn`（`ssh landui`）的命令清单

```bash
# 1. 在蓝队云创建静态模型目录
ssh landui 'mkdir -p /www/aura-grid-web/download/voice-models/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03 /www/aura-grid-web/download/voice-models/sherpa-onnx-kws-open-xiaoai'

# 2. 从测试机 10.0.0.7 同步已校验的 10 个模型文件至蓝队云（免本地重复上行）
scp -3 root@10.0.0.7:/opt/voice-bridge/state/models/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03/{encoder-epoch-99-avg-1.int8.onnx,decoder-epoch-99-avg-1.onnx,joiner-epoch-99-avg-1.int8.onnx,tokens.txt,bpe.model} \
  landui:/www/aura-grid-web/download/voice-models/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03/

scp -3 root@10.0.0.7:/opt/voice-bridge/state/models/sherpa-onnx-kws-open-xiaoai/{encoder.onnx,decoder.onnx,joiner.onnx,tokens.txt,bpe.model} \
  landui:/www/aura-grid-web/download/voice-models/sherpa-onnx-kws-open-xiaoai/

# 3. 核验外网 HTTP 200 与 SHA-256
ssh landui 'sha256sum /www/aura-grid-web/download/voice-models/sherpa-onnx-*/*'
curl -sI https://auragrid.cn/download/voice-models/sherpa-onnx-kws-open-xiaoai/encoder.onnx | head -n 3
```
*(上传完成后，在 `INSTALL_VOICE.sh` 中将 `DEFAULT_MODEL_BASE_URL` 设为 `https://auragrid.cn/download/voice-models` 即可。)*

---

## 四、踩坑与待办

1. **`upstream/` 快照缺少运行必需文件**：缺少 `client/bin/client`、`examples/backend.config.yaml`、`config.yaml` 与 `models/snakers4_silero-vad/src/silero_vad/data/silero_vad.onnx`。已通过 `deploy/build.sh` 从 `AI_Speaker/zongzhu-bot` 暂存引入，保持 `upstream/` 只读不动。
2. **`curl | bash` 管道 stdin 被吞**：`docker compose run` 默认读取 stdin 导致后续脚本被截断，已通过 `-T` 与 `</dev/null` 彻底解决。
3. **局域网 IP 探测混入 Docker 网桥**：已过滤 `docker*` / `br-*` / `veth*` 等虚拟网卡。
4. **最新实机与云端状态（2026-11-24 收口）**：
   - **P0-4 模型已上线 `auragrid.cn`**：10 个 X-ASR / KWS 模型文件已同步至蓝队云 `/www/aura-grid-web/download/voice-models/`，SHA-256 与外网 `HTTP 200` 校验通过；`INSTALL_VOICE.sh` 已默认指向 `https://auragrid.cn/download/voice-models` 与 ACR `v0.1.0-beta2` 镜像。
   - **测试机 `10.0.0.7` 实机验证通过**：前置备份 `/opt/voice-bridge/state.bak_20261123_234020` 后，已拉取并运行 `voice-bridge:v0.1.0-beta2`（包含 `libspeexdsp1` 修复）；`10.0.0.68` 音箱稳定长连接，SpeexDSP 回声消除与 Silero 人声检测正常工作，`19443` HTTPS 页面包含全部 P2 改动。
   - **Git 归档**：本地与远端 `origin/feature/rbac-oh2p` 已同步提交。
5. **待办**：
   - 提供一台 ARM64 设备完成 P0-3 唤醒延迟与 ASR 实时率实测（或维持首发仅支持 `x86_64`）；
   - 在 `Aura-Grid-Pro` 仓库完成 P0-5（AG Pro 语音配对回归与正式版多架构打包发布），全链路验证后再评估 `8125` 端口升级 HTTPS。
