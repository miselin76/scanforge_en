#!/usr/bin/env python3
"""
VGGT 位姿估计 + 精度验证 + 导出 nerfstudio transforms.json（喂 Brush）。

三合一：
  1. 对图像集跑 VGGT 前馈推理，得相机位姿(w2c, OpenCV) + 内参 + 深度图
  2. （可选）若提供 ground-truth transforms.json，做 Sim(3) 对齐后报告
     旋转误差(度)/平移误差(%尺度)/焦距误差
  3. 导出 nerfstudio 格式 transforms.json（c2w OpenGL 约定，Brush 直接可训）

用法：
  python vggt_poses.py <image_dir> [--gt <gt_transforms.json>] [--out <out.json>] [--max-images 24]
"""
import argparse
import json
import sys
import time
from pathlib import Path

import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "poc" / "vggt"))

from vggt.models.vggt import VGGT  # noqa: E402
from vggt.utils.load_fn import load_and_preprocess_images_square  # noqa: E402
from vggt.utils.pose_enc import pose_encoding_to_extri_intri  # noqa: E402

FLIP = torch.diag(torch.tensor([1.0, -1.0, -1.0]))  # OpenCV <-> OpenGL 相机坐标翻转


def w2c_opencv_to_c2w_opengl(extri_w2c: np.ndarray) -> np.ndarray:
    """(S,3,4) w2c OpenCV -> (S,4,4) c2w OpenGL（nerfstudio 约定）。"""
    S = extri_w2c.shape[0]
    R = extri_w2c[:, :, 0:3]  # (S,3,3)
    t = extri_w2c[:, :, 3:4]  # (S,3,1)
    R_inv = np.linalg.inv(R)
    c = -R_inv @ t  # 相机中心 (S,3,1)
    # c2w_opencv = [R_inv | c]；转 OpenGL：基翻转
    F_ = FLIP.numpy()
    R_gl = R_inv @ F_  # 旋转列翻转
    c2w = np.zeros((S, 4, 4))
    c2w[:, 3, 3] = 1.0
    c2w[:, 0:3, 0:3] = R_gl
    c2w[:, 0:3, 3:4] = c
    return c2w


def umeyama_similarity(src: np.ndarray, dst: np.ndarray):
    """最小二乘 Sim(3)：返回 s, R, t 使 dst ≈ s*R@src+t。点数 (N,3)。"""
    mu_s, mu_d = src.mean(0), dst.mean(0)
    s0, d0 = src - mu_s, dst - mu_d
    cov = d0.T @ s0 / len(src)
    U, D, Vt = np.linalg.svd(cov)
    S = np.eye(3)
    if np.linalg.det(U) * np.linalg.det(Vt) < 0:
        S[2, 2] = -1
    R = U @ S @ Vt
    var_s = (s0 ** 2).sum() / len(src)
    scale = (np.trace(np.diag(D) @ S)) / var_s
    t = mu_d - scale * R @ mu_s
    return scale, R, t


