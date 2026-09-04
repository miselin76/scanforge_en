package com.scanforge.app.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 精扫采集：绕物体拍摄一圈。
 *
 * 数据策略（与桌面管线对齐）：
 *  - App 端不算位姿（位姿由桌面 VGGT/可插拔模块负责）
 *  - App 记录：图像帧 + 每帧时间戳 + 相机内参 + IMU 流 + 球面覆盖引导
 *  - 自动拍帧：设备稳定 且 进入未覆盖的球面格 时自动保存一帧
 *  - 结束导出 scan-package 目录：images/ + capture.json（内参/时间戳）+ imu.json
 *
 * 使用方式：对准物体点"开始"→ 绕物体上下左右缓慢移动 → 覆盖率到 85% 自动提示完成。
 */
class ProCaptureActivity : AppCompatActivity() {

    private lateinit var textureView: TextureView
    private lateinit var hud: TextView
    private lateinit var captureDir: File

    private val guide = SphereCoverageGuide()
    // by lazy：Activity 构造阶段（字段初始化）不能触碰任何 Context API
    // （getSystemService/getApplicationContext 均未就绪，直接崩）。
    // 首次访问发生在 startCapture()（onCreate 之后），安全。
    private val imu by lazy { ImuRecorder(this) }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    // 相机内参（像素单位，按输出分辨率换算）
    private var fx = 0f; private var fy = 0f
    private var cx = 0f; private var cy = 0f
    private var imgW = 0; private var imgH = 0

    private var frameIdx = 0
    private val frameMeta = JSONArray()
    private var lastCaptureNs = 0L
    private var recording = false
    @Volatile private var manualPending = false
    private var manualBtn: Button? = null
    private var mainBtn: Button? = null

    // 预览 buffer 尺寸（openCamera 时更新；transform 用）
    private var previewBufferW = 1280
    private var previewBufferH = 960
    private var sensorOrientation = 90

