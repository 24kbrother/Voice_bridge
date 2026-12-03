# Voice_bridge 镜像构建与部署

日常源码以本地 `Voice_bridge` 为准，私有仓库 `24kbrother/Voice_bridge` 的发布源分支为 `main`。默认通过 SSH 在 `root@10.0.0.60` 构建。网关部署支持 **Linux x86_64 / Docker linux/amd64**。ARM NAS、ARM 软路由和 Apple Silicon 适合作为控制端，通过局域网使用 x86_64 网关。OH2P 客户端是供音箱下载的独立二进制，X08A APK 及 BOX-3 固件各自构建。

## 选用部署方式

| 方式 | 适用场景 | 传输与校验 |
| --- | --- | --- |
| **默认：在线按 digest 拉取** | 频繁更新且目标机能访问镜像仓库 | Docker 复用相同层，网络失败可用相同 digest 重试。脚本在拉取成功后核对本机镜像 ID 和平台，再用本地固定引用启动。私有仓库需要目标机自行登录。 |
| **离线包** | 链路反复中断、目标机隔离、需要留存验收版本 | 每版通常要转移完整镜像归档，预留归档、导入镜像及旧镜像的空间。导入前校验归档 SHA-256，导入后校验镜像 ID 和平台。新设备另需预置模型。 |

通过独立可信渠道取得 digest 或 `RELEASE.txt` 中的归档 SHA-256 与镜像 ID。同包的 `SHA256SUMS` 用于发现传输损坏。版本标签用于识别候选，部署以仓库 digest 或归档 SHA-256 加镜像 ID 固定。仓库 digest 与镜像 ID 是不同值。

## 构建候选

发起机需要 Bash、Git、tar、shasum、Python 3 与 PyYAML，并能通过 SSH 访问构建机。构建机需要 Docker、Buildx、基础镜像、APT 和 PyPI 的可达性，以及足够的 Docker 和临时目录空间。先用 `df -h /tmp /var/lib/docker` 和 `docker system df` 核对空间，计算构建缓存、候选镜像、旧镜像、约 286 MB ASR/KWS 模型及临时下载文件的余量。2026-12-03 只读检查时，10.0.0.60 的 Docker 和 `/tmp` 共用分区，剩余约 3.8 GB。

在 Voice_bridge 根目录，从拟交付的干净提交构建：

```bash
git status --short
git rev-parse HEAD
tag="test-$(git rev-parse --short HEAD)-$(date +%Y%m%d%H%M%S)"
bash deploy/build.sh "$tag" linux/amd64
```

脚本将指定上下文传至 10.0.0.60 临时目录，构建并加载到该机 Docker。可用 `VOICE_BUILD_HOST` 指定其他构建机。发起机本身已有能构建 linux/amd64 的 Docker 时，可在末尾加 `--local`。脚本支持显式 `VOICE_IMAGE_NAME=仓库/voice-bridge:$tag`，同一构建机上的已存在标签会被拒绝。保存 Git 提交、外部输入来源、脚本输出的输入 SHA-256、标签和镜像 ID。基础镜像标签及 APT 依赖可能变化，复验以同一已构建镜像为准。

默认外部输入从与 `Aura_Voice_Assistant` 并排的 `AI_Speaker/aura_voice_bridge` 读取，包括 OH2P 二进制、两份 YAML 模板和 Silero VAD。OH2P 的启动脚本默认使用本仓库 `devices/oh2p-speaker/client/init.sh`。可用 `VOICE_SOURCE_ROOT` 切换工具箱，或按文件设置 `VOICE_CLIENT_BIN_SRC`、`VOICE_CLIENT_INIT_SRC`、`VOICE_BACKEND_CFG_SRC`、`VOICE_DEFAULT_CFG_SRC`、`VOICE_SILERO_VAD_SRC`。旧的 `VOICE_CLIENT_SRC_DIR` 可同时覆盖二进制和启动脚本。构建前在本机校验客户端 SHA-256、清空 YAML 已知凭据字段，并仅取列出的 VAD 文件。自定义模板仍需人工核对内嵌 URL、标识符和自由文本。更换 OH2P 二进制时，同时更新构建脚本和 `upstream/xiaozhi-esp32-server/main/xiaozhi-server/core/gateway/xiaoai/install.py` 中的校验值。

