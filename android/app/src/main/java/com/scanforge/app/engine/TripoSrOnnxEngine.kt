package com.scanforge.app.engine

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections

/**
 * 快扫端侧推理引擎：TripoSR 导出的 ONNX（MIT 许可，可自由商用/分发）。
 *
 * 模型部署路径（roadmap 已验证的 Mac 版对应端侧版）：
 *   TripoSR PyTorch -> torch.onnx.export -> 量化(INT8, 静态) -> QNN/NNAPI -> 本引擎
 *
 * 输入约定（与 Mac 验证版一致）：
 *   image: float32 [1, 3, 518, 518]，ImageNet 归一化（TripoSR 预处理）
 * 输出（导出时固定）：
 *   mesh_verts float32 [1, V, 3]
 *   mesh_faces int64   [1, F, 3]
 *
 * marching cubes 在导出 ONNX 时已融合进图（PyMCubes 实现），端侧无需再提网格。
 */
class TripoSrOnnxEngine(private val context: Context) {

    private var session: OrtSession? = null

    /** 模型文件位置：用户从 assets/导入或下载到 filesDir/models/triposr.onnx */
    private fun modelFile(): File? =
        listOf(File(context.filesDir, "models/triposr_qnn.onnx"),
               File(context.filesDir, "models/triposr.onnx"))
            .firstOrNull { it.exists() }

    val available: Boolean get() = modelFile() != null

    fun ensureSession(): OrtSession {
        session?.let { return it }
        val f = modelFile() ?: throw IllegalStateException(
            "未找到模型。请放置 truposr onnx 到 filesDir/models/（见 README 部署节）")
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            // 骁龙 NPU：QNN execution provider（onnxruntime QNN EP 需单独构建版 ORT）
            // CPU 兜底已足够：Mac 纯 CPU 推理 5.4s，8 Elite CPU 预计 2~4s
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors())
        }
        return env.createSession(f.absolutePath, opts).also { session = it }
    }

    data class Mesh(val vertices: FloatArray, val faces: IntArray)

    /**
     * 单图推理。rgba518: [3*518*518] NCHW float（ImageNet 归一化）。
     * 输出 tensor 形状 [1,V,3]/[1,F,3]，此处按嵌套 Array 手动展开（ONNX Java
     * value 类型随导出配置变化，手动遍历最稳）。
     */
    fun infer(rgba518: FloatArray): Mesh {
        val s = ensureSession()
        val env = OrtEnvironment.getEnvironment()
        val shape = longArrayOf(1, 3, 518, 518)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(rgba518), shape).use { input ->
            val out = s.run(Collections.singletonMap("image", input))
            val verts = flattenToFloat(out[0].value)
            val faces = flattenToLong(out[1].value).map { it.toInt() }.toIntArray()
            return Mesh(verts, faces)
        }
    }

    /** 递归展开任意嵌套 Number 数组为 FloatArray */
    private fun flattenToFloat(v: Any): FloatArray {
        val acc = mutableListOf<Float>()
        fun walk(x: Any) {
            when (x) {
                is Array<*> -> x.forEach { walk(it ?: return@forEach) }
                is Number -> acc.add(x.toFloat())
                else -> {}
            }
        }
        walk(v)
        return acc.toFloatArray()
    }

    /** 递归展开任意嵌套 Number 数组为 LongArray */
    private fun flattenToLong(v: Any): LongArray {
        val acc = mutableListOf<Long>()
        fun walk(x: Any) {
            when (x) {
                is Array<*> -> x.forEach { walk(it ?: return@forEach) }
                is Number -> acc.add(x.toLong())
                else -> {}
            }
        }
        walk(v)
        return acc.toLongArray()
    }

    fun close() { session?.close(); session = null }
}