    companion object {
        private const val TAG = "ProCapture"
        private const val MIN_FRAME_INTERVAL_NS = 250_000_000L // 自动拍帧最小间隔 250ms
        private const val MAX_LONG_EDGE = 1280
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        textureView = TextureView(this)
        root.addView(textureView)
        hud = TextView(this).apply {
            text = "对准物体中心，点击「开始」"
            textSize = 16f
            setPadding(24, 48, 24, 24)
        }
        root.addView(hud)
        val btn = Button(this).apply {
            text = "开始"
            setOnClickListener { if (recording) finishCapture() else startCapture() }
        }
        mainBtn = btn
        root.addView(btn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = 160 })
        // 手动拍帧（保底：自动引导失效时手动采集）
        manualBtn = Button(this).apply {
            text = "📸 手动拍"
            visibility = android.view.View.GONE
            setOnClickListener { manualPending = true }
        }
        root.addView(manualBtn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = 60 })
        setContentView(root)

        captureDir = File(getExternalFilesDir(null), "scan_${System.currentTimeMillis()}")
        File(captureDir, "images").mkdirs()

        if (checkSelfPermission(android.Manifest.permission.CAMERA)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), 1)
        }
    }

    private fun startCapture() {
        recording = true
        imu.start()
        manualBtn?.visibility = android.view.View.VISIBLE
        mainBtn?.text = "结束"
        hud.text = "① 保持手机稳定 1 秒（稳定才自动拍）\n" +
            "② 缓慢绕物体移动，每换一个新角度自动拍一张\n" +
            "③ 自动没反应时点「📸 手动拍」\n" +
            "覆盖率 0% | 已拍 0 帧"
        Toast.makeText(this, "采集开始：缓慢绕物体一圈，可随时手动拍", Toast.LENGTH_LONG).show()
    }

    private fun finishCapture() {
        recording = false
        imu.stop()
        imu.exportTo(File(captureDir, "imu.json"))

        val meta = JSONObject().apply {
            put("format", "scanforge-capture-v1")
            put("frames", frameMeta)
            put("intrinsics", JSONObject().apply {
                put("w", imgW); put("h", imgH)
                put("fx", fx); put("fy", fy); put("cx", cx); put("cy", cy)
            })
            put("note", "位姿由桌面管线 pose provider 填充（VGGT/MASt3R/自研）")
        }
        File(captureDir, "capture.json").writeText(meta.toString())
        val msg = "已保存 $frameIdx 帧 → ${captureDir.absolutePath}\n" +
            "传到电脑跑: python pipeline/pro_scan.py <该目录>"
        hud.text = msg
        Toast.makeText(this, "完成：$frameIdx 帧", Toast.LENGTH_LONG).show()
        cameraDevice?.close()
    }

    // ---------------- Camera2 ----------------

    override fun onResume() {
        super.onResume()
        bgThread = HandlerThread("cam").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                PreviewTransform.apply(textureView, previewBufferW, previewBufferH, 0f)
                openCamera()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                PreviewTransform.apply(textureView, previewBufferW, previewBufferH, 0f)
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                // 每帧 UI 刷新：引导 HUD（含传感器诊断）
                if (recording) {
                    hud.post {
                        val sensorOk = guide.rotationSampleCount > 10
                        hud.text =
                            "覆盖率 ${("%.0f".format(guide.coverage * 100))}% | 已拍 $frameIdx 帧 | " +
                            (if (guide.stable) "●稳定" else "○移动中") + "\n" +
                            "朝向传感器: " + (if (sensorOk) "✅(${guide.rotationSampleCount})" else "❌无数据，请用手动拍") +
            " | sensorOrientation=$sensorOrientation\n" +
                            (if (guide.done) "✅ 覆盖达标，可点「结束」" else "继续绕物体移动，或点「📸 手动拍」")
                    }
                    // 拍帧决策（预览帧回调，UI 线程）：手动请求或（稳定+新覆盖格锁存）
                    val nowNs = System.nanoTime()
                    val want = manualPending || (guide.stable && guide.enteredNewCell)
                    if (want && nowNs - lastCaptureNs >= MIN_FRAME_INTERVAL_NS) {
                        val bmp = textureView.bitmap
                        if (bmp != null) {
                            manualPending = false
                            lastCaptureNs = nowNs
                            Thread { saveBitmap(bmp, nowNs) }.start()
                        } else {
                            manualPending = false
                            hud.text = "⚠️ 预览帧抓取失败（无头模拟器常见）\n已拍 $frameIdx 帧，可点「结束」"
                        }
                    }
                }
            }
        }
        if (textureView.isAvailable) openCamera()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            runOnUiThread { hud.text = "需要相机权限才能扫描" }
            return
        }
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = cm.cameraIdList.first { id ->
            cm.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
        val chars = cm.getCameraCharacteristics(camId)

        // 选 ~1280 长边的输出档；无匹配（如荣耀高像素 sensor 档全>1280）则取最小档兜底
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: run { hud.text = "❌ 相机配置不可用"; return }
        val cls = android.graphics.ImageFormat.JPEG
        val sizes = map.getOutputSizes(cls) ?: emptyArray()
        val size = sizes.sortedBy { it.width * it.height }
            .firstOrNull { it.width.coerceAtLeast(it.height) <= MAX_LONG_EDGE }
            ?: sizes.minByOrNull { it.width * it.height }
            ?: android.util.Size(1280, 960)
        imgW = size.width; imgH = size.height
        previewBufferW = imgW; previewBufferH = imgH
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        PreviewTransform.apply(textureView, previewBufferW, previewBufferH, 0f)

        // 内参：物理焦距 + 传感器宽度 -> 像素焦距（特性缺失时用约 55° FOV 兜底）
        val focalMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull() ?: 4.3f
        val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sensorW = physSize?.width ?: (focalMm * imgW / (2f * 0.52f * imgH).coerceAtLeast(1f))
        val sensorH = physSize?.height ?: (sensorW * imgH / imgW)
        fx = focalMm / sensorW * imgW
        fy = focalMm / sensorH * imgH
        cx = imgW / 2f; cy = imgH / 2f


        cm.openCamera(camId, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                cameraDevice = cam
                startPreview(cam)
            }
            override fun onDisconnected(cam: CameraDevice) { cam.close() }
            override fun onError(cam: CameraDevice, e: Int) {
                Log.e(TAG, "camera error $e"); cam.close()
            }
        }, bgHandler)
    }

    private fun startPreview(cam: CameraDevice) {
        val surface = Surface(textureView.surfaceTexture)
        cam.createCaptureSession(
            listOf(surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    captureSession = s
                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    s.setRepeatingRequest(req.build(), null, bgHandler)
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    Log.e(TAG, "configure failed")
                }
            }, bgHandler)
    }

    /** 保存预览抓图（所见即所得，无需旋转处理） */
    private fun saveBitmap(bmp: android.graphics.Bitmap, tsNs: Long) {
        val name = "frame_%05d.jpg".format(frameIdx)
        FileOutputStream(File(captureDir, "images/$name")).use {
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it)
        }
        bmp.recycle()
        frameMeta.put(JSONObject().apply {
            put("file", name)
            put("timestamp_ns", tsNs) // 与 imu.json 同源时钟，供桌面位姿精化
        })
        frameIdx++
        lastCaptureNs = tsNs
        runOnUiThread {
            Toast.makeText(this, "📸 已拍 $frameIdx", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------- IMU -> 引导 ----------------

    private val sensorListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            when (e.sensor.type) {
                android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR -> guide.onRotationVector(e)
                android.hardware.Sensor.TYPE_GYROSCOPE -> guide.onGyro(e)
                android.hardware.Sensor.TYPE_LINEAR_ACCELERATION -> guide.onAccel(e)
            }
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }

    override fun onStart() {
        super.onStart()
        val sm = getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
        listOf(
            android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR,
            android.hardware.Sensor.TYPE_GYROSCOPE,
            android.hardware.Sensor.TYPE_LINEAR_ACCELERATION,
        ).forEach { type ->
            sm.getDefaultSensor(type)?.let {
                sm.registerListener(sensorListener, it, 5000)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        (getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager)
            .unregisterListener(sensorListener)
    }

    override fun onPause() {
        super.onPause()
        captureSession?.close(); captureSession = null
        cameraDevice?.close(); cameraDevice = null
        bgThread?.quitSafely(); bgThread = null
    }
}
