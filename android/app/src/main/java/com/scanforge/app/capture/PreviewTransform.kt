package com.scanforge.app.capture

import android.graphics.Matrix
import android.view.TextureView
import kotlin.math.max

/**
 * Camera2 预览 transform：显式"旋转+缩放"构造（数学直白，告别官方 trick 的反直觉语义）。
 *
 * 步骤（围绕屏幕中心）：
 *   1. postRotate(rot)                     —— 把横 buffer 内容转正
 *   2. postScale(scale, scale)             —— scale = max(viewW/rotH, viewH/rotW)，等比放大到铺满（FILL，裁边）
 *
 * rot 按设备实测校准（方向不对换 270/0/180）
 */
object PreviewTransform {

    fun apply(view: TextureView, bufferW: Int, bufferH: Int, rot: Float) {
        val viewW = view.width.toFloat()
        val viewH = view.height.toFloat()
        if (viewW <= 0 || viewH <= 0 || bufferW <= 0 || bufferH <= 0) return

        val cx = viewW / 2f
        val cy = viewH / 2f
        val m = Matrix()

        when (rot) {
            90f, 270f -> {
                // 旋转后内容逻辑尺寸：宽高互换
                val rotW = bufferH.toFloat()
                val rotH = bufferW.toFloat()
                val scale = max(viewW / rotW, viewH / rotH)
                m.postRotate(rot, cx, cy)
                m.postScale(scale, scale, cx, cy)
            }
            180f -> {
                val scale = max(viewW / bufferW, viewH / bufferH)
                m.postRotate(180f, cx, cy)
                m.postScale(scale, scale, cx, cy)
            }
            else -> {
                val scale = max(viewW / bufferW, viewH / bufferH)
                m.postScale(scale, scale, cx, cy)
            }
        }
        view.setTransform(m)
    }
}
