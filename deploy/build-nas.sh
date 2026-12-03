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

context="$(mktemp -d)"
cleanup() {
  rm -rf -- "$context"
  if [[ -d "$output" ]]; then rm -f -- "$output/voice-bridge-nas.tar.gz.part"; fi
}
trap cleanup EXIT
mkdir -p "$context/deploy" "$context/nas-models" "$context/upstream" "$context/overlays/xiaozhi-server/core/gateway"
cp -- "$script_dir"/{Dockerfile.nas,Dockerfile.nas.dockerignore,voice_bridge.py,requirements-nas.txt} "$context/deploy/"
cp -- "$repo_root/upstream/requirements-macos.lock.txt" "$context/upstream/"
cp -- "$repo_root/overlays/xiaozhi-server/core/http_server.py" "$context/overlays/xiaozhi-server/core/"
cp -- "$repo_root/overlays/xiaozhi-server/core/gateway/admin_password.py" "$context/overlays/xiaozhi-server/core/gateway/"

if [[ -n "${VOICE_NAS_MODEL_DIR:-}" ]]; then
  python3 - "$script_dir/voice_bridge.py" "$VOICE_NAS_MODEL_DIR" "$context/nas-models" <<'PYTHON'
import ast
import hashlib
from pathlib import Path
import shutil
import sys

entrypoint, source, destination = (Path(arg) for arg in sys.argv[1:])
wanted = {"XASR", "KWS", "XASR_SHA256", "KWS_SHA256"}
values = {}
for statement in ast.parse(entrypoint.read_text()).body:
    if isinstance(statement, ast.Assign):
        for target in statement.targets:
            if isinstance(target, ast.Name) and target.id in wanted:
                values[target.id] = ast.literal_eval(statement.value)
for family in ("XASR", "KWS"):
    directory = values[family]
    (destination / directory).mkdir()
    for filename, expected in values[f"{family}_SHA256"].items():
        source_file = source / directory / filename
        dest_file = destination / directory / filename
        shutil.copyfile(source_file, dest_file)
        digest = hashlib.sha256()
        with dest_file.open("rb") as handle:
            for chunk in iter(lambda: handle.read(1 << 20), b""):
                digest.update(chunk)
        if digest.hexdigest() != expected:
            sys.exit(f"模型 SHA-256 校验失败: {source_file}")
PYTHON
fi

COPYFILE_DISABLE=1 tar -C "$context" -cf - deploy nas-models upstream overlays |
  engine buildx build --builder default --platform linux/amd64 --provenance=false --load \
    -f deploy/Dockerfile.nas --build-arg "BASE_IMAGE=$base" --build-arg "REVISION=$revision" -t "$image" -

mkdir -- "$output"
engine image save "$image" | gzip -1 > "$output/voice-bridge-nas.tar.gz.part"
mv -- "$output/voice-bridge-nas.tar.gz.part" "$output/voice-bridge-nas.tar.gz"
sed "s/__VERSION__/$version/g" "$script_dir/compose.nas.yaml.tpl" > "$output/docker-compose.yml"
cp -- "$script_dir/install.md" "$output/install.md"
engine image inspect --format 'Image={{.Id}} Platform={{.Os}}/{{.Architecture}} Bytes={{.Size}}' "$image" > "$output/RELEASE.txt"
printf 'Base=%s\nRevision=%s\nTag=%s\n' "$base_id" "$revision" "$image" >> "$output/RELEASE.txt"
(
  cd "$output"
  shasum -a 256 voice-bridge-nas.tar.gz docker-compose.yml install.md RELEASE.txt > SHA256SUMS
)
