#!/usr/bin/env bash
# 在远程验证内核提供的源码快照上构建。让 git 看到发起副本的 HEAD、
# tags 和已跟踪文件改动，复用 Gradle 原本的版本计算。
set -euo pipefail
cd "${RV_REPO:?需要由 remote-verify 运行}"
snapshot=$(git rev-parse HEAD)
source_head=$(git rev-parse HEAD^)
common_dir=$(git rev-parse --absolute-git-dir)
version_dir=$(mktemp -d)
trap 'rm -rf "$version_dir"' EXIT
printf '%s\n' "$common_dir" > "$version_dir/commondir"
printf '%s\n' "$source_head" > "$version_dir/HEAD"
export GIT_DIR="$version_dir" GIT_WORK_TREE="$RV_REPO"
case "${PETREL_SOURCE_DIRTY:?}" in
    0) git read-tree "$source_head" ;;
    1) git read-tree "$snapshot" ;;
    *) exit 2 ;;
esac
export ANDROID_HOME="$HOME/Library/Android/sdk"
case "$1" in
    android)
        ./gradlew --no-daemon -Pkotlin.compiler.execution.strategy=in-process \
            :app:assembleDebug :app:testDebugUnitTest --rerun
        cp app/build/outputs/apk/debug/{app-debug.apk,output-metadata.json} "$RV_OUT/"
        ;;
    smoke) bash scripts/device-smoke.sh ;;
    deploy)
        if ! git diff --quiet "$source_head" "$snapshot" --; then
            echo '本地部署需要已封存的源码，发起副本的工作树与 HEAD 不同' >&2
            exit 1
        fi
        bash scripts/local-deploy.sh
        ;;
    *) exit 2 ;;
esac
