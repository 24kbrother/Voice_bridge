#!/usr/bin/env bash
set -euo pipefail

# 悟空语音（Voice_bridge）可复现构建脚本
# 默认在 Debian 构建机 root@10.0.0.60 上通过 buildx 构建并加载镜像
# 用法:
#   ./deploy/build.sh v0.1.0-beta1 [linux/amd64|linux/arm64] [--local]

TAG="${1:-v0.1.0-beta1}"
PLATFORM="${2:-linux/amd64}"
MODE="${3:-remote}"
BUILD_HOST="${VOICE_BUILD_HOST:-root@10.0.0.60}"
IMAGE_NAME="${VOICE_IMAGE_NAME:-voice-bridge:${TAG}}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SOURCE_ROOT="${VOICE_SOURCE_ROOT:-${REPO_ROOT}/../../AI_Speaker/aura_voice_bridge}"
CLIENT_SRC_DIR="${VOICE_CLIENT_SRC_DIR:-${SOURCE_ROOT}/oh2p-speaker/client}"
CLIENT_BIN_SRC="${VOICE_CLIENT_BIN_SRC:-${CLIENT_SRC_DIR}/bin/client}"
CLIENT_INIT_SRC="${VOICE_CLIENT_INIT_SRC:-${VOICE_CLIENT_SRC_DIR:+${VOICE_CLIENT_SRC_DIR}/init.sh}}"
CLIENT_INIT_SRC="${CLIENT_INIT_SRC:-${REPO_ROOT}/devices/oh2p-speaker/client/init.sh}"
BACKEND_CFG_SRC="${VOICE_BACKEND_CFG_SRC:-${SOURCE_ROOT}/examples/backend.config.yaml}"
DEFAULT_CFG_SRC="${VOICE_DEFAULT_CFG_SRC:-${SOURCE_ROOT}/xiaozhi-esp32-server/main/xiaozhi-server/config.yaml}"
SILERO_VAD_SRC="${VOICE_SILERO_VAD_SRC:-${SOURCE_ROOT}/xiaozhi-esp32-server/main/xiaozhi-server/models/snakers4_silero-vad}"
EXPECTED_CLIENT_SHA256="ec2a78a80d3ea71b8df584526a332b1872fc65aecd15f89aaee7b96ccb7101bd"

if [[ "${TAG}" == "latest" ]]; then
  echo "错误: 禁止使用 :latest 作为构建标签，请使用不可变版本 tag（如 v0.1.0-beta1）。" >&2
  exit 1
fi

if [[ ! -f "${CLIENT_BIN_SRC}" || ! -f "${CLIENT_INIT_SRC}" || ! -f "${BACKEND_CFG_SRC}" || ! -f "${DEFAULT_CFG_SRC}" ]]; then
  echo "错误: 未找到构建所需的音箱客户端或模板文件。" >&2
  exit 1
fi

ACTUAL_SHA256="$(shasum -a 256 "${CLIENT_BIN_SRC}" | awk '{print $1}')"
if [[ "${ACTUAL_SHA256}" != "${EXPECTED_CLIENT_SHA256}" ]]; then
  echo "错误: client SHA-256 校验失败: ${ACTUAL_SHA256}" >&2
  exit 1
fi

STAGING_DIR="${SCRIPT_DIR}/.staging"
cleanup() {
  rm -rf "${STAGING_DIR}"
}
trap cleanup EXIT

rm -rf "${STAGING_DIR}"
mkdir -p "${STAGING_DIR}"
cp "${CLIENT_BIN_SRC}" "${STAGING_DIR}/client"
cp "${CLIENT_INIT_SRC}" "${STAGING_DIR}/init.sh"
cp "${BACKEND_CFG_SRC}" "${STAGING_DIR}/backend.config.yaml"
cp "${DEFAULT_CFG_SRC}" "${STAGING_DIR}/config.yaml"
cp -R "${SILERO_VAD_SRC}" "${STAGING_DIR}/snakers4_silero-vad"

if [[ "${MODE}" == "--local" ]]; then
  echo "==> 本地构建 ${IMAGE_NAME} (${PLATFORM})..."
  cd "${REPO_ROOT}"
  docker buildx build --platform "${PLATFORM}" --provenance=false --load -f deploy/Dockerfile -t "${IMAGE_NAME}" .
  docker inspect --format '{{.Id}} {{join .RepoDigests ","}}' "${IMAGE_NAME}"
  exit 0
fi

echo "==> 同步构建上下文至 ${BUILD_HOST} 并构建 ${IMAGE_NAME} (${PLATFORM})..."
REMOTE_DIR="/tmp/voice-bridge-build-${TAG//[^a-zA-Z0-9._-]/_}-$$"
ssh "${BUILD_HOST}" "mkdir -p ${REMOTE_DIR}"
COPYFILE_DISABLE=1 tar -C "${REPO_ROOT}" \
  --exclude='.git' \
  --exclude='**/__pycache__' \
  --exclude='**/*.pyc' \
  --exclude='.DS_Store' \
  -cf - \
  upstream/requirements-macos.txt \
  upstream/requirements-macos.lock.txt \
  upstream/xiaozhi-esp32-server/main/xiaozhi-server \
  upstream/firmware \
  upstream/web/boards.json \
  upstream/examples/grok-bot-webhook.example.json \
  upstream/deploy/docker/zongzhu_docker.py \
  overlays \
  deploy/Dockerfile \
  deploy/Dockerfile.dockerignore \
  deploy/voice_bridge.py \
  deploy/.staging \
  | ssh "${BUILD_HOST}" "tar -C ${REMOTE_DIR} -xf -"

ssh "${BUILD_HOST}" "bash -s" <<EOF
set -euo pipefail
trap 'rm -rf "${REMOTE_DIR}"' EXIT
cd "${REMOTE_DIR}"
if [[ "${PLATFORM}" == "linux/amd64" ]]; then
  docker buildx build --platform linux/amd64 --provenance=false --load -f deploy/Dockerfile -t "${IMAGE_NAME}" .
else
  docker buildx build --builder shadow-builder --platform "${PLATFORM}" --provenance=false --load -f deploy/Dockerfile -t "${IMAGE_NAME}" .
fi
docker image inspect "${IMAGE_NAME}" --format 'ImageID={{.Id}} Arch={{.Architecture}} OS={{.Os}}'
EOF
