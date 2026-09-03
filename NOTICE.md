# 第三方组件与许可清单（商用前必读）

主体许可：Apache-2.0（见 LICENSE）。

## ✅ 宽松许可（可商用）

| 组件 | 用途 | 许可 |
|---|---|---|
| Brush（fork，含本仓库补丁） | 3DGS 端侧训练引擎 | Apache-2.0 |
| TripoSR + 权重 | 快扫单图生成 mesh | MIT |
| Open3D | Poisson 网格化 | MIT |
| PyMCubes | marching cubes（Mac/CPU 回退） | MIT |
| trimesh | STL/OBJ/GLB 导出 | MIT |
| Niantic spz | 3DGS 压缩存储格式 | MIT |
| gsplat（可选，云端精修） | CUDA 3DGS 训练 | Apache-2.0 |
| Flux-GS（可选，安卓渲染） | 移动端 splat 渲染 | Apache-2.0 |
| rembg | 去背景 | MIT |

## ⚠️ 非商用许可（NC）——仅限开源/研究用途

| 组件 | 用途 | 许可 | 商用替代路径 |
|---|---|---|---|
| VGGT + 权重 | 精扫位姿（默认插件） | Meta 研究许可 | 自训轻量位姿模型 / 谈授权 |
| MASt3R / DUSt3R / Spann3R | 位姿插件备选 | CC BY-NC-SA 4.0 | 同上 |
| MASt3R-SLAM | 在线位姿备选 | 权重 NC | 同上 |

**本仓库的隔离设计**：所有 NC 组件只通过 `PoseProvider` 可插拔接口进入管线（`pipeline/scanforge/poses/`），主代码库不内嵌其权重。商业发行版移除/替换该插件目录即可合规。

## 🚫 明确不用（License 红线）

- INRIA 官方 gaussian-splatting 实现（研究专用许可，禁商用）
- OpenMVS（AGPL-3.0，传染）

## 本仓库对上游的补丁（fork diff）

对 Brush 的修改（均可独立提 PR 回上游）：
1. `brush-cli` 增加 `--output`：headless 训练后导出 splat PLY
2. 修复 `rrfd` 的 Android 构建（jni 0.22 API 变更导致 8 处编译错；降级 jni 0.21 + 补 tokio fs feature）
3. `brush-app` jni 版本同步 0.21

对 TripoSR 的修改：
1. `isosurface.py`：torchmcubes（需 CUDA 编译）→ PyMCubes 纯 CPU 兼容层（对安卓部署同样适用）
