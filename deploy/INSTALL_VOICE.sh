#!/usr/bin/env bash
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
    elif ( : </dev/tty ) 2>/dev/null; then
        read -r -p "$prompt" val </dev/tty || true
    fi
    printf "%s\n" "${val:-$default_val}"
}

configure_install() {
    if [[ -n "${VOICE_LAN_IP:-}" ]]; then
        LAN_IP="$VOICE_LAN_IP"
    else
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

    fi
    if [[ ! "$LAN_IP" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]]; then
        print_msg "${RED}[ERROR] 请输入有效的局域网 IPv4 地址。${NC}"
        exit 1
    fi

    HTTPS_PORT="$(ask_user "请输入管理页 HTTPS 端口 [默认: ${DEFAULT_HTTPS_PORT}]: " "${DEFAULT_HTTPS_PORT}")"

    [[ "$HTTPS_PORT" =~ ^[0-9]{1,5}$ ]] && ((10#$HTTPS_PORT >= 1 && 10#$HTTPS_PORT <= 65535 && 10#$HTTPS_PORT != 4399)) ||
        voice_die 'HTTPS 端口应为 1–65535，且应避开 4399。'

    # 检查端口占用 (4399 与 HTTPS_PORT)
    check_port_free() {
        local port="$1"
        if command -v ss >/dev/null 2>&1; then
            if ss -tln | grep -E "[:.]${port}[[:space:]]" >/dev/null; then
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
    TLS_DIR="./tls"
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
    # 5. 生成 compose.yaml 和 .env
    # -----------------------------------------------------------------
    [[ "$DEFAULT_MODEL_BASE_URL" != *$'\n'* && "$DEFAULT_MODEL_BASE_URL" != *$'\r'* ]] ||
        voice_die '模型地址应为单行 URL。'
    local env_tmp
    env_tmp="$(mktemp .env.XXXXXX)"
    cat <<EOF > "$env_tmp"
VOICE_LAN_IP=${LAN_IP}
VOICE_HTTPS_PORT=${HTTPS_PORT}
VOICE_TLS_DIR=${TLS_DIR}
VOICE_PRO_NETWORK=${AG_NETWORK_NAME}
VOICE_AG_CA_FILE=${AG_CA_CONTAINER_PATH}
VOICE_MODEL_BASE_URL=${DEFAULT_MODEL_BASE_URL}
EOF

    if [[ "$USE_AG_NET" == true ]]; then
        cp -- "${SCRIPT_DIR}/compose.ag-net.yaml.tpl" compose.yaml
    else
        cp -- "${SCRIPT_DIR}/compose.host-ag.yaml.tpl" compose.yaml
    fi
    mv -f -- "$env_tmp" .env
}

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${SCRIPT_DIR}/UPDATE_VOICE.sh"
voice_source "$@"
voice_init

DEFAULT_INSTALL_DIR="${VOICE_INSTALL_DIR:-/opt/voice-bridge}"
DEFAULT_HTTPS_PORT="${VOICE_HTTPS_PORT:-19443}"
DEFAULT_MODEL_BASE_URL="${VOICE_MODEL_BASE_URL-https://auragrid.cn/download/voice-models}"
EXISTING_DIR="$(voice_workdir || true)"
INSTALL_DIR="${VOICE_INSTALL_DIR:-${EXISTING_DIR:-}}"
if [[ -z "$INSTALL_DIR" ]]; then
    INSTALL_DIR="$(ask_user "安装目录 [${DEFAULT_INSTALL_DIR}]: " "$DEFAULT_INSTALL_DIR")"
fi
if [[ ! -d "$INSTALL_DIR" && ( -z "$SOURCE_MODE" || "$SOURCE_MODE" == --rollback ) ]]; then
    voice_die '首次安装需要 --online 或 --offline。'
fi
mkdir -p -- "$INSTALL_DIR"
cd -P -- "$INSTALL_DIR"
INSTALL_DIR="$PWD"
voice_lock
EXISTING_DIR="$(voice_workdir || true)"
if "${DOCKER_CMD[@]}" container inspect voice-bridge >/dev/null 2>&1 && [[ "$EXISTING_DIR" != "$PWD" ]]; then
    voice_die '已有 voice-bridge 容器，且未匹配本安装目录。'
fi
if [[ -n "$EXISTING_DIR" && -f state/data/.config.yaml ]]; then
    voice_update
    LAN_IP="$(voice_setting VOICE_LAN_IP)"
    HTTPS_PORT="$(voice_setting VOICE_HTTPS_PORT)"
else
    [[ "$SOURCE_MODE" != --rollback ]] || voice_die '缺少可回滚的实例。'
    if [[ -f compose.yaml && -f .env ]]; then
        LAN_IP="$(voice_setting VOICE_LAN_IP)"
        HTTPS_PORT="$(voice_setting VOICE_HTTPS_PORT)"
        [[ -n "$LAN_IP" && -n "$HTTPS_PORT" ]] || voice_die '已有安装缺少 LAN IP 或 HTTPS 端口。'
    elif [[ -e compose.yaml || -e .env || -n "$EXISTING_DIR" ]]; then
        voice_die '发现不完整的 Compose 配置，请核对现有文件后重试。'
    else
        [[ -n "$SOURCE_MODE" ]] || voice_die '首次安装需要 --online 或 --offline。'
        mkdir -p state/{data,models,private} tls
        configure_install
    fi

    current_ref="$(voice_setting VOICE_BRIDGE_IMAGE)"
    if [[ -z "$SOURCE_MODE" && "$current_ref" != voice-bridge-local:* ]]; then
        voice_die '请重新提供首次安装的 --online 或 --offline 参数。'
    fi
    voice_prepare "$current_ref"
    [[ "$(voice_compose "$TARGET_IMAGE" config --images voice-bridge)" == "$TARGET_IMAGE" ]] ||
        voice_die 'Compose 的 voice-bridge 服务需要从 VOICE_BRIDGE_IMAGE 读取镜像。'
    INSTALL_OFFLINE=0
    if [[ "$SOURCE_MODE" == --offline || "${VOICE_OFFLINE_MODELS:-0}" == 1 ||
          ( -z "$SOURCE_MODE" && "$(voice_setting VOICE_DEPLOY_OFFLINE)" == 1 ) ]]; then
        INSTALL_OFFLINE=1
    fi
    voice_write_env "$TARGET_IMAGE" "" "$INSTALL_OFFLINE"
    voice_compose "$TARGET_IMAGE" run --rm -T --no-deps --pull never -e "VOICE_OFFLINE_MODELS=$INSTALL_OFFLINE" voice-bridge setup --ip "$LAN_IP" </dev/null
    if ! voice_up "$TARGET_IMAGE" "$EXPECTED_ID"; then
        voice_die '网关未通过就绪检查，请查看 docker logs voice-bridge 后重试。'
    fi
fi

if [[ ! "${SCRIPT_DIR}/UPDATE_VOICE.sh" -ef "$PWD/UPDATE_VOICE.sh" ]]; then
    updater="$(mktemp .UPDATE_VOICE.XXXXXX)"
    cat "${SCRIPT_DIR}/UPDATE_VOICE.sh" > "$updater"
    chmod 700 "$updater"
    mv -f -- "$updater" UPDATE_VOICE.sh
fi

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
print_msg "  5. 日常更新请在本目录执行: ${CYAN}./UPDATE_VOICE.sh --online <镜像@sha256:摘要>${NC}\n"
