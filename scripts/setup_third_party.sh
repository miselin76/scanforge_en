#!/bin/bash
# 拉取并 patch 第三方组件（Brush 与 TripoSR 的补丁见 NOTICE.md）
set -e
cd "$(dirname "$0")/.."
mkdir -p third_party && cd third_party

# TripoSR（MIT）+ PyMCubes 兼容 patch（Mac/CPU/安卓无需 CUDA 扩展）
[ -d TripoSR ] || git clone --depth 1 https://github.com/VAST-AI-Research/TripoSR.git
cp -f ../tools/patches/triposr_pymcubes.py TripoSR/tsr/models/isosurface.py 2>/dev/null || true

# Brush（Apache-2.0）+ 本仓库补丁（--output 导出 & 安卓 jni 修复）
[ -d brush ] || git clone --depth 1 https://github.com/ArthurBrussee/brush.git
cd brush
# 补丁内容见 NOTICE.md「对上游的补丁」节；可手动应用或从本仓库 fork 分支拉取
cargo build --release -p brush-cli

echo "完成。brush-cli: third_party/brush/target/release/brush-cli"
