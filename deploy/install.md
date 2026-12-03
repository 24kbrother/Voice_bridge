# Voice Bridge NAS 离线安装

需要一台 **x86_64（amd64）** NAS，Docker 已可运行 Compose 项目。音箱访问 NAS 的 TCP 4399，管理电脑访问 HTTPS 端口，默认 TCP 19443。实际对话需要能访问 Aura Grid Pro。

## 在 NAS 网页界面安装

1. 解压交付 ZIP，通过 Docker 的 **本地镜像**界面导入 `voice-bridge-nas.tar.gz`。如果界面只接受 `.tar`，先解开镜像文件的 gzip 外层，再导入 `.tar`。
2. 在 Docker 管理界面创建 Compose 项目，选定一个长期保留的项目目录。上传 `docker-compose.yml`，把 `VOICE_LAN_IP` 换成 NAS 的局域网 IPv4，保存并启动。镜像会使用内置模型并自动生成配置、HTTPS 证书和私钥。
3. 打开容器日志，找到管理页地址和 **首次设置码**。打开管理页，在「设备 → 管理口令」输入该码并设置自己的管理员口令。首次使用自签证书，请核对访问地址。

## 在 Linux 或 LXC 上手动安装

### 1. 传输安装文件

以下示例目标为 `root@10.0.0.6`，安装目录为 `/root/voice-bridge`。请按环境修改。先在操作电脑运行：

```bash
ssh root@10.0.0.6 'mkdir -p /root/voice-bridge'
```

两种传输方式任选一种。

- **方法 A：传 ZIP，在目标机解压。** 把下载的 ZIP 复制过去，登录目标机回到安装目录后运行 `unzip '实际下载的ZIP文件名.zip'`。

  ```bash
  scp "/本地路径/Voice-Bridge-NAS-版本.zip" root@10.0.0.6:/root/voice-bridge/
  ```

- **方法 B：在操作电脑解压，再传解出的文件。**

  ```bash
  PKG="/本地路径/解压后的目录"
  scp "$PKG"/* root@10.0.0.6:/root/voice-bridge/
  ```

### 2. 校验、导入并启动

登录目标机。若使用方法 A，在进入目录后先解压 ZIP。校验通过后导入镜像：

```bash
ssh root@10.0.0.6
cd /root/voice-bridge
sha256sum -c SHA256SUMS && docker load -i voice-bridge-nas.tar.gz
```

用编辑器打开 Compose：

```bash
nano docker-compose.yml
```

在 `environment` 下保留原有缩进和键名，只改 `VOICE_LAN_IP` 引号里的值。例如：

```yaml
    environment:
      VOICE_HTTPS_PORT: "${VOICE_HTTPS_PORT:-19443}"
      VOICE_LAN_IP: "10.0.0.6"
```

按 **Ctrl+O**、**Enter** 保存，再按 **Ctrl+X** 退出。HTTPS 默认使用 **19443**。若要改为 **19943**，在项目目录用 `nano .env` 新建或编辑文件，加入一行 `VOICE_HTTPS_PORT=19943`。Compose 会用同一个值设置端口映射和日志中的访问地址。

```bash
docker compose config --quiet && docker compose up -d
docker compose logs -f --tail 50 voice-bridge
```

### 3. 首次配置

从日志打开管理页，例如 `https://10.0.0.6:19943/gateway`，进入「设备 → 管理口令」，用日志中的首次设置码创建管理员口令。设置码只自动输出一次，10 分钟内有效。设置口令后该码立即失效，后续启动只显示管理页地址。请勿把含有效设置码的日志转发给他人。

如果首次设置码过期或日志已轮转，且还没设置管理员口令，在项目目录手动申请新码：

```bash
docker compose exec -T voice-bridge \
  python3 -m core.gateway.admin_password issue-setup
```

在 Aura Grid Pro 管理页生成语音网关配对码，再到 Voice Bridge 的「设备 → Aura Grid Pro 接入」填写 AG Pro 的 HTTPS 地址和配对码。接入音箱后测试唤醒、识别、回复和播放。

## 升级和备份

项目目录下的 `state/` 保存配置、口令、配对和本机证书。升级时导入新版镜像，修改原 Compose 项目的镜像标签，保留原有 `state/`。如需回滚，在原项目中切回上一版标签。备份项目目录并保留上一版镜像。
