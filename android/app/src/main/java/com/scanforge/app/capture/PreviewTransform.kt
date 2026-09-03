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
     * @param bufferW 相机输出宽（如 1280）
     * @param bufferH 相机输出高（如 960）
     *
     * 真机实测（荣耀 GT Pro / Android 16）：预览 SurfaceTexture 的内容方向
     * 已经与屏幕一致，额外旋转会导致画面横转 90°——因此只做"保比例居中"
     * 修正拉伸变形，不再 postRotate。
     */
    fun apply(view: TextureView, bufferW: Int, bufferH: Int) {
        val viewW = view.width.toFloat()
        val viewH = view.height.toFloat()
        if (viewW <= 0 || viewH <= 0 || bufferW <= 0 || bufferH <= 0) return

        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewW, viewH)
        val bufferRect = RectF(0f, 0f, bufferW.toFloat(), bufferH.toFloat())
        matrix.setRectToRect(bufferRect, viewRect, Matrix.ScaleToFit.CENTER) // 保比例，居中（可能留黑边）
        view.setTransform(matrix)
    }
}
