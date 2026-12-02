#!/usr/bin/env bash
# =================================================================
# 悟空语音（Voice_bridge）— 生产环境一键部署与平滑升级脚本
# 适用平台: Linux x86_64 (Debian / Ubuntu / NAS Docker)
# 兼容标准: 支持 curl -sSL ... | bash 管道交互 (/dev/tty)
# =================================================================

if [ -z "${BASH_VERSION:-}" ]; then
    if command -v bash >/dev/null 2>&1 && [ -f "$0" ]; then
        exec bash "$0" "$@"
    fi
fi

set -euo pipefail

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
CYAN='\033[0;36m'
NC='\033[0m'

print_msg() {
    printf "%b\n" "$1"
}

ask_user() {
    local prompt="$1"
    local default_val="${2:-}"
    local val=""
    if [ "${VOICE_NONINTERACTIVE:-0}" = "1" ]; then
        printf "%s\n" "${default_val}"
        return 0
    fi
    if [ -t 0 ]; then
        read -r -p "$prompt" val || true
    elif [ -r /dev/tty ]; then
        read -r -p "$prompt" val </dev/tty || true
    fi
    printf "%s\n" "${val:-$default_val}"
}

DEFAULT_IMAGE="${VOICE_BRIDGE_IMAGE:-crpi-z60uur6y0xgl3fgs.cn-chengdu.personal.cr.aliyuncs.com/aura-grid/voice-bridge:v0.1.0-beta2}"
DEFAULT_INSTALL_DIR="${VOICE_INSTALL_DIR:-/opt/voice-bridge}"
DEFAULT_HTTPS_PORT="${VOICE_HTTPS_PORT:-19443}"
DEFAULT_MODEL_BASE_URL="${VOICE_MODEL_BASE_URL:-https://auragrid.cn/download/voice-models}"

print_msg "${BLUE}==============================================================${NC}"
print_msg "${GREEN}          悟空语音（Voice_bridge）一键部署与升级向导          ${NC}"
print_msg "${BLUE}==============================================================${NC}"

# -----------------------------------------------------------------
# 1. 环境探测：架构、Docker、Compose、局域网 IP、端口占用
# -----------------------------------------------------------------
ARCH="$(uname -m)"
if [ "$ARCH" != "x86_64" ] && [ "$ARCH" != "amd64" ]; then
    if [ "${VOICE_ALLOW_EXPERIMENTAL_ARCH:-0}" != "1" ]; then
        print_msg "${RED}[ERROR] 当前主机架构为 ${ARCH}。悟空语音首发仅支持 x86_64 (amd64) 架构。${NC}"
        print_msg "${YELLOW}提示: 实时唤醒词检测与本地 ASR 对 CPU 性能要求较高，建议将悟空语音部署在局域网内的 x86_64 设备（软路由 / 迷你主机 / PVE 虚拟机），再通过 HTTPS 地址与 AG Pro 配对。${NC}"
        exit 1
    else
        print_msg "${YELLOW}[WARNING] 当前在实验性架构 ${ARCH} 上运行（已设置 VOICE_ALLOW_EXPERIMENTAL_ARCH=1）。${NC}"
    fi
fi

DOCKER_CMD=(docker)
if [ "$(id -u)" -ne 0 ] && command -v sudo >/dev/null 2>&1; then
    if ! docker info >/dev/null 2>&1; then
        DOCKER_CMD=(sudo docker)
    fi
fi

if ! command -v docker >/dev/null 2>&1; then
    print_msg "${RED}[ERROR] 未检测到 Docker，请先安装 Docker 后再执行本脚本。${NC}"
    exit 1
fi

if ! "${DOCKER_CMD[@]}" info >/dev/null 2>&1; then
    print_msg "${RED}[ERROR] Docker 服务未运行或当前用户无访问权限。${NC}"
    exit 1
fi

COMPOSE_CMD=()
if "${DOCKER_CMD[@]}" compose version >/dev/null 2>&1; then
    COMPOSE_CMD=("${DOCKER_CMD[@]}" compose)
