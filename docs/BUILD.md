# Voice_bridge 网关构建与测试机部署

测试机 10.0.0.7 上已核对的基线镜像为 `voice-bridge:x08a-wake-46bb29e-20261201`。以下步骤用于从当前源码构建新的候选镜像。X08A Android 应用有独立的 APK 构建流程，见 [X08A 开发说明](../devices/x08a-display-app/docs/development.md)。

## 构建入口和输入

| 文件 | 用途 |
| --- | --- |
| [deploy/build.sh](../deploy/build.sh) | 准备构建输入并调用 Docker Buildx。 |
| [deploy/Dockerfile](../deploy/Dockerfile) 与 [Dockerfile.dockerignore](../deploy/Dockerfile.dockerignore) | 从仓库根目录构建完整镜像，控制构建上下文。 |
| [deploy/voice_bridge.py](../deploy/voice_bridge.py) | 容器初始化、下载并校验模型、启动网关。 |
| [deploy/Dockerfile.overlay](../deploy/Dockerfile.overlay) | 在指定的旧 OH2P 运行镜像上叠加覆盖层。 |
| [deploy/INSTALL_VOICE.sh](../deploy/INSTALL_VOICE.sh) 与 [deploy/UPDATE_VOICE.sh](../deploy/UPDATE_VOICE.sh) | 首次安装和已有实例更新。 |

完整构建还从 `VOICE_SOURCE_ROOT` 读取下列输入。默认使用与 `Aura_Voice_Assistant` 并排的 `AI_Speaker/aura_voice_bridge`。客户端二进制由脚本校验 SHA-256。

- `oh2p-speaker/client/bin/client`
- `examples/backend.config.yaml`
- `xiaozhi-esp32-server/main/xiaozhi-server/config.yaml`
- `xiaozhi-esp32-server/main/xiaozhi-server/models/snakers4_silero-vad/`

OH2P 启动脚本默认取自本仓库的 [devices/oh2p-speaker/client/init.sh](../devices/oh2p-speaker/client/init.sh)。验证新客户端二进制时，用 `VOICE_CLIENT_BIN_SRC` 指定文件。需要覆盖启动脚本时可设置 `VOICE_CLIENT_INIT_SRC`。已有的 `VOICE_CLIENT_SRC_DIR` 仍可同时指定包含 `bin/client` 和 `init.sh` 的目录。

发布新客户端时，从本仓库的 OH2P 源码构建，核对二进制来源，并同时更新 `deploy/build.sh` 和 `upstream/xiaozhi-esp32-server/main/xiaozhi-server/core/gateway/xiaoai/install.py` 中的 SHA-256。前者用于构建，后者用于网关向设备安装客户端。

两份 YAML 会进入镜像。构建候选镜像前，检查并使用无环境专用凭据的配置模板。记录 Voice_bridge 提交、外部输入来源和镜像标签和镜像 ID。Python 约束锁定了包版本，基础镜像标签和 APT 软件包仍可能随时间变化。

## 构建候选镜像

使用 Docker Buildx 和 `shasum`，在 Voice_bridge 仓库根目录执行。测试机使用 `linux/amd64`。下列命令在当前构建机生成并加载候选镜像。

```bash
git status --short
git rev-parse --short HEAD
tag="test-$(git rev-parse --short HEAD)-$(date +%Y%m%d%H%M%S)"
bash deploy/build.sh "$tag" linux/amd64 --local
docker image inspect "voice-bridge:$tag" --format '{{.Id}} {{.Os}}/{{.Architecture}}'
```

省略 `--local` 会通过 SSH 在 `VOICE_BUILD_HOST` 构建，镜像留在该构建机。若使用镜像仓库传输，记录推送后的 digest，测试与发布都使用同一候选镜像。

## 测试机更新与验收

1. 先在测试机检查磁盘剩余空间，记录原容器使用的镜像与 Compose 配置，保留现有 `state/` 和回滚镜像。
2. 通过镜像仓库拉取候选，或用 Docker save/load 将候选镜像传入测试机。在 `/opt/voice-bridge` 使用现有更新脚本切换到该候选版本。更新脚本使用 Compose 拉取镜像时，应提供可拉取的镜像引用。若使用纯本地导入，先修改 Compose 使用的 `VOICE_BRIDGE_IMAGE`，再用 `docker compose up -d --pull never voice-bridge` 切换。
3. 核对容器镜像 ID 和启动日志，打开 HTTPS 管理页，然后至少用 OH2P 和 X08A 各测试一轮唤醒、语音识别、Aura 回复和播放。需要回滚时，恢复原镜像引用并用同一个持久化目录重建容器。
