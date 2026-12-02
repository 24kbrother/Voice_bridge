#!/usr/bin/env bash
# =================================================================
# 悟空语音（Voice_bridge）— 本地无损自动更新脚本
# 特性: 自动定位目录、更新前备份 state/private/、保留 state/ 数据
# =================================================================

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

if ! command -v docker >/dev/null 2>&1; then
    print_msg "${RED}[ERROR] 未检测到 Docker。${NC}"
    exit 1
fi

if "${DOCKER_CMD[@]}" compose version >/dev/null 2>&1; then
    COMPOSE_CMD=("${DOCKER_CMD[@]}" compose)
elif command -v docker-compose >/dev/null 2>&1; then
    if [ "${DOCKER_CMD[0]}" = "sudo" ]; then
        COMPOSE_CMD=(sudo docker-compose)
    else
        COMPOSE_CMD=(docker-compose)
    fi
else
    print_msg "${RED}[ERROR] 未检测到 docker compose。${NC}"
    exit 1
fi

TARGET_DIR=""
if [ -f "./compose.yaml" ] && [ -d "./state" ]; then
    TARGET_DIR="$(pwd)"
else
    SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
    if [ -f "${SCRIPT_DIR}/compose.yaml" ] && [ -d "${SCRIPT_DIR}/state" ]; then
        TARGET_DIR="$SCRIPT_DIR"
    else
        EXISTING_C="$("${DOCKER_CMD[@]}" ps -a -q -f "name=^voice-bridge$" 2>/dev/null || true)"
        if [ -n "$EXISTING_C" ]; then
            TARGET_DIR="$("${DOCKER_CMD[@]}" inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$EXISTING_C" 2>/dev/null || true)"
        fi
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