elif command -v docker-compose >/dev/null 2>&1; then
    if [ "${DOCKER_CMD[0]}" = "sudo" ]; then
        COMPOSE_CMD=(sudo docker-compose)
    else
        COMPOSE_CMD=(docker-compose)
    fi
else
    print_msg "${RED}[ERROR] 未检测到 docker compose 插件或 docker-compose。${NC}"
    exit 1
fi

# -----------------------------------------------------------------
# 2. 幂等探测：检查是否已安装 voice-bridge
# -----------------------------------------------------------------
EXISTING_CONTAINER="$("${DOCKER_CMD[@]}" ps -a -q -f "name=^voice-bridge$" 2>/dev/null || true)"
TARGET_DIR=""

if [ -n "$EXISTING_CONTAINER" ]; then
    LABEL_DIR="$("${DOCKER_CMD[@]}" inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$EXISTING_CONTAINER" 2>/dev/null || true)"
    if [ -n "$LABEL_DIR" ] && [ -d "$LABEL_DIR" ]; then
        TARGET_DIR="$LABEL_DIR"
    fi
fi

if [ -z "$TARGET_DIR" ] && [ -f "./compose.yaml" ] && [ -d "./state" ]; then
    TARGET_DIR="$(pwd)"
elif [ -z "$TARGET_DIR" ] && [ -f "${DEFAULT_INSTALL_DIR}/compose.yaml" ] && [ -d "${DEFAULT_INSTALL_DIR}/state" ]; then
    TARGET_DIR="${DEFAULT_INSTALL_DIR}"
fi

write_local_updater() {
    local dir="$1"
    local tmp_file="${dir}/.UPDATE_VOICE.sh.tmp.$$"
    cat <<'EOF_UPDATER' > "$tmp_file"
#!/usr/bin/env bash
set -euo pipefail

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m'

print_msg() { printf "%b\n" "$1"; }

DOCKER_CMD=(docker)
if [ "$(id -u)" -ne 0 ] && command -v sudo >/dev/null 2>&1; then
    if ! docker info >/dev/null 2>&1; then
        DOCKER_CMD=(sudo docker)
    fi
fi

if "${DOCKER_CMD[@]}" compose version >/dev/null 2>&1; then
    COMPOSE_CMD=("${DOCKER_CMD[@]}" compose)
else
    COMPOSE_CMD=(docker-compose)
fi

TARGET_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ ! -f "${TARGET_DIR}/compose.yaml" ]; then
    EXISTING_C="$("${DOCKER_CMD[@]}" ps -a -q -f "name=^voice-bridge$" 2>/dev/null || true)"
    if [ -n "$EXISTING_C" ]; then
        TARGET_DIR="$("${DOCKER_CMD[@]}" inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$EXISTING_C" 2>/dev/null || true)"
    fi
fi

if [ -z "$TARGET_DIR" ] || [ ! -f "${TARGET_DIR}/compose.yaml" ]; then
    print_msg "${RED}[ERROR] 未定位到悟空语音安装目录，请先运行 INSTALL_VOICE.sh。${NC}"
    exit 1
fi

cd "$TARGET_DIR"
print_msg "${BLUE}[*] 定位到安装目录: ${TARGET_DIR}${NC}"

if [ -d "./state/private" ]; then
    TS="$(date +%Y%m%d_%H%M%S)"
    BACKUP_PATH="./state/private.bak_${TS}"
    cp -a ./state/private "$BACKUP_PATH"
    print_msg "${GREEN}[✓] 已备份敏感配置目录: ${BACKUP_PATH}${NC}"
fi

if [ -n "${1:-}" ]; then
    NEW_IMAGE="$1"
    if [ "$NEW_IMAGE" = "latest" ] || [[ "$NEW_IMAGE" == *":latest" ]]; then
        print_msg "${RED}[ERROR] 禁止直接更新到 :latest，请指定不可变版本标签。${NC}"
        exit 1
    fi
    if [ -f "./.env" ]; then
        grep -v '^VOICE_BRIDGE_IMAGE=' ./.env > "./.env.tmp.$$" || true
        printf "VOICE_BRIDGE_IMAGE=%s\n" "$NEW_IMAGE" >> "./.env.tmp.$$"
        mv "./.env.tmp.$$" ./.env
    fi
