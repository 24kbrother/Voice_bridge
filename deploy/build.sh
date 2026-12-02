#!/usr/bin/env bash
set -euo pipefail

# 悟空语音（Voice_bridge）候选镜像构建脚本
# 默认在 Debian 构建机 root@10.0.0.60 上通过 buildx 构建并加载镜像
# 用法:
#   ./deploy/build.sh v0.1.0-beta1 [linux/amd64] [--local]

TAG="${1:-}"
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

if [[ ! "$TAG" =~ ^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}$ || "$TAG" == latest ||
      ! "$IMAGE_NAME" =~ ^[a-zA-Z0-9][a-zA-Z0-9./:_-]*:$TAG$ ||
      "${IMAGE_NAME##*:}" != "$TAG" || "$PLATFORM" != linux/amd64 ||
      ( "$MODE" != remote && "$MODE" != --local ) || $# -gt 3 ]]; then
  printf '用法：%s <唯一版本标签> [linux/amd64] [--local]\n' "$0" >&2
  exit 1
fi
cd "$REPO_ROOT"
REVISION="$(git rev-parse HEAD)"
if [[ -n "$(git status --porcelain --untracked-files=no -- deploy upstream overlays devices/oh2p-speaker)" ]]; then
  printf '构建输入含未提交改动，镜像的 Git 标签只记录基础提交 %s。\n' "$REVISION" >&2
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

CONTEXT="$(mktemp -d)"
REMOTE_DIR=""
cleanup() {
  if [[ -n "$REMOTE_DIR" ]]; then
    ssh "$BUILD_HOST" "rm -rf -- '$REMOTE_DIR'" || true
  fi
  rm -rf -- "$CONTEXT"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
umask 077

# 仅拷贝 Dockerfile 用到的受 Git 跟踪源码，排除工作目录中的运行数据。
git ls-files -z -- \
  upstream/requirements-macos.txt upstream/requirements-macos.lock.txt \
  upstream/xiaozhi-esp32-server/main/xiaozhi-server upstream/firmware upstream/web/boards.json \
  upstream/examples/grok-bot-webhook.example.json upstream/deploy/docker/zongzhu_docker.py overlays \
  ':!upstream/xiaozhi-esp32-server/main/xiaozhi-server/data/**' \
  ':!upstream/xiaozhi-esp32-server/main/xiaozhi-server/tmp/**' \
  ':!upstream/xiaozhi-esp32-server/main/xiaozhi-server/models/sherpa-onnx-*/**' \
  | COPYFILE_DISABLE=1 tar -cf - --null -T - | tar -xf - -C "$CONTEXT"
mkdir -p "$CONTEXT/deploy/.staging"
STAGING_DIR="$CONTEXT/deploy/.staging"
cp deploy/Dockerfile deploy/Dockerfile.dockerignore deploy/voice_bridge.py "$CONTEXT/deploy/"
cp "$CLIENT_BIN_SRC" "$STAGING_DIR/client"
cp "$CLIENT_INIT_SRC" "$STAGING_DIR/init.sh"
for file in hubconf.py src/silero_vad/{__init__,model,utils_vad}.py src/silero_vad/data/{__init__.py,silero_vad.onnx}; do
  dest="$STAGING_DIR/snakers4_silero-vad/$file"
  mkdir -p "$(dirname "$dest")"
  cp "$SILERO_VAD_SRC/$file" "$dest"
done

# 工具箱模板也可能含凭据。在本机生成可分发的模板，再传给构建机。
python3 - "$BACKEND_CFG_SRC" "$DEFAULT_CFG_SRC" "$STAGING_DIR" <<'PYTHON'
import sys
from pathlib import Path

import yaml

credential_fields = {
    "auth_key", "api_key", "api_secret", "apikey", "access_token", "password",
    "secret", "secret_id", "secret_key", "token", "personal_access_token",
    "app_id", "appid", "appkey", "access_key_id", "access_key_secret",
}

def sanitize(node):
    if isinstance(node, dict):
        for key, value in node.items():
            if str(key).lower() in credential_fields:
                node[key] = ""
            else:
                sanitize(value)
    elif isinstance(node, list):
        for value in node:
            sanitize(value)

for source, name in zip(sys.argv[1:3], ("backend.config.yaml", "config.yaml")):
    config = yaml.safe_load(Path(source).read_text(encoding="utf-8"))
    if not isinstance(config, dict):
        sys.exit(f"模板必须是 YAML 映射: {source}")
    sanitize(config)
    Path(sys.argv[3], name).write_text(
        yaml.safe_dump(config, allow_unicode=True, sort_keys=False), encoding="utf-8"
    )
PYTHON
(
  cd "$STAGING_DIR"
  shasum -a 256 client init.sh backend.config.yaml config.yaml snakers4_silero-vad/src/silero_vad/data/silero_vad.onnx
)

build_image() {
  if docker image inspect "$IMAGE_NAME" >/dev/null 2>&1; then
    printf '镜像标签已存在：%s，请使用新标签。\n' "$IMAGE_NAME" >&2
    return 1
  fi
  docker buildx build --platform linux/amd64 --provenance=false --load -f deploy/Dockerfile \
    --label "org.opencontainers.image.revision=$REVISION" -t "$IMAGE_NAME" .
  docker image inspect "$IMAGE_NAME" --format 'ImageID={{.Id}} Platform={{.Os}}/{{.Architecture}}'
}

if [[ "$MODE" == --local ]]; then
  cd "$CONTEXT"
  build_image
else
  printf '构建机 %s，候选镜像 %s，Git %s\n' "$BUILD_HOST" "$IMAGE_NAME" "$REVISION"
  REMOTE_DIR="$(ssh "$BUILD_HOST" 'umask 077; mktemp -d /tmp/voice-bridge-build.XXXXXXXX')"
  [[ "$REMOTE_DIR" =~ ^/tmp/voice-bridge-build\.[a-zA-Z0-9]+$ ]] || { REMOTE_DIR=""; exit 1; }
  COPYFILE_DISABLE=1 tar -C "$CONTEXT" -cf - . | ssh "$BUILD_HOST" "tar -xf - -C '$REMOTE_DIR'"
  ssh "$BUILD_HOST" "cd '$REMOTE_DIR' && IMAGE_NAME='$IMAGE_NAME' REVISION='$REVISION' bash -s" <<REMOTE
set -euo pipefail
$(declare -f build_image)
build_image
REMOTE
fi
