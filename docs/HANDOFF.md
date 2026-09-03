# ScanForge 交接文档

> 写给下一台机器上的自己（或任何接手的人）。目标：30 分钟内在新机器上恢复全部能力。

## 项目是什么

开源安卓物体级 3D 扫描：**双模式**——
- **⚡ 快扫**：拍 1~4 张照片 → TripoSR（MIT）→ 水密 STL（可 3D 打印），端侧秒级
- **🎯 精扫**：绕物体拍照（App 引导+IMU）→ VGGT 出相机位姿 → Brush 3DGS 训练 → Poisson 网格 → OBJ/GLB

不依赖 Google ARCore（国产机通吃）；NC 许可组件隔离在可插拔位姿模块（商用只需替换它）。

## 新机器环境要求

| 组件 | 版本 | 用途 |
|---|---|---|
| JDK | 21（Temurin 验证过） | Gradle/APK |
| Android SDK | platform 34 + build-tools + platform-tools + **NDK 28.2.13676358** | App + Brush 安卓库 |
| Rust | 1.88+，target `aarch64-linux-android`（真机库）+ cargo-ndk | Brush |
| Python | 3.12（uv 管理即可） | 管线 |
| Homebrew 包 | open3d 无需 brew（pip 装） | — |

```bash
# 一键拉三方件（TripoSR + Brush + 补丁）
./scripts/setup_third_party.sh

# Python 环境（两个 venv：管线 / VGGT）
uv venv .venv-pipeline --python 3.12
uv pip install --python .venv-pipeline -r pipeline/requirements.txt
uv venv .venv-vggt --python 3.11
uv pip install --python .venv-vggt torch torchvision numpy==1.26.1 huggingface_hub einops safetensors scipy opencv-python-headless trimesh Pillow
```

## 已验证状态（截至 2026-09-03，全部实测）

| 环节 | 状态 | 数据 |
|---|---|---|
| 快扫 Mac 全链路 | ✅ | 1 图→水密 STL，23.4s（CPU，推理 5.4s） |
| 真机快扫闭环 | ✅ | GT Pro 拍照→拉回 Mac→STL→推回手机预览 |
| VGGT 位姿 | ✅ | 7 图 36.5s（CPU）；精度：平移误差 2.95%（鱼眼数据集上测得，针孔预期更好） |
| 真机精扫端到端 | ✅ | 真机 7 帧→VGGT→Brush 3000iter→12 万面 OBJ/GLB |
| Brush 安卓库 | ✅ | libbrush_app.so 199MB（arm64-v8a） |
| APK | ✅ | 72MB app-debug.apk，GT Pro 实装可跑 |

## 本机已跑通的绝对路径（新机器按此对应）

- Brush 仓库（含补丁）：`../brush`，二进制 `../brush/target/release/brush-cli`
- TripoSR（含补丁）：`../poc/TripoSR`，venv：`../poc/tsr-venv`
- VGGT：`../poc/vggt`，venv：`../poc/vggt-venv`（权重缓存 ~5GB 在 ~/.cache/huggingface）
- Open3D venv：`../poc/.venv`
- 真机数据：`../poc/phone_proscan/`（真机 7 帧+产物）
- 桌面测试集：`../poc/dozer_run/`（dozer 96 帧）

新机器建议保持同样相对布局，或改 `pipeline/pro_scan.py::find_brush()/find_venv()` 的探测路径（也支持环境变量 `SCANFORGE_BRUSH` / `SCANFORGE_PYTHON`）。

## 我们踩过的坑（重要，勿重复踩）

### 上游 bug（已在本地修，可提 PR）
1. **Brush/rrfd 安卓构建崩**：jni 0.22 改了 API（8 处编译错）→ 降级 jni 0.21 + 补 tokio fs feature
2. **Brush headless 无产物**：brush-cli 加 `--output`（splat_view.latest() → splat_to_ply）
3. **TripoSR 依赖 torchmcubes**（需 CUDA 编译）→ PyMCubes 兼容层（`tools/patches/triposr_pymcubes.py`）
4. **VGGT 的 `torch.hf_hub_download`** 在新 torch 已移除 → huggingface_hub + torch.load