fi

print_msg "${BLUE}[*] 检查并拉取目标镜像...${NC}"
"${COMPOSE_CMD[@]}" pull || print_msg "${YELLOW}[WARNING] 远端拉取跳过或失败，将使用本地已有镜像继续。${NC}"

print_msg "${BLUE}[*] 正在平滑重建并启动容器（保留 state/ 数据与口令）...${NC}"
"${COMPOSE_CMD[@]}" up -d

print_msg "${GREEN}[SUCCESS] 悟空语音更新完成并已运行。${NC}"
EOF_UPDATER
    chmod +x "$tmp_file"
    mv "$tmp_file" "${dir}/UPDATE_VOICE.sh"
}

if [ -n "$TARGET_DIR" ] && [ -f "${TARGET_DIR}/compose.yaml" ] && [ -f "${TARGET_DIR}/state/data/.config.yaml" ]; then
    print_msg "${GREEN}[*] 检测到已存在的悟空语音安装目录: ${TARGET_DIR}，进入幂等更新模式...${NC}"
    cd "$TARGET_DIR"
    write_local_updater "$TARGET_DIR"
    exec bash "${TARGET_DIR}/UPDATE_VOICE.sh" "${1:-}"
fi

# -----------------------------------------------------------------
# 全新安装流程
# -----------------------------------------------------------------
INSTALL_DIR="$(ask_user "请输入悟空语音安装目录 [默认: ${DEFAULT_INSTALL_DIR}]: " "${DEFAULT_INSTALL_DIR}")"
mkdir -p "${INSTALL_DIR}"/{state/data,state/models,state/private,tls}
cd "$INSTALL_DIR"

# 探测局域网 IP（过滤回环与 Docker/虚拟网桥接口）
mapfile -t IP_LIST < <(ip -4 -o addr show scope global 2>/dev/null | awk '$2 !~ /^(docker|br-|veth|virbr|tun|tap)/ {print $4}' | cut -d/ -f1 | grep -v '^127\.' | grep -v '^169\.254\.' || true)
if [ "${#IP_LIST[@]}" -eq 0 ]; then
    LAN_IP="$(ask_user "未能自动探测局域网 IP，请手动输入本机局域网 IP: " "")"
elif [ "${#IP_LIST[@]}" -eq 1 ]; then
    LAN_IP="$(ask_user "检测到局域网 IP [${IP_LIST[0]}]，直接回车确认或输入其他 IP: " "${IP_LIST[0]}")"
else
    print_msg "${CYAN}[*] 检测到多个网卡 IP：${NC}"
    for i in "${!IP_LIST[@]}"; do
        printf "  [%d] %s\n" "$((i + 1))" "${IP_LIST[$i]}"
    done
    CHOICE="$(ask_user "请选择音箱访问本机使用的局域网 IP 序号 [默认 1]: " "1")"
    if [[ "$CHOICE" =~ ^[0-9]+$ ]] && [ "$CHOICE" -ge 1 ] && [ "$CHOICE" -le "${#IP_LIST[@]}" ]; then
        LAN_IP="${IP_LIST[$((CHOICE - 1))]}"
    else
        LAN_IP="$CHOICE"
    fi
fi

if [ -z "$LAN_IP" ]; then
    print_msg "${RED}[ERROR] 局域网 IP 不能为空。${NC}"
    exit 1
fi

HTTPS_PORT="$(ask_user "请输入管理页 HTTPS 端口 [默认: ${DEFAULT_HTTPS_PORT}]: " "${DEFAULT_HTTPS_PORT}")"

# 检查端口占用 (4399 与 HTTPS_PORT)
check_port_free() {
    local port="$1"
    if command -v ss >/dev/null 2>&1; then
        if ss -tuln | grep -qE "[:.]${port}[[:space:]]"; then
            return 1
        fi
    elif command -v lsof >/dev/null 2>&1; then
        if lsof -iTCP:"${port}" -sTCP:LISTEN -P -n >/dev/null 2>&1; then
            return 1
        fi
    fi
    return 0
}

