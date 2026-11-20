# 悟空语音 · Voice_bridge

由 OH2P 衍生的 Aura Grid Pro 语音网关。当前目录记录 10.0.0.7 的源码基线及悟空语音覆盖层。

- `upstream/` 是服务器源码快照。小智后端许可证保存在原路径。
- `overlays/xiaozhi-server/` 按镜像内的相对路径保存所有已识别的生效代码覆盖。
- `overlays/speaker-audio/` 保存与运行中提示音校验值一致的资源。
- 根目录原 OH2P 文件和 Git 历史来自本地提交 `5a4894f`。这些文件用于追溯和运行原有测试。
- `deploy/Dockerfile.overlay` 将生效覆盖应用到指定 OH2P 基础镜像。

详见 [同步和重建说明](docs/BASELINE.md)。

## 首次配置指南

以下以测试机 `10.0.0.7` 为例。主机上已准备好 `/opt/voice-bridge` 的测试环境可以直接从第 2 步开始。

### 1. 准备安装目录

把 [Compose 配置](deploy/compose.voice-bridge.yaml) 放到服务器安装目录，并保存为 `compose.yaml`。在同目录创建 `.env`，填写已经构建或拉取到该服务器的镜像、服务器局域网 IP 和证书目录。

```dotenv
VOICE_BRIDGE_IMAGE=voice-bridge:data-path-test-20261121
VOICE_LAN_IP=10.0.0.7
VOICE_TLS_DIR=/path/to/tls
VOICE_PRO_NETWORK=aura-grid-pro_aura-pro-internal
```

证书目录需要 `server.crt`、`server.key` 和用于验证 AG Pro 的 `ca.crt`。管理页证书需要覆盖访问时使用的域名或 IP。使用私有 CA 时，先在管理电脑上信任签发管理页证书的 CA。Compose 使用 `VOICE_PRO_NETWORK` 指定的已有 Docker 网络。

如果现有音箱要沿用同一个 WebSocket 地址，在执行 setup 前，把当前音箱使用的设备令牌文件放到 `state/private/open-xiaoai-token.txt`。也可以提前把模型放进 `state/models/`，跳过已有模型的下载。

### 2. 初始化并启动悟空语音

在服务器终端进入 Compose 安装目录。

```bash
cd /opt/voice-bridge
docker compose run --rm voice-bridge setup --ip 10.0.0.7
docker compose up -d --pull never
docker compose ps
```

setup 会初始化配置并下载缺少的模型。页面使用 HTTPS 端口 `19443`，音箱使用 WebSocket 端口 `4399`。首次设置管理口令前，页面可查看状态，设备设置受保护。

#### 管理页端口与访问范围

`19443` 是测试机选择的宿主机 HTTPS 端口，可换成其他空闲端口。修改 Compose 的 `ports` 映射左侧，保留容器侧的 `8443`。`18003` 是测试期间保留的 HTTP 状态页，可直接移除此映射。

旧网关在这台测试机只对局域网发布了音箱的 WebSocket 端口。常规部署也建议只把音箱需要的 `4399` 绑定到局域网地址，管理入口按需开放。首次设置或改配置时，可把 HTTPS 管理端口临时绑定到宿主机回环地址（例如 `127.0.0.1:19443:8443`），通过 SSH 端口转发访问。浏览器使用的域名或 IP 必须与证书匹配。管理完成后可以移除管理页的宿主机端口映射，音箱连接和网关调用 AG 不受影响。需要保留 ESP32 OTA 的部署应另行保留其 HTTP 路径；容器的 HTTP 状态接口也可能返回设备和最近对话信息。

测试机的 AG 配对入口是 `https://10.0.0.7:18443`。安装者可使用已有可信的 AG HTTPS 地址。若要让 AG 的 `8125` 成为统一的 HTTPS 入口，先确认仍使用 `http://…:8125` 的网页、App 和旧网关调用，再安排迁移。

### 3. 获取一次性设置码

容器启动后，在**服务器终端**执行：

```bash
docker exec voice-bridge python3 -m core.gateway.admin_password issue-setup
```

命令会在当前终端显示一次性设置码，有效期 **10 分钟**。它不会写进容器日志。过期后重新执行同一条命令即可，新码会替换旧码。

打开 [悟空语音 HTTPS 管理页](https://10.0.0.7:19443/gateway)，进入「设备 → 管理口令」：

1. 粘贴一次性设置码。
2. 填写两次你自己选择的新口令，长度为 12–128 个字符。
3. 点击「保存口令」。设置码立即失效，此后使用新口令登录。

如果旧 HTTP 页 `18003` 显示 HTTPS 提示，切换到 `19443` 再操作。

### 4. 配对 Aura Grid Pro

这里用的是 **AG Pro 配对码**，由 AG Pro 管理员生成。上一步的**悟空语音设置码**仅用于设置管理口令。

1. 确认悟空语音的「设备」页只显示一台待绑定的音箱在线。新安装已选用 `aura` 对话模块。
2. 用管理员账号打开 [AG Pro HTTPS 管理页](https://10.0.0.7:18443)。在「家庭成员管理 → 语音网关授权」选择一个已启用的普通成员，生成一次性配对码。
3. 回到悟空语音的「设备 → Aura Grid Pro 接入」，填入 AG 的 HTTPS 地址（测试机为 `https://10.0.0.7:18443`）和配对码，点击「配对音箱」。
4. 页面显示「已绑定」后，核对当前唤醒词，重新唤醒音箱并说一句普通请求，确认 AG 能通过音箱回复。需要免唤醒续听时，在「设备 → 小米音箱 · 连续对话」点击开启。全新安装默认关闭，修改后无需重启。

对于通过 DHCP 获取地址的音箱，可以在路由器上保留其 IP，或在单音箱配置中用 `gateway.xiaoai.device_id` 固定设备标识。AG 管理员可在授权列表撤销绑定，网关也可在接入区检查连接和解除绑定。

## 日常口令管理与持久化

- 改口令时，登录 HTTPS 管理页，在「设备 → 管理口令」输入当前口令和新口令。保存后立即生效，其他浏览器需要重新登录。
- 忘记口令时，在服务器执行 `docker exec -it voice-bridge python3 -m core.gateway.admin_password set`，按终端提示输入两次新口令。
- Compose 将宿主机的 `state/` 挂载到容器的 `/data/voice-bridge`。重建容器时沿用这份挂载，即可保留配置、模型、管理口令和 AG 授权。口令验证信息与 AG 授权分别存放在 `private/gateway-admin.json` 和 `private/ag-voice-authorization.json`。

本轮变更、踩坑和后续验收见 [2026-11-21 开发与实机验收记录](docs/2026-11-21-voice-ag-handoff.md)。
