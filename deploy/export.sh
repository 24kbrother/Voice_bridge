#!/usr/bin/env bash
set -euo pipefail

image="${1:-}"
output="${2:-}"
mode="${3:-remote}"
if [[ ! $image =~ ^[a-zA-Z0-9][a-zA-Z0-9./:_-]*:[a-zA-Z0-9_][a-zA-Z0-9_.-]*$ ||
      $image == *:latest || -z $output || -e $output ||
      ( "$mode" != remote && "$mode" != --local ) || $# -gt 3 ]]; then
    printf '用法：%s <构建时的镜像:标签> <新输出目录> [--local]\n' "$0" >&2
    exit 1
fi

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
umask 077
mkdir -- "$output"
cleanup() {
    rm -f -- "$output/voice-bridge.tar.part"
}
trap cleanup EXIT

format='{{.Id}} {{.Os}}/{{.Architecture}} {{index .Config.Labels "org.opencontainers.image.revision"}} {{.Size}}'
build_host="${VOICE_BUILD_HOST:-root@10.0.0.60}"
if [[ "$mode" == --local ]]; then
    info="$(docker image inspect --format "$format" "$image")"
else
    info="$(ssh "$build_host" "docker image inspect --format '$format' '$image'")"
fi
read -r id platform revision size <<< "$info"
[[ $platform == linux/amd64 && $id =~ ^sha256:[0-9a-f]{64}$ && $revision =~ ^[0-9a-f]{40}$ ]]
# 用 ID 导出，确保即使标签在检查后被改动，归档仍对应发布记录。
if [[ "$mode" == --local ]]; then
    docker image save "$id" > "$output/voice-bridge.tar.part"
else
    ssh "$build_host" "docker image save '$id'" > "$output/voice-bridge.tar.part"
fi
mv -- "$output/voice-bridge.tar.part" "$output/voice-bridge.tar"
cp -- "$script_dir"/{INSTALL_VOICE.sh,UPDATE_VOICE.sh,compose.ag-net.yaml.tpl,compose.host-ag.yaml.tpl} "$output/"
(
    cd -- "$output"
    shasum -a 256 voice-bridge.tar INSTALL_VOICE.sh UPDATE_VOICE.sh compose.*.yaml.tpl > SHA256SUMS
)
read -r archive_sha _ < "$output/SHA256SUMS"
cat > "$output/RELEASE.txt" <<RELEASE
source=$image
git=$revision
platform=$platform
image_id=$id
image_size_bytes=$size
archive_sha256=$archive_sha

bash INSTALL_VOICE.sh --offline voice-bridge.tar $archive_sha $id
bash UPDATE_VOICE.sh --offline voice-bridge.tar $archive_sha $id
RELEASE
cat -- "$output/RELEASE.txt"