for p in 4399 "$HTTPS_PORT"; do
    if ! check_port_free "$p"; then
        print_msg "${RED}[ERROR] 端口 ${p} 已被占用，请释放端口或调整配置后重试。${NC}"
        exit 1
    fi
done

# -----------------------------------------------------------------
# 3. AG Pro 探测与网络模板选用
# -----------------------------------------------------------------
AG_CONTAINER="$("${DOCKER_CMD[@]}" ps -q -f "name=^aura-grid-pro$" 2>/dev/null || true)"
USE_AG_NET="false"
AG_NETWORK_NAME="aura-grid-pro_aura-pro-internal"

if [ -n "$AG_CONTAINER" ]; then
    AG_NET_MODE="$("${DOCKER_CMD[@]}" inspect -f '{{.HostConfig.NetworkMode}}' "$AG_CONTAINER" 2>/dev/null || true)"
    if [ "$AG_NET_MODE" != "host" ]; then
        DETECTED_NET="$("${DOCKER_CMD[@]}" inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}' "$AG_CONTAINER" 2>/dev/null | awk '{print $1}' || true)"
        if [ -n "$DETECTED_NET" ] && [ "$DETECTED_NET" != "host" ] && [ "$DETECTED_NET" != "bridge" ]; then
            AG_NETWORK_NAME="$DETECTED_NET"
            USE_AG_NET="true"
            print_msg "${GREEN}[✓] 检测到同机 Aura Grid Pro 内部网络: ${AG_NETWORK_NAME}${NC}"
        fi
    else
        print_msg "${BLUE}[*] 检测到 Aura Grid Pro 运行在 Host 模式，将采用独立桥接模板并通过局域网 IP 连接。${NC}"
    fi
else
    print_msg "${BLUE}[*] 本机未检测到运行中的 aura-grid-pro 容器，将采用独立桥接模板。${NC}"
fi

# -----------------------------------------------------------------
# 4. TLS 证书准备（自签管理页证书 + 可选 AG CA）
# -----------------------------------------------------------------
TLS_DIR="${INSTALL_DIR}/tls"
if [ ! -f "${TLS_DIR}/server.crt" ] || [ ! -f "${TLS_DIR}/server.key" ]; then
    if ! command -v openssl >/dev/null 2>&1; then
        print_msg "${RED}[ERROR] 未安装 openssl，无法自动签发管理页 HTTPS 证书。${NC}"
        exit 1
    fi
    print_msg "${BLUE}[*] 正在为管理页自动生成自签名 HTTPS 证书 (SAN: ${LAN_IP})...${NC}"
    openssl req -x509 -nodes -newkey rsa:2048 -days 825 \
        -keyout "${TLS_DIR}/server.key" \
        -out "${TLS_DIR}/server.crt" \
        -subj "/CN=${LAN_IP}" \
        -addext "subjectAltName=IP:${LAN_IP},IP:127.0.0.1,DNS:localhost" >/dev/null 2>&1
    chmod 600 "${TLS_DIR}/server.key"
    chmod 644 "${TLS_DIR}/server.crt"
else
    print_msg "${GREEN}[✓] 复用已有管理页 HTTPS 证书。${NC}"
fi

AG_CA_CONTAINER_PATH=""
if [ ! -f "${TLS_DIR}/ca.crt" ] && [ -n "$AG_CONTAINER" ]; then
    AG_MOUNTS="$("${DOCKER_CMD[@]}" inspect --format '{{range .Mounts}}{{.Source}}{{"\n"}}{{end}}' "$AG_CONTAINER" 2>/dev/null || true)"
    while IFS= read -r m_src; do
        [ -z "$m_src" ] && continue
        if [ -f "${m_src}/ca.crt" ]; then
            cp "${m_src}/ca.crt" "${TLS_DIR}/ca.crt"
            print_msg "${GREEN}[✓] 已自动从 Aura Grid Pro 挂载目录同步 ca.crt。${NC}"
            break
        elif [ -f "${m_src}/tls/ca.crt" ]; then
            cp "${m_src}/tls/ca.crt" "${TLS_DIR}/ca.crt"
            print_msg "${GREEN}[✓] 已自动从 Aura Grid Pro tls 目录同步 ca.crt。${NC}"
            break
        fi
    done <<< "$AG_MOUNTS"