def eval_against_gt(pred_c2w: np.ndarray, pred_focal_px: float,
                    gt_c2w: np.ndarray, gt_focal_px: float):
    """Sim(3) 对齐后报告误差。输入均为 (S,4,4) c2w（同约定、同顺序）。"""
    S = len(pred_c2w)
    c_pred = pred_c2w[:, 0:3, 3]  # (S,3)
    c_gt = gt_c2w[:, 0:3, 3]
    scale, R_align, t_align = umeyama_similarity(c_pred, c_gt)
    c_pred_aligned = (scale * (R_align @ c_pred.T).T + t_align)

    # 平移误差（以 GT 轨迹直径归一）
    span = np.linalg.norm(c_gt - c_gt.mean(0), axis=1).max() * 2
    t_err = np.linalg.norm(c_pred_aligned - c_gt, axis=1)
    t_err_pct = 100.0 * t_err.mean() / max(span, 1e-9)

    # 旋转误差：对齐后的相机朝向差（度）
    deg = 0.0
    for i in range(S):
        R_p = R_align @ pred_c2w[i, 0:3, 0:3]
        R_g = gt_c2w[i, 0:3, 0:3]
        dR = R_p @ R_g.T
        ang = np.arccos(np.clip((np.trace(dR) - 1) / 2, -1, 1))
        deg += np.degrees(ang)
    rot_err = deg / S

    f_err = 100.0 * abs(pred_focal_px - gt_focal_px) / gt_focal_px
    return {
        "相机数": S,
        "平均旋转误差(度)": round(rot_err, 3),
        "平均平移误差(%轨迹尺度)": round(t_err_pct.mean(), 2),
        "最大平移误差(%轨迹尺度)": round((100 * t_err.max() / max(span, 1e-9)), 2),
        "预测焦距(px@518)": round(pred_focal_px, 1),
        "GT焦距(px@518)": round(gt_focal_px, 1),
        "焦距误差(%)": round(f_err, 2),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("image_dir")
    ap.add_argument("--gt", default=None, help="ground-truth nerfstudio transforms.json")
    ap.add_argument("--out", default=None, help="输出 nerfstudio transforms.json（喂 Brush）")
    ap.add_argument("--max-images", type=int, default=24)
    ap.add_argument("--model", default="facebook/VGGT-1B")
    args = ap.parse_args()

    device = "cuda" if torch.cuda.is_available() else "cpu"
    dtype = torch.bfloat16 if device == "cuda" else torch.float32

    # 1. 加载模型
    t0 = time.time()
    from huggingface_hub import hf_hub_download
    model = VGGT()
    ckpt = hf_hub_download(args.model, "model.pt", local_dir="checkpoints")
    sd = torch.load(ckpt, map_location="cpu", weights_only=True)
    # assign=True 直接引用 checkpoint tensor，避免 16GB 级内存峰值
    model.load_state_dict(sd, strict=False, assign=True)
    del sd
    model = model.to(device).eval()
    print(f"[model] 加载耗时 {time.time()-t0:.1f}s, device={device}")

    # 2. 图像（确定性子采样）
    imgs = sorted(Path(args.image_dir).glob("*.jp*g")) + sorted(Path(args.image_dir).glob("*.png"))
    assert imgs, f"no images in {args.image_dir}"
    step = max(1, len(imgs) // args.max_images)
    imgs = imgs[::step][: args.max_images]
    print(f"[data] {len(imgs)} images")

    images, _img_coords = load_and_preprocess_images_square(
        [str(p) for p in imgs], target_size=518)
    images = images.to(device)

    # 3. 前馈推理（一次前向，全部相机）。位姿不需要 depth head，跳过以省内存
    t1 = time.time()
    with torch.no_grad():
        images_b = images[None]
        agg_tokens, ps_idx = model.aggregator(images_b)
        pose_enc = model.camera_head(agg_tokens)[-1]
        extri, intri = pose_encoding_to_extri_intri(pose_enc, images_b.shape[-2:])
        del agg_tokens, ps_idx  # 立即释放聚合器激活
    infer_s = time.time() - t1
    print(f"[infer] {len(imgs)} 张一次前向 {infer_s:.1f}s ({infer_s/len(imgs):.2f}s/张)")

    extri = extri.squeeze(0).float().cpu().numpy()   # (S,3,4) w2c OpenCV
    intri = intri.squeeze(0).float().cpu().numpy()   # (S,3,3) 518 分辨率下的 K
    pred_c2w = w2c_opencv_to_c2w_opengl(extri)
    pred_focal = float(np.mean([intri[i, 0, 0] for i in range(len(imgs))]))

    # 4. 对比真值
    if args.gt:
        gt = json.load(open(args.gt))
        name2gt = {Path(f["file_path"]).stem: np.array(f["transform_matrix"], dtype=np.float64)
                   for f in gt["frames"]}
        gt_list, pred_list = [], []
        for p, c2w in zip(imgs, pred_c2w):
            if p.stem in name2gt:
                gt_list.append(name2gt[p.stem])
                pred_list.append(c2w)
        if gt_list:
            # GT 内参缩放到 518（真值 json 的 w/h 是原始分辨率）
            gt_focal = gt["fl_x"] * 518.0 / gt["w"]
            res = eval_against_gt(np.stack(pred_list), pred_focal,
                                  np.stack(gt_list), gt_focal)
            print("[eval] VGGT vs ground-truth：")
            for k, v in res.items():
                print(f"   {k}: {v}")
        else:
            print("[eval] 无匹配真值帧，跳过")

    # 5. 导出 nerfstudio transforms.json（Brush 可直接训练）
    if args.out:
        # 原图分辨率与 518 的比例 -> 重新换算焦距（用图像真实尺寸）
        from PIL import Image
        w0, h0 = Image.open(imgs[0]).size
        scale = max(w0, h0) / 518.0
        fl = pred_focal * scale
        frames = []
        for p, c2w in zip(imgs, pred_c2w):
            frames.append({
                "file_path": f"{Path(args.image_dir).name}/{p.name}",
                "transform_matrix": [[float(x) for x in row] for row in c2w],
            })
        out = {
            "camera_angle_x": float(2 * np.arctan(w0 / (2 * fl))),
            "fl_x": fl, "fl_y": fl, "cx": w0 / 2, "cy": h0 / 2,
            "w": w0, "h": h0, "camera_model": "OPENCV",
            "frames": frames,
        }
        Path(args.out).write_text(json.dumps(out, indent=2))
        print(f"[out] {len(frames)} 帧 -> {args.out}")


if __name__ == "__main__":
    main()
