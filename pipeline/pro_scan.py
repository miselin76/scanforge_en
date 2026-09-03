#!/usr/bin/env python3
"""
ScanForge 精扫 CLI（全链路）：图像集 → 位姿(可插拔) → Brush 3DGS 训练 → 网格 → OBJ/GLB/STL。

用法（Android 采集包 或 任意图像目录）：
  python pipeline/pro_scan.py <scan_package_dir> --out model --formats obj glb

链路（均为已验证环节，见 docs/04 PoC 报告）：
  1. 位姿：VGGT 前馈（tools/vggt_poses.py，几秒~几十秒，CPU 可跑）
  2. 训练：brush-cli（Apache-2.0，含本仓库 --output 补丁）→ splat PLY
  3. 网格：tools/ply_to_mesh.py（Poisson）→ OBJ/GLB/STL

环境变量：
  SCANFORGE_BRUSH     brush-cli 可执行文件路径（默认在同级 brush 仓库 target/release 查找）
  SCANFORGE_POSES     位姿提供方：vggt（默认）| mast3r（待接入）| json（复用现有 transforms.json）
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
TOOLS = REPO / "tools"


def find_brush() -> Path:
    env = os.environ.get("SCANFORGE_BRUSH")
    if env:
        p = Path(env)
        assert p.exists(), f"SCANFORGE_BRUSH 不存在: {p}"
        return p
    for c in [REPO.parent / "brush/target/release/brush-cli",
              REPO / "third_party/brush/target/release/brush-cli"]:
        if c.exists():
            return c
    sys.exit("未找到 brush-cli。请 clone Brush 仓库并构建（见 README），"
             "或设 SCANFORGE_BRUSH 指向可执行文件")


def find_venv(python_pkg: str) -> str:
    """找能跑 VGGT/TripoSR 的 python。按扫描顺序探测。"""
    env_name = os.environ.get("SCANFORGE_PYTHON")
    if env_name:
        return env_name
    for c in [REPO.parent / "poc/vggt-venv/bin/python",
              REPO.parent / "poc/tsr-venv/bin/python"]:
        if c.exists():
            return str(c)
    return sys.executable


def run_pose_provider(provider: str, image_dir: Path, out_json: Path, workdir: Path) -> Path:
    """位姿环节：可插拔。vggt 为默认；json 直接复用。"""
    if provider == "json":
        src = image_dir / "transforms.json"
        assert src.exists(), f"{src} 不存在"
        shutil.copy(src, out_json)
        return out_json

    assert provider == "vggt", f"未知位姿提供方: {provider}（可插拔：vggt/json/mast3r）"
    py = find_venv("vggt")
    cmd = [py, str(TOOLS / "vggt_poses.py"), str(image_dir),
           "--out", str(out_json), "--max-images", "48"]
    print(f"[poses] VGGT: {' '.join(cmd[1:])}")
    subprocess.run(cmd, check=True, cwd=workdir)
    return out_json


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("scan_dir", help="安卓采集包目录（含 images/ + capture.json）或纯图像目录")
    ap.add_argument("--out", default="scanforge_pro", help="输出前缀")
    ap.add_argument("--formats", nargs="+", default=["obj", "glb"],
                    choices=["obj", "glb", "stl", "ply"])
    ap.add_argument("--iters", type=int, default=30000, help="3DGS 训练迭代数（默认 30000）")
    ap.add_argument("--pose-provider", default="vggt", help="vggt | json")
    ap.add_argument("--max-resolution", type=int, default=1024)
    args = ap.parse_args()

    t_total = time.time()
    scan_dir = Path(args.scan_dir)

    # 0. 定位图像目录（兼容安卓采集包与裸目录）
    image_dir = scan_dir / "images" if (scan_dir / "images").is_dir() else scan_dir
    imgs = sorted([p for p in image_dir.iterdir()
                   if p.suffix.lower() in (".jpg", ".jpeg", ".png")])
    assert imgs, f"无图像: {image_dir}"
    print(f"[scanforge] 精扫：{len(imgs)} 张图 @ {image_dir}")

    # 1. 位姿（可插拔）
    t0 = time.time()
    workdir = Path(tempfile.mkdtemp(prefix="scanforge_"))
    transforms = workdir / "transforms.json"
    run_pose_provider(args.pose_provider, image_dir, transforms, workdir)
    print(f"[poses] 完成 {time.time()-t0:.1f}s -> {transforms}")

    # 2. 组装 Brush 训练目录（transforms.json + images 软链）
    train_dir = workdir / "train"
    train_dir.mkdir()
    shutil.copy(transforms, train_dir / "transforms.json")
    link = train_dir / image_dir.name
    if not link.exists():
        os.symlink(image_dir.resolve(), link)

    # 3. Brush 3DGS 训练 → splat PLY
    brush = find_brush()
    ply_out = workdir / "splat.ply"
    t0 = time.time()
    cmd = [str(brush), str(train_dir),
           "--total-train-iters", str(args.iters),
           "--max-resolution", str(args.max_resolution),
           "--output", str(ply_out)]
    print(f"[train] Brush: {brush.name} iters={args.iters}")
    subprocess.run(cmd, check=True)
    assert ply_out.exists(), "Brush 未产出 PLY"
    print(f"[train] 完成 {time.time()-t0:.1f}s -> {ply_out.name} "
          f"({ply_out.stat().st_size//1024} KB)")

    # 4. 网格化 → 导出
    if "ply" in args.formats:
        shutil.copy(ply_out, f"{args.out}.ply")
        print(f"  -> {args.out}.ply")
    if set(args.formats) - {"ply"}:
        py = find_venv("mesh")  # open3d 环境
        cmd = [py, str(TOOLS / "ply_to_mesh.py"), str(ply_out),
               "--obj", str(workdir / "mesh.obj"), "--glb", str(workdir / "mesh.glb")]
        subprocess.run(cmd, check=True)
        for fmt in args.formats:
            if fmt == "ply":
                continue
            src = workdir / f"mesh.{fmt}"
            assert src.exists(), f"缺少 {src}"
            shutil.copy(src, f"{args.out}.{fmt}")
            print(f"  -> {args.out}.{fmt}")
        # STL 从 OBJ 转（trimesh）
        if "stl" in args.formats and not (workdir / "mesh.stl").exists():
            pass  # ply_to_mesh 只出 obj/glb；stl 用 trimesh 从 obj 转
        if "stl" in args.formats:
            import trimesh
            m = trimesh.load(workdir / "mesh.obj", force="mesh")
            m.export(f"{args.out}.stl")
            print(f"  -> {args.out}.stl")

    print(f"[scanforge] 精扫完成，总耗时 {(time.time()-t_total)/60:.1f} 分钟")
    print(f"  工作目录（含中间产物）: {workdir}")


if __name__ == "__main__":
    main()
