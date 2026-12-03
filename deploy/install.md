# Voice Bridge NAS 离线安装

需要一台 **x86_64（amd64）** NAS 和可以运行 Compose 项目的 Docker 管理界面。管理电脑能访问 NAS 的 TCP 19443，音箱能访问 TCP 4399。

1. 解压外层交付包，将其中的 `voice-bridge-nas.tar.gz` 上传到 NAS，在 Docker 的**本地镜像**界面选择从文件导入。如果界面只接受 `.tar`，解开镜像文件的 gzip 外层后导入 `.tar`。镜像含启动所需的语音模型。
2. 在 NAS Docker 管理界面创建 Compose 项目，选定一个长期保留的项目目录。导入 `docker-compose.yml`，把 `VOICE_LAN_IP` 的值换成 NAS 的局域网 IPv4，保存并启动。首次启动时网关自动生成配置和 HTTPS 证书。
3. 打开 `https://NAS_IP:19443/gateway`。首次访问是本机生成的自签证书。打开 Voice Bridge 容器的**终端**，执行下面的命令生成一次性设置码，再到管理页「设备 → 管理口令」设置管理员口令。设置码有效期为 10 分钟。

   ```bash
   python3 -m core.gateway.admin_password issue-setup
   ```

4. 在 Aura Grid Pro 管理页生成语音网关配对码，再在 Voice Bridge 的「设备 → Aura Grid Pro 接入」输入 AG Pro 的 HTTPS 地址和配对码。接入音箱后，测试唤醒、识别、回复和播放。实际对话需要联网到你的 Aura Grid Pro。

项目目录下的 `state/` 保存配置、口令、配对和本机证书。升级时导入新版镜像，修改原 Compose 项目的镜像标签，使用原有 `state/`。备份项目目录并保留上一版镜像；需要回滚时，在原项目中切回上一版标签。

## 命令行等效操作

先在项目目录校验文件并导入镜像：

```bash
sha256sum -c SHA256SUMS
docker load -i voice-bridge-nas.tar.gz
```

用 `nano` 打开 Compose：

```bash
nano docker-compose.yml
```

找到 `environment` 下的 `VOICE_LAN_IP: "填写NAS的局域网IPv4"`。保留缩进、键名和引号，把引号里的值改成运行 Docker 的 NAS 局域网 IPv4。例如在 `10.0.0.6` 上部署时：

```yaml
    environment:
      VOICE_LAN_IP: "10.0.0.6"
```

按 **Ctrl+O**，再按 **Enter** 保存，按 **Ctrl+X** 退出。然后检查并启动：

```bash
docker compose config --quiet
docker compose up -d
docker compose exec voice-bridge python3 -m core.gateway.admin_password issue-setup
```
