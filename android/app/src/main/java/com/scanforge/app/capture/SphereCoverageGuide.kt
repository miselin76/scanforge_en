package com.scanforge.app.capture

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.Matrix
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * 球面覆盖引导（自研实现，方法论参考 ICMEW 2026 Object-Centered Capture 思路）。
 *
 * 思路：把"相机光轴方向"映射到以物体为中心的球面网格（等纬度带划分），
 * 实时统计哪些网格已覆盖。极区网格球面面积小，用面积加权，避免用户在
 * 极点附近拍太多、赤道拍太少。覆盖率达到阈值时提示完成。
 *
 * 坐标系约定：使用设备相机光轴在世界系下的单位向量。
 * 物体参考方向 = 采集开始时用户对准物体的第一帧光轴方向。
 * 该方向被归为球面 (theta=0) 的"前向"。
 */
class SphereCoverageGuide(
    private val latBands: Int = 6,      // 纬度带数（-90..90 均分）
    private val lonSegmentsBase: Int = 12, // 赤道经度分段数；越靠极点分段越少
) {
    /** 覆盖率 [0,1]（面积加权） */
    var coverage: Float = 0f
        private set

    /** 朝向传感器回调计数（诊断用：一直为 0 = 传感器没数据） */
    var rotationSampleCount: Int = 0
        private set

    /** 稳定状态：设备足够静止，可以拍照 */
    var stable: Boolean = false
        private set

    /** 进新格后锁存 2.5s：期间稳定即视为可拍（解"移动进新格/停稳已离格"死锁） */
    @Volatile var newCellLatchUntilNs: Long = 0L
        private set

    val enteredNewCell: Boolean
        get() = System.nanoTime() < newCellLatchUntilNs

    // ---- 覆盖统计 ----
    private val cellArea: FloatArray          // 每格球面面积权重
    private val covered: BooleanArray         // 已覆盖
    private var totalArea = 0f
    private var coveredArea = 0f
    private var refAxis: FloatArray? = null   // 物体参考方向（世界系，单位向量）

    // ---- 稳定门控 ----
    private var lastGyroTs: Long = 0
    private var lastGyro: FloatArray = floatArrayOf(0f, 0f, 0f)
    private var lastAccel: FloatArray = floatArrayOf(0f, 0f, 0f)

    /** 平滑后的设备朝向（旋转矩阵，column-major，世界系） */
    private val rotMatrix = FloatArray(16)

    companion object {
        // 稳定门控阈值（rad/s 与 m/s²）：手抖检测
        const val GYRO_STABLE_THRESHOLD = 0.15f
        const val ACCEL_STABLE_THRESHOLD = 1.2f
        // 覆盖完成阈值（普通绕拍不俯拍时极区不可达，阈值从宽）
        const val COVERAGE_DONE = 0.6f
    }

    init {
        cellArea = FloatArray(latBands * lonSegmentsBase)
        for (i in 0 until latBands) {
            val lat0 = -Math.PI.toFloat() / 2 + Math.PI.toFloat() * i / latBands
            val lat1 = -Math.PI.toFloat() / 2 + Math.PI.toFloat() * (i + 1) / latBands
            val bandArea = 2f * Math.PI.toFloat() * (sin(lat1) - sin(lat0)) // 单位球环带面积
            val nSeg = segmentsForBand(i)
            for (j in 0 until nSeg) cellArea[i * lonSegmentsBase + j] = bandArea / nSeg
        }
        covered = BooleanArray(cellArea.size)
        totalArea = cellArea.sum()
    }

    /** 纬度带 i 的经度分段数：极点附近少、赤道多（面积均匀） */
    private fun segmentsForBand(i: Int): Int {
        val midLat = abs(-Math.PI.toFloat() / 2 + Math.PI.toFloat() * (i + 0.5f) / latBands)
        val n = (lonSegmentsBase * cos(midLat)).toInt().coerceAtLeast(3)
        return n
    }

    /**
     * GAME_ROTATION_VECTOR 回调：更新朝向、覆盖率。
     * @param calibrated 是否已做过第一帧对准（refAxis 已设置）
     */
    fun onRotationVector(event: SensorEvent) {
        rotationSampleCount++
        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
        // 相机光轴 = 设备 -Z 轴在世界系下的方向。
        // 注意：SensorManager 的输出是 row-major 存储（非 OpenGL column-major），
        // 第 3 列元素位于 index 2、6、10。取负即光轴。
        val axis = normalize(floatArrayOf(-rotMatrix[2], -rotMatrix[6], -rotMatrix[10]))
        if (refAxis == null) {
            refAxis = axis.copyOf()
            markCell(axis)
        } else {
            if (markCell(axis)) {
                newCellLatchUntilNs = System.nanoTime() + 2_500_000_000L
            }
        }
    }

    fun onGyro(event: SensorEvent) {
        lastGyro = event.values.copyOf()
        lastGyroTs = event.timestamp
        updateStability()
    }

    fun onAccel(event: SensorEvent) {
        // 线性加速度（TYPE_LINEAR_ACCELERATION 已去重力）
        lastAccel = event.values.copyOf()
        updateStability()
    }

    private fun updateStability() {
        val w = magnitude(lastGyro)
        val a = magnitude(lastAccel)
        stable = w < GYRO_STABLE_THRESHOLD && a < ACCEL_STABLE_THRESHOLD
    }

    /** 把光轴映射到球面格并标记；返回是否新覆盖 */
    private fun markCell(axis: FloatArray): Boolean {
        val ref = refAxis ?: return false
        // 以 ref 为球面北极建立局部系：ref = up
        val up = ref
        val eastRaw = cross(floatArrayOf(0f, 1f, 0f), up)
        if (magnitude(eastRaw) < 0.1f) return false // 光轴接近竖直，本帧退化
        val east = normalize(eastRaw)
        val north = cross(up, east)

        val d = axis
        val lat = asin(dot(d, up).coerceIn(-1f, 1f))
        val lon = atan2(dot(d, east), dot(d, north))

        val band = ((lat + Math.PI.toFloat() / 2) / Math.PI.toFloat() * latBands)
            .toInt().coerceIn(0, latBands - 1)
        val nSeg = segmentsForBand(band)
        val seg = (((lon + Math.PI.toFloat()) / (2f * Math.PI.toFloat())) * nSeg)
            .toInt().mod(nSeg)

        val idx = band * lonSegmentsBase + seg
        if (!covered[idx]) {
            covered[idx] = true
            coveredArea += cellArea[idx]
            coverage = coveredArea / totalArea
            return true
        }
        return false
    }

    /** 覆盖是否达标 */
    val done: Boolean get() = coverage >= COVERAGE_DONE

    // ---- 小工具 ----
    /** 归一化并返回（不修改入参） */
    private fun normalize(v: FloatArray): FloatArray {
        val n = magnitude(v)
        if (n <= 1e-8f) return v.copyOf()
        return floatArrayOf(v[0] / n, v[1] / n, v[2] / n)
    }
    private fun magnitude(v: FloatArray) = kotlin.math.sqrt(
        v[0] * v[0] + v[1] * v[1] + v[2] * v[2]
    )
    private fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    private fun cross(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0],
    )
}
