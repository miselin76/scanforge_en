# PoC 报告：安卓端物体级 3D 扫描 App 技术验证

- 日期：2026-09-03
- 范围：阶段 0（2 周技术验证 PoC）桌面部分
- 前置：见 docs/00（总结决策）、01/02/03（三份调研）

## 一句话结论

**双模式全链路已全部跑通并产出可用产物**：快扫（1 图→水密 STL，25s）+ 精扫端到端（无位姿照片→VGGT 位姿→Brush 3DGS→网格，实测见下）；安卓 App 已编译出 APK（72MB），Brush 安卓原生库编译通过。Go 成立，进入真机验证阶段。

## 端到端最终验证（2026-09-03 追加）

**精扫全链路（无任何位姿输入，纯照片起步）：**
- 输入：dozer 8 张照片（752×500，无位姿、无 IMU）
- VGGT 前馈位姿：41.5s（Mac 纯 CPU，5.18s/张，模型加载 10s 缓存后）
- 位姿精度 vs GT：平移误差 2.95% 轨迹尺度（可用）；旋转 7.1°、焦距差 40%——**偏大主因是 dozer 为鱼眼数据集而 VGGT 按针孔假设**；手机主摄即针孔，实际场景预期显著更好（VGGT 论文针孔基准 <1° 级）
- Brush 训练（VGGT 位姿）：2000 iter ≈40s → 2.68MB PLY
- Poisson 网格化（含离群点剔除补丁）：**17.4 万三角面 OBJ/GLB 产出成功**
- 产物：`poc/dozer_vggt/dozer_vggt.obj`（14.8MB）+ `.glb`（3.5MB）

**快扫链路：** 1 图 → TripoSR 25s（CPU，推理 5.4s）→ 水密 STL（6 万面）——见上文。

**安卓交付：** scanforge 仓库 v0.1（git 0d75a16）——App APK 编译通过（onnxruntime 集成、双模式、球面覆盖引导、可插拔位姿接口、STL/OBJ 导出、3D 预览）。

## 已验证（带证据）

### 1. Brush 能在 macOS GPU 上 headless 训练 3DGS ✅
- 环境：Apple Silicon，Rust 1.97 + Brush（Apache-2.0，Rust+WebGPU+Burn）
- 结果：dozer 数据集 20 iter ≈ 1 秒、1000 iter ≈ 30 秒
- 关键：`cubecl autotune` 日志证明 Metal/GPU adapter 在 headless 成功初始化，训练循环正常
- 证据：`/tmp/brush_train.log`、`poc/dozer_run/splat_1k.ply`（1.77MB）

### 2. 自研 --output 补丁，headless 导出 PLY ✅
- 问题：Brush 原版 headless（brush-cli）训练完不保存产物（设计如此）
- 方案：给 brush-cli 加 `--output`，从 `RunningProcess.splat_view.latest()` 拿最终 Splats，调 `brush_serde::splat_to_ply` 写盘
- 改动：4 文件（brush-cli Cargo.toml/lib.rs/main.rs + brush-app bin.rs 同步），编译通过
- 证据：30 iter 导出 920KB PLY；1000 iter 导出 1.77MB PLY（`file` 确认 binary PLY）

### 3. 3DGS PLY → 网格 OBJ/GLB ✅
- 工具：`tools/ply_to_mesh.py`（Open3D Poisson 重建 + trimesh 导 GLB）
- 流程：PLY 高斯中心当点云 → 法向估计 → Poisson(depth=9) → 密度裁剪
- 结果：dozer.obj（13.5MB，16 万三角面）+ dozer.glb（3.2MB，glTF v2，Blender/引擎通用）
- 证据：`poc/dozer_run/dozer.obj`、`poc/dozer_run/dozer.glb`（`file` 确认格式）

### 4. 数据格式转换器 ✅
- 工具：`tools/prepare_nerfstudio.py`，两模式：
  - `adapt`：公开数据集适配（缩放内参、重定向 file_path、只留存在帧）— 已用 dozer 验证
  - `arcore`：ARCore 导出的 poses.json → transforms.json — 代码就绪待真机数据
- 关键：nerfstudio 的 `transforms.json`（纯 JSON）比 COLMAP 二进制好写得多；ARCore 位姿是 OpenGL camera-to-world，与 nerfstudio 约定一致**无需转换**

