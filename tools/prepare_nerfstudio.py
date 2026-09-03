#!/usr/bin/env python3
"""
通用 transforms.json 预处理工具（Brush 调研 PoC）。

两个用途：
  1. 适配公开数据集（如 dozer 的 images_4 子集）到 Brush 能直接加载的格式
  2. 把 ARCore 采集输出（帧+位姿+内参）写成 Brush 能加载的 transforms.json

输入约定：
  - 源 transforms.json（可选，用于公开数据集）
  - 或一组 (image_dir, poses.json) —— ARCore 模式
输出：
  - transforms.json，相机内参按图像实际分辨率缩放，file_path 指向存在的图，只保留实际存在的帧

用法见末尾 argparse。该脚本是纯数据转换，不含 3DGS 算法。
"""
import argparse
import json
import math
import os
import sys
from pathlib import Path


def list_images(image_dir: Path, exts=(".jpg", ".jpeg", ".png")):
    out = {}
    for p in sorted(image_dir.iterdir()):
        if p.suffix.lower() in exts:
            # 归一化 stem（去扩展名，用于匹配）
            out[p.stem] = p
    return out


def scale_intrinsics(d: dict, src_w: float, src_h: float, dst_w: float, dst_h: float) -> dict:
    """把内参从 (src_w,src_h) 像素缩放到 (dst_w,dst_h)。无畸变的也照抄。"""
    sx = dst_w / src_w
    sy = dst_h / src_h
    s = min(sx, sy)  # 焦距按等比缩放
    out = dict(d)
    for k in ("fl_x", "fl_y", "cx", "cy"):
        if k in out and out[k] is not None:
            out[k] = float(out[k]) * (sx if k in ("fl_x", "cx") else sy)
    if "w" in out:
        out["w"] = dst_w
    if "h" in out:
        out["h"] = dst_h
    return out


def get_img_wh(path: Path):
    """读 JPEG/PNG 头部拿宽高，避免解码整张图。SOF 可能在 EXIF 之后，读大些。"""
    import struct
    import subprocess
    data = path.read_bytes()[:262144]  # 256KB 够覆盖含 EXIF 的 JPEG
    if path.suffix.lower() in (".jpg", ".jpeg"):
        i = 2
        while i < len(data) - 9:
            if data[i] != 0xFF:
                break
            marker = data[i + 1]
            if marker == 0xD8:
                i += 2
                continue
            if marker == 0xD9:
                break
            length = struct.unpack(">H", data[i + 2:i + 4])[0]
            if marker in (0xC0, 0xC2):
                h = struct.unpack(">H", data[i + 5:i + 7])[0]
                w = struct.unpack(">H", data[i + 7:i + 9])[0]
                return w, h
            i += 2 + length
    elif path.suffix.lower() == ".png":
        if data[:8] == b"\x89PNG\r\n\x1a\n":
            w = struct.unpack(">I", data[16:20])[0]
            h = struct.unpack(">I", data[20:24])[0]
            return w, h
    # 兜底：用系统 file 命令解析（输出含 "752x500"）
    try:
        out = subprocess.check_output(["file", "-b", str(path)], text=True)
        import re
        m = re.search(r"(\d+)\s*x\s*(\d+)", out)
        if m:
            return int(m.group(1)), int(m.group(2))
    except Exception:
        pass
    return None


def adapt_existing_transforms(src_json: Path, image_dir: Path, out_json: Path):
    """把现有 transforms.json 适配到 image_dir 里实际存在的图（按 stem 匹配）。"""
    d = json.load(open(src_json))
    imgs = list_images(image_dir)

    # 用第一张真实图确定目标分辨率
    sample = next(iter(imgs.values())) if imgs else None
    if sample is None:
        sys.exit(f"no images found in {image_dir}")
    wh = get_img_wh(sample)
    if wh is None:
        sys.exit(f"cannot read image header of {sample}")
    dst_w, dst_h = wh
    src_w = float(d.get("w", 0)) or dst_w
    src_h = float(d.get("h", 0)) or dst_h

    top = scale_intrinsics(d, src_w, src_h, dst_w, dst_h)
    kept = []
    for fr in d["frames"]:
        # 原 file_path 形如 images/frame_00001.jpeg -> stem frame_00001
        stem = Path(fr["file_path"]).stem
        if stem in imgs:
            nf = dict(fr)
            nf["file_path"] = str(image_dir.name) + "/" + imgs[stem].name
            kept.append(nf)
    top["frames"] = kept
    Path(out_json).write_text(json.dumps(top, indent=2))
    print(f"kept {len(kept)}/{len(d['frames'])} frames -> {out_json}")
    print(f"image wh={dst_w}x{dst_h}, fl=({top.get('fl_x'):.1f},{top.get('fl_y'):.1f}), "
          f"cc=({top.get('cx'):.1f},{top.get('cy'):.1f})")
    return top


def write_arcore_transforms(arcore_json: Path, image_dir: Path, out_json: Path):
    """
    ARCore 模式：arcore_json 是采集 App 导出的 poses.json，结构：
      [{"file": "frame_00001.jpg",
        "w": 1280, "h": 720,
        "fx": 1050.0, "fy": 1050.0, "cx": 640.0, "cy": 360.0,
        "transform_matrix": [[...4x4 camera-to-world, row-major, OpenGL/NeRF 约定]]}]
    输出标准 nerfstudio transforms.json。
    """
    frames = json.load(open(arcore_json))
    top = {
        "camera_model": "OPENCV",  # ARCore 一般按针孔处理，可改
        "frames": []
    }
    # 内参取第一帧（ARCore demo 用固定相机）
    if frames:
        f0 = frames[0]
        top.update({"fl_x": f0["fx"], "fl_y": f0["fy"],
                    "cx": f0["cx"], "cy": f0["cy"],
                    "w": f0["w"], "h": f0["h"]})
    for fr in frames:
        tm = fr["transform_matrix"]
        # 验证 4x4
        if len(tm) != 4 or any(len(r) != 4 for r in tm):
            sys.exit(f"bad transform_matrix for {fr['file']}")
        top["frames"].append({
            "file_path": str(image_dir.name) + "/" + fr["file"],
            "transform_matrix": tm,
        })
    Path(out_json).write_text(json.dumps(top, indent=2))
    print(f"wrote {len(top['frames'])} ARCore frames -> {out_json}")
    return top


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)

    a = sub.add_parser("adapt", help="适配现有 transforms.json 到子集图像目录")
    a.add_argument("--src", required=True, help="源 transforms.json")
    a.add_argument("--images", required=True, help="实际图像目录")
    a.add_argument("--out", required=True, help="输出 transforms.json")

    b = sub.add_parser("arcore", help="把 ARCore 导出的 poses.json 转成 transforms.json")
    b.add_argument("--poses", required=True, help="ARCore 导出的 poses.json")
    b.add_argument("--images", required=True, help="图像目录")
    b.add_argument("--out", required=True, help="输出 transforms.json")

    args = ap.parse_args()
    if args.cmd == "adapt":
        adapt_existing_transforms(Path(args.src), Path(args.images), Path(args.out))
    elif args.cmd == "arcore":
        write_arcore_transforms(Path(args.poses), Path(args.images), Path(args.out))
