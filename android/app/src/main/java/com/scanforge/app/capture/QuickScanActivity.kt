package com.scanforge.app.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.scanforge.app.engine.TripoSrOnnxEngine
import com.scanforge.app.export.MeshExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * 快扫：拍 1~4 张 → 端侧 TripoSR ONNX → STL/OBJ。
 *
 * 相机实现要点（真机踩坑记录）：
 *  1. JPEG 流必须持续 drain（acquireLatestImage + close），否则 ImageReader
 *     buffer 塞满会背压挂起整条 capture pipeline —— 预览黑屏/冻住的根因。
 *     拍照改为 pendingShot 标志：点击置位，drain 循环里消费一帧后复位。
 *  2. openCamera 防重入（onResume/onSurfaceTextureAvailable 双入口）。
 */
class QuickScanActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var hud: TextView
    private lateinit var outDir: File

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var bg: Handler? = null
    private var bgThread: HandlerThread? = null
    @Volatile private var opened = false
    private var sensorOrientation = 90

    private var shotCount = 0
    @Volatile private var pendingShot = false
    @Volatile private var sessionReady = false
    private val shots = mutableListOf<File>()
    private val engine by lazy { TripoSrOnnxEngine(this) }
    private var rootView: FrameLayout? = null
    private var genButton: Button? = null

    companion object { private const val MAX_SHOTS = 4 }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        outDir = File(getExternalFilesDir(null), "quick_${System.currentTimeMillis()}")
        outDir.mkdirs()

        val root = FrameLayout(this)
        rootView = root
        textureView = TextureView(this)
        root.addView(textureView)
        hud = TextView(this).apply {
            text = if (engine.available) "⚡ 端侧模式：拍 1~$MAX_SHOTS 张，秒出 STL"
                   else "拍 1~$MAX_SHOTS 张（端侧模型未部署，拍摄后走桌面管线）"
            textSize = 16f; setPadding(24, 48, 24, 24)
        }
        root.addView(hud)
        val btn = Button(this).apply {
            text = "拍照"
            setOnClickListener { takeShotFromPreview() }
        }
        root.addView(btn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = 120 })
        setContentView(root)

        if (checkSelfPermission(android.Manifest.permission.CAMERA)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), 1)
        }
    }

    /**
     * 从预览直接抓图（TextureView.getBitmap）：
     * 1) 绕开荣耀 JPEG 流不回调的 OEM 行为；2) 抓到的即屏幕所见（方向天然正确）。
     * 必须在 UI 线程调用。
     */
    private fun takeShotFromPreview() {
        if (shotCount >= MAX_SHOTS) {
            Toast.makeText(this, "最多 $MAX_SHOTS 张，点「生成模型」", Toast.LENGTH_SHORT).show()
            return
        }
        val bmp: Bitmap = try { textureView.bitmap } catch (e: Exception) {
            Toast.makeText(this, "预览未就绪: ${e.message}", Toast.LENGTH_SHORT).show(); return
        } ?: run { Toast.makeText(this, "预览未就绪", Toast.LENGTH_SHORT).show(); return }
        val f = File(outDir, "shot_%02d.jpg".format(shotCount))
        Thread {
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            bmp.recycle()
            runOnUiThread {
                shots.add(f)
                shotCount++
                hud.text = "✅ 已拍 $shotCount/$MAX_SHOTS 张 → ${f.name}\n" +
                    "可换角度继续拍，或点「生成模型」"
                if (shotCount == 1 && genButton == null) {
                    genButton = Button(this).apply {
                        text = "⬇ 生成模型"
                        setOnClickListener { generate() }
                    }
                    rootView?.addView(genButton, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    ).apply { bottomMargin = 40 })
                }
            }
        }.start()
    }

    private fun generate() {
        if (shots.isEmpty()) {
            Toast.makeText(this, "还没拍照", Toast.LENGTH_SHORT).show(); return
        }
        hud.text = "处理中…"
        lifecycleScope.launch {
            if (engine.available) {
                try {
                    val mesh = withContext(Dispatchers.Default) {
                        engine.infer(preprocess(shots.first()))
                    }
                    val m = MeshExporter.Mesh(mesh.vertices, mesh.faces)
                    withContext(Dispatchers.IO) {
                        MeshExporter.writeStl(m, File(outDir, "quick.stl"))
                        MeshExporter.writeObj(m, File(outDir, "quick.obj"))
                    }
                    val msg = "✅ 生成完成\n${outDir}/quick.stl\n(${m.faceCount} 三角面)\n可在主页点「查看 3D 模型」"
                    hud.text = msg
                    Toast.makeText(this@QuickScanActivity, "生成完成 🎉", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    hud.text = "推理失败: ${e.message}\n图像已保留，可走桌面管线"
                    Toast.makeText(this@QuickScanActivity, "推理失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } else {
                val msg = "📸 ${shots.size} 张已保存：\n${outDir.absolutePath}\n\n" +
                    "端侧模型未部署（roadmap），传 Mac 后运行：\n" +
                    "python pipeline/quick_scan.py <目录> --out model\n" +
                    "（实测 25s 出水密 STL）"
                hud.text = msg
                Toast.makeText(this@QuickScanActivity, "已保存 ${shots.size} 张，见屏幕说明", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** TripoSR 预处理：中心 padding 方形 + 518 缩放 + ImageNet 归一化 -> NCHW float */
    private fun preprocess(file: File): FloatArray {
        val bmp = BitmapFactory.decodeFile(file.absolutePath)
        val sq = padToSquare(bmp)
        val small = Bitmap.createScaledBitmap(sq, 518, 518, true)
        val px = IntArray(518 * 518)
        small.getPixels(px, 0, 518, 0, 0, 518, 518)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val out = FloatArray(3 * 518 * 518)
        for (i in px.indices) {
            val r = (px[i] shr 16 and 0xFF) / 255f
            val g = (px[i] shr 8 and 0xFF) / 255f
            val b = (px[i] and 0xFF) / 255f
            out[i] = (r - mean[0]) / std[0]
            out[518 * 518 + i] = (g - mean[1]) / std[1]
            out[2 * 518 * 518 + i] = (b - mean[2]) / std[2]
        }
        return out
    }

    private fun padToSquare(src: Bitmap): Bitmap {
        val side = maxOf(src.width, src.height)
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(android.graphics.Color.GRAY)
        c.drawBitmap(src, (side - src.width) / 2f, (side - src.height) / 2f, Paint())
        return out
    }

    // ---------------- Camera2 ----------------

    override fun onResume() {
        super.onResume()
        opened = false
        bgThread = HandlerThread("qcam").also { it.start() }
        bg = Handler(bgThread!!.looper)
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                PreviewTransform.apply(textureView, 1280, 960, sensorOrientation.toFloat())
                open()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                PreviewTransform.apply(textureView, 1280, 960, sensorOrientation.toFloat())
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        if (textureView.isAvailable) open()
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            runOnUiThread { hud.text = "需要相机权限才能扫描" }
            return
        }
        if (opened) return
        opened = true
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.first {
            cm.getCameraCharacteristics(it)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
        sensorOrientation =
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        PreviewTransform.apply(textureView, 1280, 960, sensorOrientation.toFloat())
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                camera = cam
                val surface = Surface(textureView.surfaceTexture)
                cam.createCaptureSession(listOf(surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_AF_MODE,
                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }
                            s.setRepeatingRequest(req.build(), null, bg)
                            sessionReady = true
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            runOnUiThread { hud.text = "❌ 相机会话配置失败" }
                        }
                    }, bg)
            }
            override fun onDisconnected(cam: CameraDevice) = cam.close()
            override fun onError(cam: CameraDevice, e: Int) = cam.close()
        }, bg)
    }

    override fun onPause() {
        super.onPause()
        sessionReady = false
        opened = false
        session?.close(); session = null
        camera?.close(); camera = null
        bgThread?.quitSafely(); bgThread = null
    }
}