fi

if [ -f "${TLS_DIR}/ca.crt" ]; then
    AG_CA_CONTAINER_PATH="/run/tls/ca.crt"
else
    print_msg "${YELLOW}[INFO] 未找到 AG Pro CA 证书 (ca.crt)，已设为可选；配对时可在网页核对证书指纹。${NC}"
fi

# -----------------------------------------------------------------
# 5. 生成 compose.yaml、.env 与本地 UPDATE_VOICE.sh
# -----------------------------------------------------------------
cat <<EOF > "${INSTALL_DIR}/.env"
VOICE_BRIDGE_IMAGE=${DEFAULT_IMAGE}
VOICE_LAN_IP=${LAN_IP}
VOICE_HTTPS_PORT=${HTTPS_PORT}
VOICE_TLS_DIR=${TLS_DIR}
VOICE_PRO_NETWORK=${AG_NETWORK_NAME}
VOICE_AG_CA_FILE=${AG_CA_CONTAINER_PATH}
VOICE_MODEL_BASE_URL=${DEFAULT_MODEL_BASE_URL}
EOF
chmod 600 "${INSTALL_DIR}/.env"

if [ "$USE_AG_NET" = "true" ]; then
    cat <<'EOF_AG_COMPOSE' > "${INSTALL_DIR}/compose.yaml"
services:
  voice-bridge:
    image: ${VOICE_BRIDGE_IMAGE:?Set VOICE_BRIDGE_IMAGE}
    container_name: voice-bridge
    restart: unless-stopped
    environment:
      TZ: Asia/Shanghai
      VOICE_GATEWAY_TLS_CERT: /run/tls/server.crt
      VOICE_GATEWAY_TLS_KEY: /run/tls/server.key
      VOICE_AG_CA_FILE: ${VOICE_AG_CA_FILE:-}
      VOICE_MODEL_BASE_URL: ${VOICE_MODEL_BASE_URL:-}
    volumes:
      - ./state:/data/voice-bridge
      - ${VOICE_TLS_DIR:?Set VOICE_TLS_DIR}:/run/tls:ro
    ports:
      - "${VOICE_LAN_IP:?Set VOICE_LAN_IP}:4399:4399"
      - "${VOICE_LAN_IP:?Set VOICE_LAN_IP}:${VOICE_HTTPS_PORT:-19443}:8443"
    networks:
      - pro

networks:
  pro:
    external: true
    name: ${VOICE_PRO_NETWORK:-aura-grid-pro_aura-pro-internal}
EOF_AG_COMPOSE
else
    cat <<'EOF_HOST_COMPOSE' > "${INSTALL_DIR}/compose.yaml"
services:
  voice-bridge:
    image: ${VOICE_BRIDGE_IMAGE:?Set VOICE_BRIDGE_IMAGE}
    container_name: voice-bridge
    restart: unless-stopped
    environment:
      TZ: Asia/Shanghai
      VOICE_GATEWAY_TLS_CERT: /run/tls/server.crt
      VOICE_GATEWAY_TLS_KEY: /run/tls/server.key
      VOICE_AG_CA_FILE: ${VOICE_AG_CA_FILE:-}
      VOICE_MODEL_BASE_URL: ${VOICE_MODEL_BASE_URL:-}
    volumes:
      - ./state:/data/voice-bridge
      - ${VOICE_TLS_DIR:?Set VOICE_TLS_DIR}:/run/tls:ro
    ports:
      - "${VOICE_LAN_IP:?Set VOICE_LAN_IP}:4399:4399"
      - "${VOICE_LAN_IP:?Set VOICE_LAN_IP}:${VOICE_HTTPS_PORT:-19443}:8443"
EOF_HOST_COMPOSE
fi

write_local_updater "$INSTALL_DIR"

