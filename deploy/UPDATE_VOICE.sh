#!/usr/bin/env bash
set -euo pipefail

voice_die() { printf '错误：%s\n' "$*" >&2; exit 1; }

voice_init() {
    [[ $(uname -s) == Linux && $(uname -m) == x86_64 ]] || voice_die '部署仅支持 Linux x86_64。'
    DOCKER_CMD=(docker)
    command -v docker >/dev/null || voice_die '请先安装 Docker Engine。'
    if ! docker info >/dev/null 2>&1 && command -v sudo >/dev/null; then
        DOCKER_CMD=(sudo docker)
    fi
    local engine_platform
    engine_platform="$("${DOCKER_CMD[@]}" info --format '{{.OSType}}/{{.Architecture}}')"
    [[ $engine_platform == linux/x86_64 || $engine_platform == linux/amd64 ]] ||
        voice_die '需要可访问的 Linux x86_64 Docker Engine。'
    "${DOCKER_CMD[@]}" compose version >/dev/null || voice_die '需要 Docker Compose v2。'
    COMPOSE_CMD=("${DOCKER_CMD[@]}" compose)
    command -v flock >/dev/null || voice_die '需要 flock（util-linux）。'
    umask 077
}

voice_workdir() {
    local path
    path="$("${DOCKER_CMD[@]}" container inspect --format '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' voice-bridge 2>/dev/null)" || return 1
    [[ -d "$path" ]] && (cd -P -- "$path" && pwd)
}

voice_lock() {
    exec 9>>.voice-deploy.lock
    flock -n 9 || voice_die '此安装目录正在安装或更新。'
}

voice_source() {
    SOURCE_MODE="${1:-}"
    case "$SOURCE_MODE" in
        --online)
            [[ $# == 2 && $2 =~ ^[a-zA-Z0-9][a-zA-Z0-9./:_-]*@sha256:[0-9a-f]{64}$ ]] ||
                voice_die '用法：--online 仓库/镜像@sha256:<digest>'
            ;;
        --offline)
            [[ $# == 4 && -r $2 && $3 =~ ^[0-9a-f]{64}$ && $4 =~ ^sha256:[0-9a-f]{64}$ ]] ||
                voice_die '用法：--offline 镜像归档 文件SHA256 sha256:镜像ID'
            ARCHIVE="$(realpath -- "$2")"
            ARCHIVE_SHA="$3"
            EXPECTED_ID="$4"
            ;;
        --rollback|'')
            [[ $# -le 1 ]] || voice_die '回滚和恢复无需额外参数。'
            ;;
        *)
            voice_die '请使用 --online、--offline 或 --rollback。'
            ;;
    esac
    ONLINE_IMAGE="${2:-}"
}

voice_pin() {
    local id="$1"
    [[ $id =~ ^sha256:[0-9a-f]{64}$ ]] || return 1
    printf 'voice-bridge-local:%s\n' "${id#sha256:}"
}

voice_id() {
    "${DOCKER_CMD[@]}" image inspect --format '{{.Id}}' "$1"
}

voice_prepare() {
    local platform actual_sha
    case "$SOURCE_MODE" in
        --online)
            "${DOCKER_CMD[@]}" pull --platform linux/amd64 "$ONLINE_IMAGE"
            EXPECTED_ID="$(voice_id "$ONLINE_IMAGE")"
            "${DOCKER_CMD[@]}" image tag "$EXPECTED_ID" "$(voice_pin "$EXPECTED_ID")"
            ;;
        --offline)
            actual_sha="$(sha256sum < "$ARCHIVE")"
            [[ ${actual_sha%% *} == "$ARCHIVE_SHA" ]] || voice_die '镜像归档 SHA-256 校验失败。'
            "${DOCKER_CMD[@]}" image load -i "$ARCHIVE"
            [[ $(voice_id "$EXPECTED_ID") == "$EXPECTED_ID" ]] || voice_die '本地缺少发布记录中的镜像 ID。'
            "${DOCKER_CMD[@]}" image tag "$EXPECTED_ID" "$(voice_pin "$EXPECTED_ID")"
            ;;
        *) EXPECTED_ID="$(voice_id "$1")" ;;
    esac
    TARGET_IMAGE="$(voice_pin "$EXPECTED_ID")"
    platform="$("${DOCKER_CMD[@]}" image inspect --format '{{.Os}}/{{.Architecture}}' "$TARGET_IMAGE")"
    [[ $platform == linux/amd64 && $(voice_id "$TARGET_IMAGE") == "$EXPECTED_ID" ]] ||
        voice_die '镜像 ID 或平台与预期不符。'
}

