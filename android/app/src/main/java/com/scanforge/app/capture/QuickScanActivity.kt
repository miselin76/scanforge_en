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
 * 两条路径：
 *  A. 端侧推理（模型已放置 filesDir/models/）→ 秒级出 STL，一键完成
 *  B. 模型未就位 → 图像保存 + 提示传桌面 pipeline/quick_scan.py（效果同源）
 */
class QuickScanActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var hud: TextView
    private lateinit var outDir: File

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var bg: Handler? = null
    private var bgThread: HandlerThread? = null

    private var shotCount = 0
    private val shots = mutableListOf<File>()
    private val engine by lazy { TripoSrOnnxEngine(this) }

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
            text = if (engine.available) "⚡ 端侧模式：拍 ${1}~$MAX_SHOTS 张，秒出 STL"
                   else "拍 1~$MAX_SHOTS 张（模型未就位，将导出到桌面管线）"
            textSize = 16f; setPadding(24, 48, 24, 24)
        }
        root.addView(hud)
        val btn = Button(this).apply {
            text = "拍照"
            setOnClickListener { takeShot() }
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

    private var genButton: Button? = null

    private fun takeShot() {
        val r = reader ?: return
        val img = r.acquireLatestImage() ?: run {
            Toast.makeText(this, "相机未就绪", Toast.LENGTH_SHORT).show(); return
        }
        val buf = img.planes[0].buffer
        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
        img.close()
        if (shotCount >= MAX_SHOTS) {
            Toast.makeText(this, "最多 $MAX_SHOTS 张，正在处理…", Toast.LENGTH_SHORT).show(); return
        }
        val f = File(outDir, "shot_%02d.jpg".format(shotCount))
        FileOutputStream(f).use { it.write(bytes) }
        shots.add(f)
        shotCount++
        hud.text = "已拍 $shotCount/$MAX_SHOTS 张。可继续换角度拍，或点「生成模型」"

        // 第一次拍照后出现生成按钮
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

    private var rootView: FrameLayout? = null

    private fun generate() {
        hud.text = "处理中…（端侧约几秒 / 或导出桌面）"
        lifecycleScope.launch {
            if (engine.available) {
                try {
                    val mesh = withContext(Dispatchers.Default) {
                        val input = preprocess(shots.first())
                        engine.infer(input)
                    }
                    val m = MeshExporter.Mesh(mesh.vertices, mesh.faces)
                    withContext(Dispatchers.IO) {
                        MeshExporter.writeStl(m, File(outDir, "quick.stl"))
                        MeshExporter.writeObj(m, File(outDir, "quick.obj"))
                    }
                    hud.text = "✅ 完成: ${outDir}/quick.stl\n(${m.faceCount} 三角面)"
                } catch (e: Exception) {
                    hud.text = "推理失败: ${e.message}\n已保留图像，可走桌面管线"
                }
            } else {
                hud.text = "图像已保存 ${shots.size} 张 → ${outDir.absolutePath}\n" +
                    "桌面运行: python pipeline/quick_scan.py <目录> --out model.stl"
                Toast.makeText(this@QuickScanActivity, "已导出，见桌面管线说明", Toast.LENGTH_LONG).show()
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
        bgThread = HandlerThread("qcam").also { it.start() }
        bg = Handler(bgThread!!.looper)
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = open()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        if (textureView.isAvailable) open()
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.first {
            cm.getCameraCharacteristics(it)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
        reader = ImageReader.newInstance(1280, 960, android.graphics.ImageFormat.JPEG, 4)
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                camera = cam
                val surface = Surface(textureView.surfaceTexture)
                cam.createCaptureSession(listOf(surface, reader!!.surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_AF_MODE,
                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }
                            s.setRepeatingRequest(req.build(), null, bg)
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) {}
                    }, bg)
            }
            override fun onDisconnected(cam: CameraDevice) = cam.close()
            override fun onError(cam: CameraDevice, e: Int) = cam.close()
        }, bg)
    }

    override fun onPause() {
        super.onPause()
        session?.close(); session = null
        camera?.close(); camera = null
        bgThread?.quitSafely(); bgThread = null
    }
}