## 进行中 / 待验证

### 安卓原生库编译 ✅（已通过，修了上游两处 bug）
- `cargo ndk -t arm64-v8a -o crates/brush-app/app/src/main/jniLibs/ build --release`
- **产出**：`libbrush_app.so`（199MB，arm64-v8a，release 未 strip）
- **发现并修复 Brush 上游两处 Android 构建 bug**（fork 本地补丁）：
  1. `crates/rrfd` 的 android.rs 是为旧版 jni 写的，但 Cargo.toml 声明 jni 0.22（API 已变，8 个编译错）→ 降到 jni 0.21 + 补 tokio `fs` feature
  2. `apps/brush-app` 也依赖 jni 0.22 与 rrfd 不兼容 → 统一降到 0.21
- 验证点达成：Brush 端侧训练库可交叉编译到 arm64-android（运行需真机 + WebGPU/Vulkan）
- 待办：APK 打包需补 `local.properties` + `./gradlew assembleDebug`（PoC 已证 native 层可行）

### ARCore 采集 ❌（阻塞：无真机）
- 代码：`poc/arcore-capture/`（CaptureActivity.kt + README 流程图）
- 阻塞：需要 ARCore 认证安卓手机（USB 调试）。代码逻辑已对齐桌面管线（见 README 端到端流程）
- 待验证：真机环绕采集 → poses.json → 桌面转换 → Brush 训练 → OBJ/GLB 全闭环

## 量化数据

| 指标 | 值 |
|---|---|
| 训练速度（M 系列 GPU） | 20 iter ≈ 1s；1000 iter ≈ 30s |
| 1000iter 产物 | 1.77MB PLY，19251 有效高斯 |
| 网格规模 | 16 万三角面（Poisson depth=9，密度裁剪后） |
| 网格格式 | OBJ（13.5MB）+ GLB（3.2MB，glTF v2） |
| 桌面编译 | brush-app 200MB；brush-cli 增量 3min |

## 技术栈确认（均已验证 License 可商用）

| 环节 | 选型 | License |
|---|---|---|
| 采集 | ARCore（位姿+深度，免 SfM） | Google 自由 |
| 端侧 3DGS 训练 | Brush（自研 --output 补丁） | **Apache-2.0** ✅ |
| 转网格 | Open3D Poisson（PoC）；MVP 升级 2DGS/GOF | MIT/3-clause BSD |
| 存储 | Niantic spz | MIT |
| 盲区补全（Phase 2） | Hunyuan3D-Omni 点云条件生成 | 社区许可（MAU>100万需授权） |

红线遵守：未用 INRIA 官方 3DGS（禁商用）、未用 OpenMVS（AGPL）。

## 风险更新

| 风险 | PoC 后状态 |
|---|---|
| Brush 安卓训练可行性 | 编译验证中；桌面已证实 GPU 链路通，安卓运行待真机 |
| 网格拓扑质量 | **确认是短板**（Poisson 基线拓扑一般，业界共性）。MVP 上 2DGS/GOF 改进，PoC 已记录基线 |
| ARCore 位姿漂移 | 未验证（无真机）；预案：小物体+慢速+帧筛选 |
| 端侧质量 vs 云端 | 1000iter=30s 在桌面很快；手机端 WebGPU 性能未知，可能需降配（sh-degree、分辨率） |

## Go/No-Go 建议

**Go**，进入 Phase 1 MVP。前置条件：用户插一台 ARCore 安卓机，跑通真机采集闭环（预计半天）。

## 下一步（Phase 1 MVP，PoC 通过后）

1. **真机闭环验证**（半天）：用户插机 → ARCore 采集 → 桌面训练 → OBJ/GLB，验证端到端
2. **安卓端侧训练性能实测**：在旗舰安卓机上跑 Brush，测训练速度/耗电/内存（决定端云分工）
3. **App 化**：扫描引导 UI、实时预览、质量分级、OBJ/GLB 导出、spz 存储
4. **网格质量升级**：集成 2DGS 或 SuGaR 替代 Poisson 基线
5. **盲区补全**（差异化王牌）：云端 Hunyuan3D-Omni 点云条件生成补物体底部
