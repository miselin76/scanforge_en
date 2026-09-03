# ScanForge 架构

## 总览

```
┌────────────────────── 安卓 App（Kotlin）──────────────────────┐
│  MainActivity（模式选择）                                       │
│   ├─ QuickScanActivity   快扫：拍 1~4 张                       │
│   │   └─ TripoSrOnnxEngine（ONNX Runtime，CPU/QNN NPU）        │
│   │       └─ MeshExporter → STL/OBJ → MeshViewer 预览          │
│   └─ ProCaptureActivity  精扫采集：                            │
│       ├─ SphereCoverageGuide（球面覆盖引导 + 稳定门控）          │
│       ├─ ImuRecorder（陀螺仪/加速度计，与相机帧同源时钟）        │
│       └─ 导出 scan-package: images/ + capture.json + imu.json  │
└───────────────────────────────────────────────────────────────┘
                              ↓（拷贝/传输）
┌────────────────────── 桌面管线（Python）──────────────────────┐
│  pipeline/quick_scan.py  快扫：TripoSR → STL/OBJ/GLB           │
│  pipeline/pro_scan.py    精扫全链路：                          │
│   ① PoseProvider(可插拔) ── VGGT（默认）→ transforms.json      │
│   ② Brush 3DGS 训练 → splat.ply（含本仓库 --output 补丁）      │
│   ③ ply_to_mesh.py（Poisson）→ OBJ/GLB/STL                    │
└───────────────────────────────────────────────────────────────┘
```

## 关键设计决策（对应调研结论，见 docs/00-05）

| 决策 | 理由 |
|---|---|
| 不用 ARCore | 国产机（荣耀/小米国行）无 GMS；位姿移到桌面可插拔模块 |
| 位姿可插拔（PoseProvider） | 默认 VGGT（效果最强）但 NC 许可；商用只需替换该模块 |
| App 只采集不算位姿 | VGGT 需 GPU；采集端极简 = 兼容一切安卓机 |
| 快扫用 TripoSR（MIT） | 唯一可商用的快速生成模型；直接输出 mesh（连转网格都省了） |
| 精扫用 Brush（Apache） | 唯一支持安卓端侧训练的开源 3DGS 引擎；已修其安卓构建 bug |
| 球面覆盖引导自研 | 论文方法论公开但代码未放；实现量小（IMU 朝向→球面网格） |

## 数据格式

### 精扫采集包（App 导出）
```
scan_<timestamp>/
├── images/frame_00000.jpg ...    # 稳定门控 + 覆盖引导触发的自动帧
├── capture.json                  # 内参(fx/fy/cx/cy/w/h) + 每帧时间戳
└── imu.json                      # 陀螺仪/加速度计流（与帧同源时钟）
```

### 桌面管线中间格式
- `transforms.json`（nerfstudio 格式）：PoseProvider 输出，Brush 直接训练
- `splat.ply`：Brush 输出（3DGS 高斯）
- 最终产物：STL（快扫/打印）、OBJ/GLB（精扫/创作）

## 部署矩阵

| 目标 | 状态 | 说明 |
|---|---|---|
| macOS 桌面管线 | ✅ 已验证 | 快扫 25s / 精扫全链路见 docs/04 |
| Android APK（采集+快扫CPU） | ✅ 已编译 | app-debug.apk；端侧 TripoSR ONNX 部署见下 |
| 骁龙 QNN NPU | 🔜 roadmap | TripoSR → ONNX → INT8 量化 → QNN HTP |
| Android 端侧 3DGS | 🔜 roadmap | libbrush_app.so 已编译（arm64-v8a），待 App 集成 |

## 快扫端侧模型部署（Roadmap 细节）

```bash
# 1. 导出 ONNX（含 PyMCubes 网格提取融合进图）
python tools/export_truposr_onnx.py   # 待实现：torch.onnx.export
# 2. 量化 INT8（静态，校准集用 Objaverse-LVIS 子集）
python -m onnxruntime.quantization.quantize ...
# 3. 推入 App
adb push truposr_qnn.onnx /sdcard/Android/data/com.scanforge.app/files/models/
```

## 许可隔离（详见 NOTICE.md）

NC 组件（VGGT 等）只存在于桌面管线的可插拔目录，不进 App、不进主依赖。
商业发行版 = 本仓库 - pipeline/scanforge/poses/NC 插件 + 自研位姿模型。
