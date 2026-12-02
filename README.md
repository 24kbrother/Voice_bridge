# 悟空语音 · Voice_bridge

由 OH2P 衍生的 Aura Grid Pro 语音网关。当前目录记录源码基线、悟空语音覆盖层及一键部署脚本。

- `upstream/` 是服务器源码快照（只读保留，小智后端许可证见原路径）。
- `overlays/xiaozhi-server/` 按镜像内的相对路径保存所有已识别的生效代码覆盖。
- `overlays/speaker-audio/` 保存与运行中提示音校验值一致的资源。
- `deploy/` 保存源码构建（`Dockerfile`、`build.sh`）、两套 Compose 模板以及一键安装/更新脚本（`INSTALL_VOICE.sh`、`UPDATE_VOICE.sh`）。

详见 [同步和重建说明](docs/BASELINE.md) 与 [工作室刷机 SOP](docs/工作室刷机SOP.md)。

## 首次配置指南（一键部署，推荐）

> **架构要求**：首发仅支持 **Linux `x86_64`（`amd64`）**（含软路由 / 迷你主机 / PVE 虚拟机 / x86 NAS）。ARM 设备用户请将悟空语音部署在局域网内的 x86_64 主机上，再通过 HTTPS 地址与 AG Pro 配对。

### 1. 一键安装悟空语音

在目标 `x86_64` Linux 主机终端执行：

```bash
sudo bash deploy/INSTALL_VOICE.sh --online '仓库/voice-bridge@sha256:<digest>'
```

镜像引用和离线用法见 [构建与部署规范](docs/BUILD.md)。脚本会自动完成以下工作（无需手工创建 `.env`、证书或进入容器终端）：

1. **环境与网卡探测**：检查 Docker / Compose 与架构，过滤虚拟网桥并引导选择音箱访问本机使用的局域网 IP，检查 `4399` / `19443` 端口占用。
2. **AG Pro 网络自动适配**：若同机存在 Bridge 模式的 `aura-grid-pro` 容器，自动选用加入其内部网络的 Compose 模板；若为 Host 模式或异机部署，自动选用独立桥接模板。
3. **证书自动准备**：自动为 `19443` 管理页生成自签名 HTTPS 证书（SAN 含局域网 IP）；若同机存在 AG Pro，自动尝试复制其 `ca.crt`（未找到则设为可选，不阻塞启动）。
4. **模型校验与启动**：初始化运行目录、校验并下载 X-ASR 与 KWS 模型，启动容器并等待 `8443` 就绪。
5. **输出一次性设置码**：安装结束时直接在终端打印 **10 分钟有效的一次性设置码**（不写日志）。

### 2. 设置管理口令并接入音箱

1. 浏览器打开脚本输出的 HTTPS 管理页地址（如 `https://<局域网IP>:19443/gateway`），自签证书提示时选择继续访问。
2. 进入「设备 → 管理口令」，粘贴终端打印的一次性设置码并设置新口令（12–128 位）。
3. 登录后在「设备 → 接入小米音箱 Pro」填入已刷 `boot0` 的音箱 IP、随机 `root` 密码，点击「装到音箱上」，约 **20–30 秒**后音箱上线（**请在路由器中为宿主机与音箱配置 DHCP 静态绑定**）。
4. 若需要免唤醒续听，在「设备 → 小米音箱 · 连续对话」开启即可，无需重启容器。

### 3. 配对 Aura Grid Pro

1. 用管理员账号打开 AG Pro HTTPS 管理页，在「家庭成员管理 → 语音网关授权」选择一个已启用的普通成员，生成一次性配对码。
2. 回到悟空语音「设备 → Aura Grid Pro 接入」，填入 AG 的 HTTPS 地址。若未预先挂载 `ca.crt`，可先点击「拉取 AG 证书指纹」核对 SHA-256 指纹并点击「确认信任此证书指纹」。
3. 填入配对码并点击「配对音箱」，显示「已绑定」后唤醒音箱即可使用。

## 日常更新与口令管理

- **日常更新**：在安装目录执行 `sudo bash UPDATE_VOICE.sh --online '仓库/voice-bridge@sha256:<digest>'`。离线更新使用 `--offline`，回滚使用 `--rollback`。更新复用现有的配置、模型和授权，失败时尝试恢复上一镜像。
- **修改口令**：登录 HTTPS 管理页，在「设备 → 管理口令」输入当前口令和新口令即可。
- **忘记口令**：在服务器终端执行 `docker exec -it voice-bridge python3 -m core.gateway.admin_password set`。

历史开发记录与踩坑见 [2026-11-21 交接](docs/2026-11-21-voice-ag-handoff.md) 与 [2026-11-23 部署改造交接](docs/2026-11-23-install-handoff.md)。

## 开发与构建

日常开发统一在本仓库。先看 [开发目录与交付约定](AGENTS.md)，再进入对应设备目录。

- [Voice_bridge 网关构建与测试机部署](docs/BUILD.md)
- [X08A 音箱端应用](devices/x08a-display-app/README.md)
- [OH2P 音箱端](devices/oh2p-speaker/README.md) · [开发归档](devices/oh2p-speaker/docs/archive/)
- [ESP32-S3-BOX-3 固件](devices/esp32-s3-box3/README.md)

网关镜像的 OH2P 客户端二进制和配置模板仍由 [构建说明](docs/BUILD.md) 中的工具箱路径提供。
