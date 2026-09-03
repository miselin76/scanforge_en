package com.scanforge.app.capture

import android.graphics.Matrix
import android.graphics.RectF
import android.view.Surface
import android.view.TextureView

/**
 * Camera2 预览方向/比例适配（后置 sensorOrientation=90 场景）。
 * 未做该适配时：预览被拉伸变形（横 sensor 硬塞竖屏）——真机踩坑记录。
 */
object PreviewTransform {

    /**
     * @param view 预览 TextureView
     * @param bufferW 相机输出宽（如 1280，横 sensor 原始宽）
     * @param bufferH 相机输出高（如 960）
     * 逻辑：把 buffer 矩形旋转 90° 后 FILL 到 view 矩形（Camera2Basic 官方算法简化版）。
     */
    fun apply(view: TextureView, bufferW: Int, bufferH: Int, rotationDeg: Int = 90) {
        val viewW = view.width.toFloat()
        val viewH = view.height.toFloat()
        if (viewW <= 0 || viewH <= 0) return

        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewW, viewH)
        // 旋转后的逻辑 buffer：宽高互换
        val bufferRect = RectF(0f, 0f, bufferH.toFloat(), bufferW.toFloat())
        val cx = viewRect.centerX()
        val cy = viewRect.centerY()
        bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.CENTER) // 保比例，居中
        matrix.postRotate(rotationDeg.toFloat(), cx, cy)
        view.setTransform(matrix)
    }
}
