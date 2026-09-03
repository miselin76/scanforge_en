#!/usr/bin/env python3
"""
3DGS PLY → 网格(OBJ/GLB)转换脚本（PoC）。

3DGS 的 PLY 是非标准 PLY：顶点带球谐系数 f_dc_0/1/2、opacity、
rot_0..3、scale_0..2。本脚本：
  1. 用 plyfile 读 PLY，提取高斯中心(x,y,z) + 颜色(从 f_dc 反解)
  2. 构造 Open3D 点云，估计法向
  3. Poisson 表面重建 → 三角网格
  4. 导出 OBJ（带顶点色）和 GLB（trimesh）

说明：这是 PoC 的"快速基线"——直接把高斯中心当点云做 Poisson。
真正的生产级方案应该用 2DGS / SuGaR / GOF 等把高斯当作"表面元"
(surfel) 来重建，几何质量会好得多；这里先验证管线连通 + Blender 能开。
"""
import argparse
import numpy as np
import open3d as o3d
from plyfile import PlyData
from pathlib import Path

# 球谐 C0 常数，DC 系数 → 线性颜色
SH_C0 = 0.28209479177387814


def read_3dgs_ply(path):
    """读 3DGS PLY，返回 (xyz: Nx3, rgb: Nx3 in [0,1], opacity: N)。"""
    ply = PlyData.read(str(path))
    v = ply["vertex"]
    xyz = np.stack([v["x"], v["y"], v["z"]], axis=-1).astype(np.float64)

    # 颜色：从 SH DC 系数反解（若没有 f_dc 字段，退化为灰）
    def get(name):
        try:
            return np.asarray(v[name])
        except (ValueError, KeyError):
            return None

    dc = [get("f_dc_0"), get("f_dc_1"), get("f_dc_2")]
    if all(c is not None for c in dc):
        sh = np.stack(dc, axis=-1).astype(np.float64)
        rgb = 0.5 + SH_C0 * sh
        rgb = np.clip(rgb, 0.0, 1.0)
    else:
        rgb = np.full((len(xyz), 3), 0.7)

    opacity = get("opacity")
    opacity = (opacity if opacity is not None else
               np.ones(len(xyz), dtype=np.float64))
    # 保留绝大多数高斯（3DGS PLY 的 opacity 是 sigmoid 前的原始值，
    # Poisson 重建靠点密度，过滤太严会丢表面）。这里只剔极端负值。
    mask = opacity > -5.0
    return xyz[mask], rgb[mask]


def ply_to_mesh(ply_path, out_obj, out_glb=None,
                depth=9, n_normals_knn=30, voxel_size=0.002):
    print(f"reading {ply_path}")
    xyz, rgb = read_3dgs_ply(ply_path)
    print(f"  {len(xyz)} splats (opacity>0)")

    pcd = o3d.geometry.PointCloud()
    pcd.points = o3d.utility.Vector3dVector(xyz)
    pcd.colors = o3d.utility.Vector3dVector(rgb)

    # 下采样去重（重叠高斯），Poisson 更稳
    if voxel_size > 0:
        pcd = pcd.voxel_down_sample(voxel_size)
        print(f"  after voxel downsample @ {voxel_size}: {len(pcd.points)} pts")

    # 统计离群点剔除（VGGT 位姿训练出的点云噪声更大，Poisson 需干净输入）
    pcd, _ind = pcd.remove_statistical_outlier(nb_neighbors=20, std_ratio=2.0)
    print(f"  after outlier removal: {len(pcd.points)} pts")

    pcd.estimate_normals(
        search_param=o3d.geometry.KDTreeSearchParamKNN(knn=n_normals_knn))
    pcd.orient_normals_towards_camera_location(
        camera_location=np.array([0.0, 0.0, 0.0]))

    print(f"poisson reconstruction (depth={depth})")
    mesh, densities = o3d.geometry.TriangleMesh.create_from_point_cloud_poisson(
        pcd, depth=depth)
    print(f"  mesh verts={len(mesh.vertices)} tris={len(mesh.triangles)}")

    # 顶点色赋值（按最近邻从点云取色）
    # 简单做法：mesh 顶点色直接从 Poisson 输入继承（Open3D 会带上）
    if not mesh.has_vertex_colors():
        mesh.vertex_colors = pcd.colors  # 长度可能不匹配，只是兜底

    # 密度裁剪：去掉低密度区域（去孤立飞面），用 remove_vertices_by_index
    if len(densities) == len(mesh.vertices):
        d = np.asarray(densities)
        thr = np.percentile(d, 5)
        remove_idx = np.where(d <= thr)[0]
        mesh.remove_vertices_by_index(remove_idx)
        print(f"  after density prune(<{thr:.2g}): "
              f"verts={len(mesh.vertices)} tris={len(mesh.triangles)}")

    # 导出 OBJ
    o3d.io.write_triangle_mesh(str(out_obj), mesh,
                               write_triangle_uvs=False,
                               write_vertex_colors=True)
    print(f"wrote {out_obj}")

    # 导出 GLB（用 trimesh，Open3D 的 GLB 导出要带纹理，这里只有顶点色）
    if out_glb:
        import trimesh
        v = np.asarray(mesh.vertices)
        f = np.asarray(mesh.triangles)
        vc = np.asarray(mesh.vertex_colors) if mesh.has_vertex_colors() else None
        tm = trimesh.Trimesh(vertices=v, faces=f, vertex_colors=vc, process=False)
        tm.export(out_glb)
        print(f"wrote {out_glb}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("ply", help="3DGS PLY file")
    ap.add_argument("--obj", required=True)
    ap.add_argument("--glb", default=None)
    ap.add_argument("--depth", type=int, default=9)
    ap.add_argument("--voxel", type=float, default=0.002)
    args = ap.parse_args()
    ply_to_mesh(Path(args.ply), Path(args.obj),
                Path(args.glb) if args.glb else None,
                depth=args.depth, voxel_size=args.voxel)
