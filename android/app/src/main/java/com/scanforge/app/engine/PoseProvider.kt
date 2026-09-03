package com.scanforge.app.engine

import android.content.Context
import java.io.File

/**
 * 可插拔位姿接口 —— 本项目的架构核心（见 NOTICE.md 许可分层）。
 *
 * 手机端只负责采集（图像+IMU+内参），位姿估计在桌面管线通过本接口注入：
 *   - VGGTPoseProvider   （默认，Meta VGGT 权重，非商用许可，开源/研究可自由使用）
 *   - MASt3RPoseProvider （备选，CC BY-NC-SA）
 *   - 自研/商用模型       （未来商业发行版替换点，仅需实现本接口）
 *
 * 端侧实时位姿（如自研轻量 VGGT 蒸馏版部署 ONNX）同样实现本接口。
 */
/** 位姿估计结果（顶层，供各实现类共用） */
data class PoseResult(
    val transforms: List<FloatArray>, // 每个 16 元素 column-major c2w
    val focalLengthsPx: FloatArray,
    val imageWidth: Int,
    val imageHeight: Int,
)

interface PoseProvider {
    val name: String

    /**
     * 对一组图像估计相机位姿。
     * @return 每帧 4x4 camera-to-world（OpenGL/NeRF 约定：+X 右 +Y 上 -Z 前，
     *         与 nerfstudio transforms.json 一致）+ 每帧焦距（像素）
     */
    suspend fun estimatePoses(images: List<File>): PoseResult
}

/** 位姿提供方注册表：桌面管线按名字加载；未来云端/端侧同构替换。 */
object PoseRegistry {
    fun default(): String = "vggt"

    fun create(name: String): PoseProvider = when (name) {
        "vggt" -> VGGTPoseProvider()
        else -> throw IllegalArgumentException("unknown pose provider: $name")
    }
}

/**
 * VGGT 位姿提供方（桌面端实现入口）。
 * 安卓端此实现为占位：端侧暂不跑 ViT-5B 级模型；采集数据由桌面管线
 * pipeline/pro_scan.py 调 tools/vggt_poses.py 完成位姿估计。
 */
class VGGTPoseProvider : PoseProvider {
    override val name = "vggt"
    override suspend fun estimatePoses(images: List<File>): PoseResult {
        throw UnsupportedOperationException(
            "VGGT 推理在桌面管线运行（python tools/vggt_poses.py）。" +
                "端侧请等待轻量蒸馏模型（roadmap）或使用云端插件。"
        )
    }
}
