package com.scanforge.app

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.scanforge.app.capture.ProCaptureActivity
import com.scanforge.app.capture.QuickScanActivity
import com.scanforge.app.viewer.MeshViewerActivity

/**
 * ScanForge 主界面：模式选择。
 */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "🔨 ScanForge"
            textSize = 28f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, pad * 2)
        })
        root.addView(TextView(this).apply {
            text = "开源物体级 3D 扫描 · 不依赖 Google 服务"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, pad * 3)
        })
        fun btn(label: String, sub: String, cb: () -> Unit) = Button(this).apply {
            text = "$label\n$sub"
            setOnClickListener { cb() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = pad }
        }
        root.addView(btn("⚡ 快扫", "拍 1~4 张 → 秒出可打印 STL") {
            startActivity(Intent(this, QuickScanActivity::class.java))
        })
        root.addView(btn("🎯 精扫", "绕拍一圈 → 毫米级 3DGS 模型") {
            startActivity(Intent(this, ProCaptureActivity::class.java))
        })
        root.addView(btn("👀 查看 3D 模型", "预览已生成的 STL/OBJ") {
            startActivity(Intent(this, MeshViewerActivity::class.java))
        })
        setContentView(root)
    }
}