## 准备可安装候选

**在线**。在获准使用的仓库中推送已验收的同一个候选，由仓库记录获取 `仓库/voice-bridge@sha256:<digest>`，交给安装方。私有仓库先用目标主机 Docker 账户登录，授权和凭据留在目标主机。

**离线**。在发起机执行以下命令，从构建机按镜像 ID 导出，只将候选镜像和部署文件写入新目录。若镜像存在于发起机 Docker，追加 `--local`。

```bash
bash deploy/export.sh "voice-bridge:$tag" "./voice-bridge-$tag"
```

在目标机进入包目录，以 `sha256sum -c SHA256SUMS` 核对传输完整性，使用 `RELEASE.txt` 给出的脚本参数。首次完全离线安装前，在可联网的隔离环境使用**该候选镜像**准备模型，指定全新的缓存目录：

```bash
models_cache="$(mktemp -d)"
docker run --rm --pull never --platform linux/amd64 \
  --mount "type=bind,src=$models_cache,dst=/data/voice-bridge" \
  "voice-bridge-local:<镜像ID的64位十六进制部分>" download-models
```

准备模型的主机可先 `docker load -i voice-bridge.tar`，并用 `docker image tag sha256:<镜像ID> voice-bridge-local:<镜像ID>` 得到示例里的本地引用。转移缓存下的 `models/` 到目标安装目录 `/opt/voice-bridge/state/models/`，保留两个模型子目录。安装时在容器内按候选指定的十个 SHA-256 验证，缺失或损坏会停止。已有模型通过校验时，每次更新可复用。安装可完全离线完成，语音实际使用仍取决于 Aura Grid Pro 和所配置服务的可达性。

## 新设备一键安装

目标机需要 Bash 4.4+、本机 Docker Engine 和 Compose v2、flock（util-linux）、coreutils、OpenSSL、可供音箱访问的局域网 IPv4、TCP 4399 和默认 TCP 19443。自动探测 IPv4 需要 `ip`。以同时能操作 Docker 和写入安装目录的账号执行，例如管理员通过 `sudo` 运行。安装入口需要同目录的 `UPDATE_VOICE.sh` 和两个 `compose.*.yaml.tpl` 文件，可从私有源码检出或离线包获得。

在线示例，在源码根目录执行：

```bash
sudo bash deploy/INSTALL_VOICE.sh --online '仓库/voice-bridge@sha256:<digest>'
```

离线示例，在解包目录执行：

```bash
sudo bash INSTALL_VOICE.sh --offline voice-bridge.tar '<归档SHA256>' 'sha256:<镜像ID>'
```

自动化时可用 `sudo env VOICE_NONINTERACTIVE=1 VOICE_LAN_IP=192.168.1.20 VOICE_INSTALL_DIR=/opt/voice-bridge ...` 并按需设置 `VOICE_HTTPS_PORT` 和 `VOICE_MODEL_BASE_URL`。首次安装生成 `.env`、Compose 和管理页 TLS，探测同机 AG Pro Docker 网络和 CA，初始化模型及配置。启动检查通过后，终端显示管理页地址和首次管理员设置码。配置、配对及口令在 `state/data/` 和 `state/private/`，模型在 `state/models/`，证书在 `tls/`。重复运行会复用已有配置和证书。首次模型准备失败后可修复模型来源，再执行同一命令。已缓存镜像后也可省略镜像参数继续上次安装。

## 更新、恢复与验收

已安装设备在安装目录使用新版更新脚本。旧安装可从同版本源码或离线包直接运行新版脚本，指定 `VOICE_INSTALL_DIR`，或运行新版安装器来切换并刷新本地更新脚本。现有 Compose 必须通过 `VOICE_BRIDGE_IMAGE` 引用 `voice-bridge` 服务的镜像。

```bash
cd /opt/voice-bridge
sudo bash UPDATE_VOICE.sh --online '仓库/voice-bridge@sha256:<digest>'
sudo bash UPDATE_VOICE.sh --offline /路径/voice-bridge.tar '<归档SHA256>' 'sha256:<镜像ID>'
sudo bash UPDATE_VOICE.sh --rollback
```

