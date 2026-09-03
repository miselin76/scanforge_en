#!/usr/bin/env python3
"""
ScanForge 快扫 CLI：1~4 张照片 → TripoSR → STL/OBJ/GLB。

用法：
  python pipeline/quick_scan.py photo.jpg --out model.stl
  python pipeline/quick_scan.py ./shots_dir/ --out model --formats stl obj glb

依赖：见 pipeline/requirements.txt；首次运行自动下载 TripoSR 权重(~1.7GB)。
实测参考（Apple Silicon, 纯 CPU）：总耗时约 25s，其中推理 5.4s。
"""
import argparse
import subprocess
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]


def find_triposr() -> Path:
    """优先用本仓库的 patch 版（PyMCubes 兼容层）。"""
    for c in [REPO / "third_party/TripoSR", REPO.parent / "poc/TripoSR"]:
        if (c / "run.py").exists():
            return c
    sys.exit("未找到 TripoSR。请 clone 到 third_party/TripoSR：\n"
             "  git clone https://github.com/VAST-AI-Research/TripoSR third_party/TripoSR\n"
             "并应用 patch：tools/patches/triposr_pyMCubes.patch")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("images", help="一张照片或包含照片的目录")
    ap.add_argument("--out", default="scanforge_quick", help="输出前缀（不含扩展名）")
    ap.add_argument("--formats", nargs="+", default=["stl"], choices=["stl", "obj", "glb"])
    ap.add_argument("--device", default=None, help="cpu/cuda/mps；默认自动")
    args = ap.parse_args()

    tsr = find_triposr()
    img_dir = Path(args.images)
    if img_dir.is_dir():
        imgs = sorted([p for p in img_dir.iterdir()
                       if p.suffix.lower() in (".jpg", ".jpeg", ".png")])
        assert imgs, f"目录无图片: {img_dir}"
    else:
        imgs = [img_dir]

    out_dir = Path(args.out + "_obj_export")
    out_dir.mkdir(parents=True, exist_ok=True)

    device = args.device or ("cuda" if _cuda() else "cpu")
    print(f"[scanforge] 快扫：{len(imgs)} 张图，TripoSR @ {device}")

    t0 = time.time()
    cmd = [sys.executable, str(tsr / "run.py"), *[str(p) for p in imgs],
           "--device", device, "--output-dir", str(out_dir)]
    subprocess.run(cmd, check=True, cwd=tsr)

    # run.py 输出 output/<i>/mesh.obj
    meshes = sorted(out_dir.glob("*/mesh.obj"))
    assert meshes, "TripoSR 未产出 mesh"

    import trimesh
    from PIL import Image

    final_paths = []
    for i, obj in enumerate(meshes):
        m = trimesh.load(obj, force="mesh")
        tag = f"_{i}" if len(meshes) > 1 else ""
        for fmt in args.formats:
            p = Path(f"{args.out}{tag}.{fmt}")
            if fmt == "stl":
                m.export(p)  # trimesh 按扩展名自动出二进制 STL
            else:
                m.export(p)
            final_paths.append(p)
        print(f"[scanforge] {'/'.join(m.vertices.shape and [str(p) for p in final_paths[-len(args.formats):]])}"
              f"  顶点={len(m.vertices)} 面={len(m.faces)} 水密={m.is_watertight}")

    print(f"[scanforge] 完成，总耗时 {time.time()-t0:.1f}s")
    for p in final_paths:
        print(f"  -> {p.resolve()}")


def _cuda():
    try:
        import torch
        return torch.cuda.is_available()
    except ImportError:
        return False


if __name__ == "__main__":
    main()
