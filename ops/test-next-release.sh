#!/usr/bin/env bash
# 验证构建尚未完成时的线上产物、切换成功以及新产物探活失败后的回滚。
set -euo pipefail
source "$(dirname "$0")/next-release.sh"

TMP_BASE=$(cd "${TMPDIR:-/tmp}" && pwd -P)
ROOT=$(mktemp -d "$TMP_BASE/notelab-next-test.XXXXXXXX")
[[ "$ROOT" == "$TMP_BASE"/notelab-next-test.* ]] || exit 1
trap 'rm -rf -- "$ROOT"' EXIT
DRY_RUN=0
LIVE="$ROOT/repo"
mkdir -p "$LIVE/.next" "$LIVE/node_modules" "$LIVE/packages/shared"
echo old > "$LIVE/.next/BUILD_ID"
echo '{"name":"next-release-fixture"}' > "$LIVE/package.json"
echo 'module.exports = "shared"' > "$LIVE/packages/shared/index.js"
ln -s ../packages/shared "$LIVE/node_modules/shared"
cd "$LIVE"
git init -q
git add package.json packages
git -c user.name=Test -c user.email=test@example.invalid commit -qm fixture

log() { :; }
warn() { :; }
die() { echo "$*" >&2; exit 1; }
run_build() ( eval "$2" || die "模拟构建失败" )

npm() {
  [ "$(cat "$LIVE/.next/BUILD_ID")" = "$EXPECTED_LIVE" ] || die "构建覆盖了线上产物"
  [ "$(pwd -P)" != "$LIVE" ] || die "构建在生产工作目录里运行"
  [ "$(node -p 'require("shared")')" = shared ] || die "工作区依赖链接失效"
  mkdir -p .next/server
  [ "$NEXT_FIXTURE" != broken ] || return 1
  echo "$NEXT_FIXTURE" > .next/BUILD_ID
  echo '{}' > .next/routes-manifest.json
  echo 'console.log(require("shared"))' > .next/server/check.cjs
}

restart_next() {
  [ "$(cat "$LIVE/.next/BUILD_ID")" != unhealthy ] && [ "$(node "$LIVE/.next/server/check.cjs")" = shared ]
}

EXPECTED_LIVE=old NEXT_FIXTURE=first run_next_release fixture http://127.0.0.1/
[ -d .next ] && [ ! -L .next ] && [ "$(cat .next/BUILD_ID)" = first ]

if (EXPECTED_LIVE=first NEXT_FIXTURE=broken run_next_release fixture http://127.0.0.1/); then
  die "构建失败返回了成功"
fi
[ "$(cat .next/BUILD_ID)" = first ]

if (EXPECTED_LIVE=first NEXT_FIXTURE=unhealthy run_next_release fixture http://127.0.0.1/); then
  die "探活失败的构建返回了成功"
fi
[ "$(cat .next/BUILD_ID)" = first ]

EXPECTED_LIVE=first NEXT_FIXTURE=second run_next_release fixture http://127.0.0.1/
[ "$(cat .next/BUILD_ID)" = second ]
shopt -s nullglob
releases=("$ROOT/scratch/notelab-next/fixture"/release.*)
workdirs=("$ROOT/scratch/notelab-next/fixture"/build.*)
[ "${#releases[@]}" = 1 ] && [ "${#workdirs[@]}" = 0 ]
echo '隔离构建、产物切换、探活回滚通过'