上面三条分别是在线更新、离线更新和切回上一版本。更新先准备镜像并用候选核对现有模型，拉取、导入或模型预检失败时现有容器继续运行。切换前给旧镜像打本地固定标签，在安装目录的 `.voice-private.*` 中备份私有配置。随后 Compose 只重建语音服务，并检查运行镜像 ID、HTTPS 管理页和音箱端口。失败时自动尝试恢复旧镜像，失败命令以非零状态退出。只有新版本通过后才登记新镜像和上一版本。手动回滚会交换当前和上一版；无参数执行可在意外中断后恢复 `.env` 已登记版本。保留这两个本地镜像和足够磁盘空间。镜像回滚沿用现有状态；涉及不兼容的数据迁移时，切换前需另外备份整个 `state/` 和 `tls/`，按发布说明恢复。私有配置备份仅留目标机。

验收先在独立的 Linux amd64 设备或 Docker 测试环境完成：

1. 记录并核对 `docker inspect --format '{{.Image}}' voice-bridge` 与发布镜像 ID。访问部署输出的 HTTPS 管理页，核对 `docker logs --tail 100 voice-bridge`。
2. 完成管理口令设置及 Aura Grid Pro 配对。用 OH2P 和 X08A 各验证唤醒、识别、Aura 回复和播放，记录设备及固件或 APK 版本。
3. 重复运行安装器，核对 TLS 指纹、管理员口令、配对状态和模型仍可用。用隔离设备验证错误摘要、损坏离线包、启动失败自动恢复，以及手动回滚。回滚后再走一轮语音验收。


## 构建 NAS 离线包

NAS 版以构建机上已有的完整网关镜像为基础，在单独的 Python slim 运行时装入网关源码、[NAS 依赖清单](../deploy/requirements-nas.txt)、已校验模型和首次启动入口。客户版包含 Aura Grid Pro、SherpaXASR、Silero VAD、OH2P 和 EdgeTTS 默认链路的运行依赖。其他可选 ASR、LLM 或记忆服务请使用完整网关镜像。构建阶段需要访问模型源。部署阶段只需要 Docker、镜像文件及生成的 Compose。客户首次启动时填写 NAS 的 IPv4，其他初始化由容器完成。

```bash
bash deploy/build-nas.sh v0.1.0-beta3-nas1 ./Voice-Bridge-NAS-v0.1.0-beta3-nas1
```

默认通过 SSH 使用 `root@10.0.0.60`，可用 `VOICE_BUILD_HOST` 更换构建机，或追加 `--local` 使用本机 Docker。基础镜像默认是 `voice-bridge:v0.1.0-beta3`，必须已加载到构建机的默认 Docker builder 所用引擎。构建更新版时用 `VOICE_NAS_BASE_IMAGE` 指定已经验收的新完整网关镜像，再为 NAS 镜像选择新的固定标签。已有公开模型文件时，可设置 `VOICE_NAS_MODEL_DIR` 指向包含两组模型子目录的本地缓存，脚本只复制并校验列出的十个文件。输出目录包含保留版本标签的本地镜像归档、Compose、安装说明和校验文件。模型来源见 [X-ASR 模型](https://huggingface.co/csukuangfj2/sherpa-onnx-x-asr-zipformer-transducer-zh-en-punct-int8-2026-06-03)与 [KWS 上游发布](https://github.com/coderzc/open-xiaoai-bridge/releases/tag/vad-kws-asr-models)。


### 离线包文件命名与验收

- 构建输出目录、归档及包内文件使用 ASCII 文件名。NAS 包使用 `voice-bridge-nas.tar.gz`、`docker-compose.yml`、`install.md`、`RELEASE.txt` 与 `SHA256SUMS`。安装说明正文保留中文。
- 修改任何包内文件后重新生成 `SHA256SUMS`。打包前运行 `shasum -a 256 -c SHA256SUMS`，打包后核对归档条目。客户先校验原始包，再编辑 Compose 的局域网地址。
