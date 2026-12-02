#!/usr/bin/env bash
# 在独立工作目录构建 Next 应用。由 sync-deploy.sh 在持有部署锁时调用。

switch_next_link() {  # $1=线上 .next 的父目录 $2=已完成的产物目录
  local app=$1 output=$2 link_dir
  link_dir=$(mktemp -d "$app/.next-link.XXXXXXXX") || return 1
  if ln -s -- "$output" "$link_dir/current" && mv -Tf -- "$link_dir/current" "$app/.next"; then
    rmdir -- "$link_dir"
    return 0
  fi
  rm -f -- "$link_dir/current"
  rmdir -- "$link_dir"
  return 1
}

restart_next() {
  local name=$1 probe=$2
  pm2 restart "$name" --update-env >/dev/null 2>&1 || return 1
  log "  pm2 $name 已重启"
  wait_http "$probe" 40 '[23][0-9][0-9]'
}

prepare_next_source() {
  local stage=$1 app_path=$2 dir file
  git archive HEAD | tar -xf - -C "$stage" || die "无法准备 Next 构建快照"
  for dir in . "$app_path"; do
    [ -d "$stage/$dir" ] || continue
    # npm 的工作区别名使用相对链接，在快照中继续指向快照内源码。
    if [ -d "$dir/node_modules" ] && [ ! -e "$stage/$dir/node_modules" ]; then
      cp -al -- "$dir/node_modules" "$stage/$dir/node_modules" || die "无法准备 Next 构建依赖"
    fi
    for file in .env .env.local .env.production .env.production.local; do
      if [ -f "$dir/$file" ]; then
        cp -p -- "$dir/$file" "$stage/$dir/$file" || die "无法准备 Next 构建环境"
      fi
    done
  done
}

activate_next_release() {
  local app=$1 ready=$2 store=$3 name=$4 probe=$5 previous= migrated=0 current
  if [ -L "$app/.next" ]; then
    current=$(readlink -f -- "$app/.next")
    [[ "$current" == "$store"/release.* && -d "$current" ]] || die "当前 .next 链接指向未知位置：$app"
    previous=$current
  elif [ -d "$app/.next" ]; then
    previous=$(mktemp -d "$store/release.XXXXXXXX") || die "无法为旧产物准备保留目录"
    mv -T -- "$app/.next" "$previous" || die "无法保留旧 Next 产物"
    migrated=1
  elif [ -e "$app/.next" ]; then
    die "当前 .next 不是构建目录：$app"
  fi

  if ! switch_next_link "$app" "$ready"; then
    if [ "$migrated" = 1 ]; then
      mv -T -- "$previous" "$app/.next" || die "切换失败，旧产物保存在 $previous"
    fi
    die "无法切换 $name 的 Next 产物"
  fi
  if ! restart_next "$name" "$probe"; then
    if [ -n "$previous" ]; then
      warn "$name 新产物未通过探活，切回上一次构建"
      switch_next_link "$app" "$previous" && restart_next "$name" "$probe" \
        || die "$name 回滚后仍未通过探活"
    fi
    die "$name 新产物未通过探活"
  fi

  # 发布成功后只保留当前与上一份已知产物。
  for current in "$store"/release.*; do
    [ -d "$current" ] && [ ! -L "$current" ] || continue
    [ "$current" = "$ready" ] || [ "$current" = "$previous" ] || rm -rf -- "$current"
  done
}

run_next_release() (  # $1=pm2 应用名 $2=健康检查地址 $3=应用相对仓库目录，可省略
  local name=$1 probe=$2 app_path=${3:-.} app store stage ready cmd
  if [ "$DRY_RUN" = 1 ]; then
    log "  [dry-run] 隔离构建 $name 并切换产物"
    return 0
  fi
  app=$(cd "$app_path" && pwd -P) || die "Next 应用目录不存在：$app_path"
  store="$ROOT/scratch/notelab-next/$name"
  mkdir -p -- "$store" || die "无法建立 Next 发布目录：$store"
  [ "$(cd "$store" && pwd -P)" = "$store" ] || die "Next 发布目录不可经由符号链接：$store"
  [ "$(stat -c %d "$store")" = "$(stat -c %d "$app")" ] || die "Next 发布目录与应用需要在同一文件系统"
  stage=$(mktemp -d "$store/build.XXXXXXXX") || die "无法建立 Next 构建目录"
  trap 'if [[ "$stage" == "$store"/build.* ]]; then rm -rf -- "$stage"; fi' EXIT

  prepare_next_source "$stage" "$app_path"
  printf -v cmd 'cd %q && npm run build' "$stage/$app_path"
  run_build "$name" "$cmd"
  [ -s "$stage/$app_path/.next/BUILD_ID" ] || die "Next 构建缺少 BUILD_ID，取消切换 $name"
  [ -s "$stage/$app_path/.next/routes-manifest.json" ] || die "Next 构建缺少路由清单，取消切换 $name"
  ready=$(mktemp -d "$store/release.XXXXXXXX") || die "无法准备 Next 产物目录"
  mv -T -- "$stage/$app_path/.next" "$ready" || die "无法保存 $name 的新 Next 产物"
  activate_next_release "$app" "$ready" "$store" "$name" "$probe"
)
