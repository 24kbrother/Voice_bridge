# 悟空语音 · Voice Bridge

Voice Bridge 是 Aura Grid Pro 的语音网关，支持 OH2P、小米音箱 Pro 和 X08A 等设备接入。

## NAS 离线安装

已有 Docker 的群晖、飞牛或 Linux `amd64` 主机可以使用 NAS 离线版。导入镜像，上传随包提供的 Compose，将 `VOICE_LAN_IP` 填为 NAS 的局域网地址并启动。镜像在首次启动时使用内置模型、生成运行配置和设备自己的证书，并在首次启动日志中显示管理页地址和一次性设置码。安装及更新步骤见 [NAS 离线安装](deploy/install.md)，维护者可以用 [构建命令](docs/BUILD.md#构建-nas-离线包)生成完整包。

## 1. 准备安装主机

以下为从私有 GitHub Container Registry（GHCR）安装普通网关镜像的流程。

- 使用 **Linux x86_64**，并安装 Docker Engine、Docker Compose v2、Bash 4.4+、Git、OpenSSL、`flock`（util-linux）和 coreutils。命令示例使用 `sudo`，以 root 登录时可省略。
- 给网关分配固定的局域网 IPv4。确保音箱能访问网关的 **TCP 4399**，管理电脑能访问网关的 **TCP 19443**。网关还需要能访问配置的 Aura Grid Pro HTTPS 地址。
- 在线安装需要访问 `github.com`、`ghcr.io` 和语音模型下载源（默认优先 `auragrid.cn`）。当前镜像在 Docker 中约 **1.41 GB**，模型约 **300 MB**。首次安装前检查 Docker 数据盘和安装目录所在盘的剩余空间。

```bash
uname -m
sudo docker info --format '{{.OSType}}/{{.Architecture}}'
sudo docker compose version
df -h / /var/lib/docker
```

## 2. 拉取镜像并一键安装

当前版本为 **`v0.1.0-beta3`**，与 `latest` 指向同一镜像。发布版本可在[仓库关联的 `voice_bridge` 镜像包](https://github.com/24kbrother/Voice_bridge/pkgs/container/voice_bridge)查看。源码可以直接克隆：

```bash
git clone --depth 1 https://github.com/24kbrother/Voice_bridge.git
cd Voice_bridge
```

GHCR 镜像包当前为私有。在线部署前，请让包管理员给**你自己的 GitHub 账号**授予读取权限，再用该账号创建具备 `read:packages` 权限的 personal access token（classic）。运行下面的命令，先输入自己的 GitHub 用户名，再在 Docker 的密码提示中输入自己的 token。`ghcr.io/24kbrother/voice_bridge` 中的 `24kbrother` 是镜像发布者的命名空间，对所有部署者都相同。[GHCR 身份验证说明](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-container-registry#authenticating-to-the-container-registry)

```bash
read -r -p '你的 GitHub 用户名: ' GHCR_USERNAME
sudo docker login ghcr.io --username "$GHCR_USERNAME"
```

如果暂时没有包读取权限，可使用管理员提供的[离线安装包](docs/BUILD.md#准备可安装候选)。离线安装不需要登录 GHCR。

将 `192.168.1.20` 改成**新网关主机的局域网 IP**。部署命令使用已验收镜像的固定 digest，便于重复安装和核对版本。

```bash
sudo env VOICE_NONINTERACTIVE=1 \
  VOICE_INSTALL_DIR=/opt/voice-bridge \
  VOICE_LAN_IP=192.168.1.20 \
  bash deploy/INSTALL_VOICE.sh --online \
  'ghcr.io/24kbrother/voice_bridge@sha256:ffdccba5c11befde7335e9a5399cd062b98ef942810b8ccbe930befac98bccf7'
```

首次安装会拉取镜像、校验并下载 ASR 与唤醒词模型、生成自签管理页证书、启动网关。安装通过后，终端会显示管理页地址和一次性设置码。若安装因网络中断失败，修复网络后重跑同一条命令。已校验的模型会复用。需要更改管理端口时，在**首次安装**的 `sudo env` 参数中加上 `VOICE_HTTPS_PORT=新端口`。

完全离线部署还需预置语音模型，具体操作见[离线包和模型准备流程](docs/BUILD.md#准备可安装候选)。

## 3. 设置口令并配对

1. 打开安装脚本打印的管理页，例如 `https://192.168.1.20:19443/gateway`。首次访问会出现自签证书提示，核对网关地址和证书后继续。
2. 进入 Voice Bridge 的「设备 → 管理口令」，输入终端打印的一次性设置码，设置 12–128 位管理员口令。设置码有效期为 10 分钟。过期后可重跑安装命令获取新码。
3. 登录 Aura Grid Pro 管理页，在「家庭成员管理 → 语音网关授权」选择已启用的普通成员并生成配对码。
4. 回到 Voice Bridge 的「设备 → Aura Grid Pro 接入」，填写 AG Pro 的 HTTPS 地址和配对码。若页面要求确认 AG Pro 证书，先和管理员核对 SHA-256 指纹，再确认信任。配对完成后页面应显示「已绑定」。
5. OH2P 或小米音箱 Pro 已完成 `boot0` 准备时，在「设备 → 接入小米音箱 Pro」填入音箱地址和设备的 SSH 口令，点击「装到音箱上」。X08A 按[设备端说明](devices/x08a-display-app/README.md)接入。

## 4. 手动验收与排查

在线安装后，在网关主机上核对容器处于 `running`，并比较容器镜像 ID 与这台 Docker 从固定 digest 拉取的本机镜像 ID。Docker 的不同镜像存储后端可能为同一版本显示不同的本机 ID。

```bash
sudo docker inspect --format '{{.State.Status}} {{.Image}}' voice-bridge
sudo docker image inspect --format '{{.Id}}' \
  'ghcr.io/24kbrother/voice_bridge@sha256:ffdccba5c11befde7335e9a5399cd062b98ef942810b8ccbe930befac98bccf7'
sudo docker logs --tail 100 voice-bridge
```

- 登录管理页并确认 Aura Grid Pro 显示「已绑定」。
- 用已接入的设备完成一次**唤醒 → 识别 → Aura 回复 → 设备播放**。
- 拉取出现 `unauthorized` 或 `denied` 时，用执行安装命令的同一用户重新登录 GHCR，并核对账号有包读取权限。
- 管理页打不开时，检查容器日志、页面地址和目标端口的防火墙。音箱连不上时，从音箱所在网络确认能访问网关的 TCP 4399。

忘记管理口令时，在网关主机上重设：

```bash
sudo docker exec -it voice-bridge python3 -m core.gateway.admin_password set
```

## 5. 更新、回滚和备份

获取新版的固定 digest 后，用发布记录中的完整镜像引用替换下面的占位值：

```bash
sudo bash /opt/voice-bridge/UPDATE_VOICE.sh --online \
  'ghcr.io/24kbrother/voice_bridge@sha256:<新版digest>'
```

更新先拉取新版并校验现有模型，然后切换容器。启动检查失败时会尝试恢复旧镜像。首次成功更新后，保留上一镜像即可手动切回：

```bash
sudo bash /opt/voice-bridge/UPDATE_VOICE.sh --rollback
```

备份安装目录中的 `.env`、`compose.yaml`、`state/` 和 `tls/`。其中包含本地证书私钥、语音配置、配对和口令数据，应由网关管理员妥善保管。若升级涉及数据迁移，须单独保留迁移前的备份，镜像回滚会继续使用当前数据。

## 开发与设备资料

- [镜像构建、离线导出与部署规范](docs/BUILD.md)
- [开发目录与交付约定](AGENTS.md)
- [OH2P 音箱端](devices/oh2p-speaker/README.md) · [X08A 应用](devices/x08a-display-app/README.md) · [ESP32-S3-BOX-3 固件](devices/esp32-s3-box3/README.md)
- [工作室刷机 SOP](docs/工作室刷机SOP.md)