voice_compose() (
    local image="$1"
    shift
    local args=(--env-file .env -f compose.yaml)
    if [[ -n "${COMPOSE_PROJECT:-}" ]]; then args+=(-p "$COMPOSE_PROJECT"); fi
    unset VOICE_LAN_IP VOICE_HTTPS_PORT VOICE_TLS_DIR VOICE_PRO_NETWORK VOICE_AG_CA_FILE VOICE_MODEL_BASE_URL
    if [[ "${DOCKER_CMD[0]}" == sudo ]]; then
        sudo env "VOICE_BRIDGE_IMAGE=$image" docker compose "${args[@]}" "$@"
    else
        VOICE_BRIDGE_IMAGE="$image" "${COMPOSE_CMD[@]}" "${args[@]}" "$@"
    fi
)

voice_setting() {
    if [[ -f .env ]]; then
        sed -n "s/^$1=//p" .env | tail -n 1
    fi
}

voice_write_env() {
    local tmp
    tmp="$(mktemp .env.XXXXXX)" || return 1
    if ! {
        if [[ -f .env ]]; then
            sed -E "${3:+/^VOICE_DEPLOY_OFFLINE=/d;}"'/^(export[[:space:]]+)?[[:space:]]*VOICE_(BRIDGE|ROLLBACK)_IMAGE[[:space:]]*=/d' .env
        fi &&
        printf 'VOICE_BRIDGE_IMAGE=%s\n' "$1" &&
        if [[ -n ${2:-} ]]; then printf 'VOICE_ROLLBACK_IMAGE=%s\n' "$2"; fi &&
        if [[ -n ${3:-} ]]; then printf 'VOICE_DEPLOY_OFFLINE=%s\n' "$3"; fi
    } > "$tmp" || ! mv -f -- "$tmp" .env; then
        rm -f -- "$tmp"
        return 1
    fi
}

voice_wait() {
    local id="$1" attempt
    for ((attempt = 0; attempt < 60; attempt++)); do
        if [[ $("${DOCKER_CMD[@]}" container inspect --format '{{.Image}} {{.State.Running}}' voice-bridge 2>/dev/null) == "$id true" ]] &&
            "${DOCKER_CMD[@]}" exec voice-bridge python3 -c 'import socket, ssl, urllib.request
with urllib.request.urlopen("https://127.0.0.1:8443/gateway", context=ssl._create_unverified_context(), timeout=2) as response:
    assert response.status == 200
with socket.create_connection(("127.0.0.1", 4399), timeout=2):
    pass' >/dev/null 2>&1; then
            return 0
        fi
        sleep 1
    done
    return 1
}

voice_up() {
    local image="$1" id="$2"
    voice_compose "$image" up -d --no-deps --pull never voice-bridge </dev/null && voice_wait "$id"
}

voice_restore() {
    trap - INT TERM
    if voice_up "$OLD_IMAGE" "$OLD_ID"; then
        voice_die "更新失败，已恢复 $OLD_ID。"
    fi
    voice_die "更新失败，恢复未通过就绪检查。旧镜像 $OLD_IMAGE，详见 docker logs voice-bridge。"
}