# -----------------------------------------------------------------
# 6. 镜像准备、初始化配置与模型下载、启动与健康检查
# -----------------------------------------------------------------
if ! "${DOCKER_CMD[@]}" image inspect "$DEFAULT_IMAGE" >/dev/null 2>&1; then
    print_msg "${BLUE}[*] 正在拉取镜像 ${DEFAULT_IMAGE}...${NC}"
    "${COMPOSE_CMD[@]}" pull
else
    print_msg "${GREEN}[✓] 检测到本地已有镜像 ${DEFAULT_IMAGE}。${NC}"
fi

ATTEMPT=0
MAX_RETRIES=3
while true; do
    ATTEMPT=$((ATTEMPT + 1))
    print_msg "${BLUE}[*] 正在初始化运行目录并校验语音模型 (X-ASR + KWS)...${NC}"
    if "${COMPOSE_CMD[@]}" run --rm -T voice-bridge setup --ip "$LAN_IP" </dev/null; then
        break
    fi
    if [ "${VOICE_NONINTERACTIVE:-0}" = "1" ] && [ "$ATTEMPT" -ge "$MAX_RETRIES" ]; then
        print_msg "${RED}[ERROR] 非交互模式下重试 ${MAX_RETRIES} 次后仍失败，终止安装。${NC}"
        exit 1
    fi
    RETRY="$(ask_user "模型下载或初始化失败，是否立即重试？[Y/n]: " "Y")"
    if [[ "$RETRY" =~ ^[Nn]$ ]]; then
        print_msg "${RED}[ERROR] 初始化未完成，请检查网络后重新执行本脚本。${NC}"
        exit 1
    fi
done

print_msg "${BLUE}[*] 正在启动悟空语音容器...${NC}"
"${COMPOSE_CMD[@]}" up -d </dev/null

print_msg "${BLUE}[*] 等待管理页 HTTPS 服务就绪...${NC}"
READY=0
for _ in $(seq 1 30); do
    if "${DOCKER_CMD[@]}" exec voice-bridge python3 -c "import socket; s=socket.create_connection(('127.0.0.1', 8443), 1); s.close()" </dev/null >/dev/null 2>&1; then
        READY=1
        break
    fi
    sleep 1
done

if [ "$READY" -ne 1 ]; then
    print_msg "${YELLOW}[WARNING] 容器已启动，但 8443 端口尚未在 30 秒内就绪，请检查 docker logs voice-bridge。${NC}"
fi

# -----------------------------------------------------------------
# 7. 收尾输出：管理页地址与一次性设置码
# -----------------------------------------------------------------
print_msg "\n${GREEN}==============================================================${NC}"
print_msg "${GREEN}                悟空语音（Voice_bridge）部署完成！            ${NC}"
print_msg "${GREEN}==============================================================${NC}"
print_msg "  安装目录: ${CYAN}${INSTALL_DIR}${NC}"
print_msg "  管理页面: ${CYAN}https://${LAN_IP}:${HTTPS_PORT}/gateway${NC}"
print_msg "  音箱端口: ${CYAN}ws://${LAN_IP}:4399${NC}"

if [ ! -f "${INSTALL_DIR}/state/private/gateway-admin.json" ]; then
    print_msg "\n${YELLOW}[!] 首次安装请使用下方一次性设置码（10 分钟有效）设置管理员口令：${NC}"
    "${DOCKER_CMD[@]}" exec voice-bridge python3 -m core.gateway.admin_password issue-setup </dev/null
fi

print_msg "\n${BLUE}后续操作指引：${NC}"
print_msg "  1. 浏览器打开 ${CYAN}https://${LAN_IP}:${HTTPS_PORT}/gateway${NC}（自签证书请点继续访问）。"
print_msg "  2. 进入「设备 → 管理口令」，粘贴上方设置码并设置新口令。"
print_msg "  3. 打开 Aura Grid Pro 管理页「家庭成员管理 → 语音网关授权」生成一次性配对码，回到悟空语音完成配对。"
print_msg "  4. 在「设备」页填入已刷 boot0 的音箱 IP 与 SSH 密码，完成音箱接入。"
print_msg "  5. 日常更新请在本目录执行: ${CYAN}./UPDATE_VOICE.sh${NC}\n"
