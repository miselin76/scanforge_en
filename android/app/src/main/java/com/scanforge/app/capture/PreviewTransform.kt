package com.scanforge.app.capture

import android.graphics.Matrix
import android.graphics.RectF
import android.view.TextureView

/**
 * Camera2 预览 transform：按设备 sensorOrientation 分治（不再假设全部是 90）。
 * 踩坑史（荣耀 GT Pro 实测）：
 *  - 假设 90 上官方算法 → 画面横躺（该设备非 90）
 *  - 无条件不转 + CENTER → 方向错且偏移
 *  → 正解：运行时读 SENSOR_ORIENTATION，分值处理
 */
object PreviewTransform {

    fun apply(view: TextureView, bufferW: Int, bufferH: Int, sensorOrientation: Int) {
        val viewW = view.width.toFloat()
        val viewH = view.height.toFloat()
        if (viewW <= 0 || viewH <= 0 || bufferW <= 0 || bufferH <= 0) return

        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewW, viewH)
        when (sensorOrientation) {
            90, 270 -> {
                // 官方 Camera2Basic 算法：宽高互换矩形 + FILL + 旋转
                val bufferRect = RectF(0f, 0f, bufferH.toFloat(), bufferW.toFloat())
                bufferRect.offset(
                    viewRect.centerX() - bufferRect.centerX(),
                    viewRect.centerY() - bufferRect.centerY(),
                )
                matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
                matrix.postRotate(
                    if (sensorOrientation == 90) 90f else 270f,
                    viewRect.centerX(), viewRect.centerY(),
                )
            }
            else -> {
                // sensorOrientation == 0（或非标）：内容方向已正，仅保比例居中
                val bufferRect = RectF(0f, 0f, bufferW.toFloat(), bufferH.toFloat())
                matrix.setRectToRect(bufferRect, viewRect, Matrix.ScaleToFit.CENTER)
            }
        }
        view.setTransform(matrix)
    }
}