### 荣耀 GT Pro 真机坑（OEM 特性）
5. **JPEG ImageReader 流不回调**（预览正常、拍照无声失败）→ 放弃该路径，改 `TextureView.getBitmap()`（所见即所得，方向天然正确）
6. **预览方向非标**：设备报 sensorOrientation=90 但内容不需旋转 → 最终解 rot=0 + 等比放大（`PreviewTransform` 显式旋转+缩放构造）
7. **Activity 构造期禁碰 Context**：字段初始化调 getSystemService/getApplicationContext 直接崩 → `by lazy`
8. **相机档位选择**：高像素 sensor 的 JPEG 档全超阈值，`first{}` 抛 NoSuchElementException → `firstOrNull{} ?: minByOrNull` 兜底
9. **荣耀限制 logcat**（系统日志拿不到）→ 崩溃用 `adb shell dumpsys dropbox --print data_app_crash` 捞

### 算法坑
10. **SensorManager 矩阵是 row-major**（OpenGL 取列的方式取错）→ 光轴取 index 2/6/10
11. **"移动才进新格/停稳已离格"死锁** → 进新格后锁存 2.5s，期间稳定即拍
12. **Poisson 对噪声点云崩**（Failed to close loop）→ 先统计离群点剔除
13. **VGGT 在 16GB Mac 上 OOM**（EXIT 137）→ `load_state_dict(assign=True)` + 跳过 depth head + ≤8 图/CPU；**注意 VGGT 按 518×518 方形预处理，焦距需按比例换算**

## 待办（优先级序）

1. **正式真机采集**：绕物体 20-30 张（当前只有 7 帧验证版，质量一般）→ 出高质量真机模型
2. **自动拍帧调参**：锁存机制已修但未实战验证（需要真实绕拍数据调 COVERAGE_DONE / 阈值）
3. **TripoSR ONNX 导出 + INT8 量化** → 骁龙 QNN NPU（快扫端侧化，预期 3-8s）
4. **JVM 单元测试**：SphereCoverageGuide 抽纯函数（direction→cell 映射、锁存逻辑），固化上面算法坑
5. **方向自适应**：预览/落盘的 rot 目前硬编码 0（GT Pro 实测值），应读 SENSOR_ORIENTATION 分治 + 首帧自校验
6. **Brush 安卓库集成进 App**（端侧 3DGS 训练）
7. **AI 盲区补全**（Hunyuan3D-Omni 点云条件生成）
8. **发布**：GitHub public + release APK + 演示视频

## 关键命令速查

```bash
# APK 构建
cd scanforge/android && ./gradlew assembleDebug
# 真机安装启动
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.scanforge.app/.MainActivity

# 快扫（图→STL）
python pipeline/quick_scan.py <img|dir> --out model --formats stl obj

# 精扫全链路（采集包→OBJ/GLB）
python pipeline/pro_scan.py <scan_dir> --out model --iters 3000

# 单独 VGGT 位姿（可与 GT 对比评估）
python tools/vggt_poses.py <img_dir> --gt gt.json --out transforms.json --max-images 8

# 崩溃捞取（荣耀 logcat 被限时）
adb shell dumpsys dropbox --print data_app_crash

# 远程操控真机（无需对方操作）
adb shell input tap <x> <y>          # uiautomator dump 拿坐标
adb exec-out screencap -p > s.png    # 截屏看结果
adb pull /storage/emulated/0/Android/data/com.scanforge.app/files/<dir> .
```

## 测试策略（用户时间最宝贵）

- **日常迭代**：JVM 单测（算法）+ 桌面管线（数据）——不需要手机
- **UI/流程**：adb 远程操控真机（uiautomator dump 定位 → input tap → screencap 验证），用户零参与
- **物理采集**：唯一需要用户的动作（绕物体），其余全自动
- 模拟器方案评估过：本机磁盘占用 ~2GB 被用户否决；如需可选云端（Firebase Test Lab）
