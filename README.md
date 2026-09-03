# ScanForge 🔨

**开源的安卓端物体级 3D 扫描**：拍照 → 3D 模型 → STL/OBJ/GLB 导出。不依赖 Google ARCore，国产手机（荣耀/小米/OPPO/vivo）原生可用。

> 定位：开源版 Scaniverse + 3D 打印一键出 STL。GitHub 上此前没有"安卓物体级 3D 扫描开源全链路"项目——这个定位是空白的。

## 双模式设计

| 模式 | 体验 | 技术 | 适合 |
|---|---|---|---|
| **⚡ 快扫 Quick Scan** | 拍 1~4 张 → **秒级**出可直接打印的 **STL** | TripoSR 生成式模型（端侧 NPU/CPU） | 3D 打印、快速预览、小白 |
| **🎯 精扫 Pro Scan** | 绕物体拍一圈 → **毫米级**高保真 OBJ/GLB | VGGT 位姿 + Brush 3DGS 训练 + 网格化 | 专业创作、电商资产、数字孪生 |

```
┌─────────────┐   ┌──────────────────┐   ┌───────────────┐
│  安卓 App    │→→│   桌面管线 CLI     │→→│   3D 模型       │
│  双模式采集   │   │  位姿(可插拔)      │   │  STL/OBJ/GLB   │
│  球面覆盖引导 │   │  VGGT/MASt3R/自研  │   │  (水密可打印)   │
│  IMU+稳定门控 │   │  3DGS训练(Brush)  │   │               │
└─────────────┘   └──────────────────┘   └───────────────┘
 快扫路径: 拍照 ──────────────→ TripoSR ──────────────→ STL (端侧, 秒级)
```

## 核心特性

- **🚫 不绑 Google**：位姿来自可插拔模块（默认 VGGT 前馈网络），不依赖 ARCore/GMS，国产机通吃
- **🖨️ 一键 STL**：快扫输出水密网格（watertight），切片软件直接打印，无需修复
- **🧭 球面覆盖引导**：实时显示物体哪些角度还没拍到（借鉴 ICMEW 2026 物体中心采集方法论，自研实现）
- **🔌 可插拔位姿**：`PoseProvider` 接口，VGGT（默认）/MASt3R/自研模型一行切换，未来商业化只需替换该模块
- **📦 全链路开源**：采集 App + 位姿 + 训练 + 转网格 + 导出，每个环节都可复现

## 快速开始（桌面管线）

```bash
# 快扫：1~4 张照片 → STL（Mac 纯 CPU 实测约 25s，其中推理 5.4s）
python pipeline/quick_scan.py photo.jpg --out model.stl

# 精扫：图像文件夹 → 位姿 → 3DGS 训练 → OBJ/GLB
python pipeline/pro_scan.py ./images/ --out model.obj

# 或用 VGGT 单独出位姿（对比/调试）
python tools/vggt_poses.py ./images/ --out transforms.json
```

依赖：Python 3.11+，`uv pip install -r pipeline/requirements.txt`；精扫还需 Rust 工具链编译 [Brush](https://github.com/ArthurBrussee/brush)（Apache-2.0）。

## 已验证的数据（Apple Silicon, 纯 CPU）

| 环节 | 实测 |
|---|---|
| TripoSR 快扫（1 图 → 水密 STL） | 约 25s（推理仅 5.4s）；6 万三角面 |
| VGGT 位姿（24 图一次前向） | 见 docs/04 PoC 报告 |
| Brush 3DGS 训练（96 图） | 1000 iter ≈ 30s → PLY |
| 高斯 → 网格（Poisson） | 16 万三角面 OBJ/GLB |

端侧预期：骁龙 8 Elite NPU（约 45 TOPS）量化部署后，快扫端到端预计 3~8s。

## 仓库结构

```
android/    安卓 App（Kotlin）：双模式采集、球面覆盖引导、IMU 记录、导出
pipeline/   桌面管线 CLI：quick_scan（快扫）/ pro_scan（精扫全链路）
tools/      独立工具：位姿估计、格式转换、网格导出
docs/       调研与设计文档（00-05：市场/技术/路线全景）
```

## 许可（重要，商用前必读）

主体 **Apache-2.0**。组件许可分层（详见 [NOTICE.md](NOTICE.md)）：

- ✅ 宽松可商用：Brush(Apache-2.0)、TripoSR(MIT)、spz(MIT)、Open3D(MIT)、PyMCubes(MIT)
- ⚠️ **非商用（NC）**：VGGT / MASt3R / DUSt3R 系位姿模型权重（Meta/Naver 研究许可）。**开源不变现可自由使用**；商业产品需通过可插拔位姿接口替换为自研/授权模型
- 本项目架构已把 NC 组件隔离在可插拔模块内，商业版只需替换该模块

## 路线图

- [x] 桌面全链路验证（快扫 + 精扫 + 网格导出）
- [x] Brush Android 原生库编译（arm64-v8a）
- [ ] 安卓 App 真机验证（采集 → 导出 → 桌面管线闭环）
- [ ] TripoSR ONNX 量化 → 骁龙 QNN NPU 端侧推理
- [ ] 端侧 3DGS 精扫（Brush on Android）
- [ ] AI 盲区补全（Hunyuan3D-Omni 点云条件生成，补物体底部）
- [ ] 鸿蒙版（借华为 Spatial Recon Kit）

## 致谢

站在这些优秀开源项目的肩膀上：[Brush](https://github.com/ArthurBrussee/brush)、[TripoSR](https://github.com/VAST-AI-Research/TripoSR)、[VGGT](https://github.com/facebookresearch/vggt)、[gsplat](https://github.com/nerfstudio-project/gsplat)、[Open3D](https://github.com/isl-org/Open3D)、[spz](https://github.com/nianticlabs/spz)。采集引导方法论参考 ICMEW 2026《An Object-Centered Data Acquisition Method for 3DGS》（自研实现）。
