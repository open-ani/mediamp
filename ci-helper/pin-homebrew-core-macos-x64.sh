#!/bin/bash

#
# Copyright (C) 2024-2026 OpenAni and contributors.
#
# Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
#
# https://github.com/open-ani/mediamp/blob/main/LICENSE
#

# 这个文件会在 GitHub Actions 的 macOS Intel runner 上执行, 必须排在所有 `brew install` 之前.
#
# Homebrew 自 2026 年 9 月起不为 Intel macOS 构建 bottle. 按最新的 formula 安装时, 没有 bottle 的
# formula 连同被它们带着升级的依赖都从源码编译: libass 与 libplacebo 的依赖树要编译约 2 小时,
# 编译出的 python 还会因为与 runner 镜像自带的 Python 冲突而链接失败.
#
# 这里把 homebrew/core 固定在 Intel bottle 停止构建之前的一个 revision,
# 本 job 之后的 `brew install` 从这个本地 tap 读取 formula, 装的是预编译的 bottle.
#
# 选 revision 的条件: nasm, meson, ninja, libass, libplacebo 及其全部运行时依赖在该 revision 都有
# Intel bottle, 所以不论 runner 镜像预装了其中哪些, 都不会有 formula 从源码编译.
# 该 revision 之后 openssl@3 升级到了没有 Intel bottle 的版本, 所以不能往后挪.

set -euo pipefail

HOMEBREW_CORE_REVISION="c36952de43157c2c4a4ea05f385031aa29f30354" # 2026-08-28

core_tap="$(brew --repository)/Library/Taps/homebrew/homebrew-core"
mkdir -p "$core_tap"
git -C "$core_tap" init --quiet
git -C "$core_tap" fetch --quiet --depth 1 https://github.com/Homebrew/homebrew-core.git "$HOMEBREW_CORE_REVISION"
git -C "$core_tap" checkout --quiet --detach FETCH_HEAD

# 不设置这两个变量时, brew 从 API 读取最新的 formula, 并且会去更新上面的 tap.
{
    echo "HOMEBREW_NO_INSTALL_FROM_API=1"
    echo "HOMEBREW_NO_AUTO_UPDATE=1"
} >> "$GITHUB_ENV"
