#!/usr/bin/env bash
set -euo pipefail

version="${1:-}"
output="${2:-}"
mode="${3:-remote}"
base="${VOICE_NAS_BASE_IMAGE:-voice-bridge:v0.1.0-beta3}"
host="${VOICE_BUILD_HOST:-root@10.0.0.60}"
if [[ ! $version =~ ^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}$ || $version == latest ||
      ! $base =~ ^[a-zA-Z0-9][a-zA-Z0-9./:_-]*:[a-zA-Z0-9_][a-zA-Z0-9_.-]*$ ||
      -z $output || -e $output || ( "$mode" != remote && "$mode" != --local ) || $# -gt 3 ]]; then
  printf '用法：%s <NAS版本标签> <新输出目录> [--local]\n' "$0" >&2
  exit 1
fi
image="voice-bridge-nas:$version"
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/.." && pwd)"
revision="$(git -C "$repo_root" rev-parse HEAD)"
umask 077

engine() {
  if [[ "$mode" == --local ]]; then
    docker "$@"
  else
    # 所有参数来自上面的版本校验或脚本常量，须保留模板中的空格及引号。
    local args
    printf -v args ' %q' "$@"
    ssh "$host" "docker$args"
  fi
}

base_id="$(engine image inspect --format '{{.Id}}' "$base")"
[[ $(engine image inspect --format '{{.Os}}/{{.Architecture}}' "$base") == linux/amd64 ]]
if engine image inspect "$image" >/dev/null 2>&1; then
  printf '镜像标签已存在：%s，请选择新标签。\n' "$image" >&2
  exit 1
fi

COPYFILE_DISABLE=1 tar -C "$repo_root" -cf - deploy/Dockerfile.nas deploy/Dockerfile.nas.dockerignore deploy/voice_bridge.py |
  engine buildx build --builder default --platform linux/amd64 --provenance=false --load \
    -f deploy/Dockerfile.nas --build-arg "BASE_IMAGE=$base" --build-arg "REVISION=$revision" -t "$image" -

mkdir -- "$output"
trap 'rm -f -- "$output/voice-bridge-nas.tar.gz.part"' EXIT
engine image save "$image" | gzip -1 > "$output/voice-bridge-nas.tar.gz.part"
mv -- "$output/voice-bridge-nas.tar.gz.part" "$output/voice-bridge-nas.tar.gz"
sed "s/__VERSION__/$version/g" "$script_dir/compose.nas.yaml.tpl" > "$output/docker-compose.yml"
cp -- "$script_dir/NAS-安装.md" "$output/安装.md"
engine image inspect --format 'Image={{.Id}} Platform={{.Os}}/{{.Architecture}} Bytes={{.Size}}' "$image" > "$output/RELEASE.txt"
printf 'Base=%s\nRevision=%s\nTag=%s\n' "$base_id" "$revision" "$image" >> "$output/RELEASE.txt"
(
  cd "$output"
  shasum -a 256 voice-bridge-nas.tar.gz docker-compose.yml 安装.md RELEASE.txt > SHA256SUMS
)