voice_update() {
    local current_ref previous_ref saved_ref configured_image
    [[ -f .env && -f compose.yaml && -d state ]] || voice_die '安装目录缺少 .env、compose.yaml 或 state。'
    current_ref="$(voice_setting VOICE_BRIDGE_IMAGE)"
    previous_ref="$(voice_setting VOICE_ROLLBACK_IMAGE)"
    configured_image="$(voice_compose voice-bridge:deploy-probe config --images voice-bridge)"
    [[ $configured_image == voice-bridge:deploy-probe ]] ||
        voice_die 'Compose 的 voice-bridge 服务需要从 VOICE_BRIDGE_IMAGE 读取镜像。'
    OLD_ID="$("${DOCKER_CMD[@]}" container inspect --format '{{.Image}}' voice-bridge 2>/dev/null || true)"
    if [[ -n "$OLD_ID" ]]; then
        [[ $(voice_workdir) == "$PWD" ]] ||
            voice_die '容器属于其他 Compose 工作目录。'
        COMPOSE_PROJECT="$("${DOCKER_CMD[@]}" container inspect --format '{{index .Config.Labels "com.docker.compose.project"}}' voice-bridge)"
        [[ $COMPOSE_PROJECT =~ ^[a-z0-9][a-z0-9_-]*$ ]] || voice_die '找不到原 Compose 项目名称。'
    fi
    # 已提交的本地镜像引用也用于恢复上次意外中断的切换。
    if [[ $current_ref == voice-bridge-local:* ]]; then
        OLD_ID="$(voice_id "$current_ref")"
        [[ $(voice_pin "$OLD_ID") == "$current_ref" ]] || voice_die '已安装镜像的本地引用已被修改。'
    fi
    [[ -n "$OLD_ID" ]] || voice_die '缺少可用于恢复的旧镜像，请重新运行安装脚本。'
    OLD_IMAGE="$(voice_pin "$OLD_ID")"
    "${DOCKER_CMD[@]}" image tag "$OLD_ID" "$OLD_IMAGE"

    case "$SOURCE_MODE" in
        --rollback)
            [[ $previous_ref == voice-bridge-local:* && $(voice_pin "$(voice_id "$previous_ref")") == "$previous_ref" ]] ||
                voice_die '缺少有效的上一版本镜像。'
            saved_ref="$previous_ref"
            ;;
        '') saved_ref="$OLD_IMAGE" ;;
        *) saved_ref='' ;;
    esac
    voice_prepare "$saved_ref"
    if [[ "$EXPECTED_ID" == "$OLD_ID" ]]; then
        voice_up "$OLD_IMAGE" "$OLD_ID" || voice_die '当前版本未通过就绪检查。'
        voice_write_env "$OLD_IMAGE" "$previous_ref"
        printf '当前版本已就绪：%s\n' "$OLD_ID"
        return
    fi

    if [[ "$SOURCE_MODE" != --rollback ]]; then
        voice_compose "$TARGET_IMAGE" run --rm -T --no-deps --pull never voice-bridge check-models </dev/null ||
            voice_die '候选镜像的模型预检失败，当前服务保持运行。'
    fi
    if [[ -d state/private ]]; then
        local backup
        backup="$(mktemp -d .voice-private.XXXXXX)"
        cp -a -- state/private "$backup/"
        printf '私有配置备份：%s\n' "$backup"
    fi
    voice_write_env "$OLD_IMAGE" "$previous_ref"
    trap voice_restore INT TERM
    if ! voice_up "$TARGET_IMAGE" "$EXPECTED_ID" || ! voice_write_env "$TARGET_IMAGE" "$OLD_IMAGE"; then
        voice_restore
    fi
    trap - INT TERM
    printf '切换完成：%s\n' "$EXPECTED_ID"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    voice_source "$@"
    voice_init
    target="${VOICE_INSTALL_DIR:-}"
    if [[ -z "$target" ]]; then
        if [[ -f ./compose.yaml ]]; then
            target="$PWD"
        elif [[ -f "$(dirname "$0")/compose.yaml" ]]; then
            target="$(dirname "$0")"
        else
            target="$(voice_workdir || true)"
        fi
    fi
    [[ -n "$target" && -d "$target" ]] || voice_die '找不到安装目录，请设置 VOICE_INSTALL_DIR。'
    cd -P -- "$target"
    voice_lock
    voice_update
fi
