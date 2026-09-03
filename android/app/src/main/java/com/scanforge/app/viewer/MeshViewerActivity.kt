package com.scanforge.app.viewer

import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.MotionEvent
import androidx.appcompat.app.AppCompatActivity
import android.widget.TextView
import com.scanforge.app.export.MeshExporter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

/**
 * 极简 STL/OBJ 预览：OpenGL ES 2.0 渲染 + 单指旋转。
 * 从 getExternalFilesDir 下最近一次扫描结果加载。
 */
class MeshViewerActivity : AppCompatActivity() {

    private lateinit var glView: GLSurfaceView
    private var mesh: MeshExporter.Mesh? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mesh = loadLatestMesh()
        if (mesh == null) {
            // 空状态：明确提示而不是黑屏
            val tv = TextView(this).apply {
                text = "暂无可查看的模型 🤷\n\n" +
                    "生成方式：\n" +
                    "· 主页 → 快扫：拍 1~4 张 → 生成模型\n" +
                    "  （需端侧 ONNX 模型，见 README 部署节）\n" +
                    "· 主页 → 精扫：绕拍一圈 → 传 Mac 跑桌面管线\n" +
                    "· 或把 .obj/.stl 拷到 App filesDir\n\n" +
                    "桌面管线：python pipeline/quick_scan.py"
                textSize = 16f
                setPadding(48, 96, 48, 48)
            }
            setContentView(tv)
            return
        }
        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setRenderer(Renderer())
        }
        setContentView(glView)
        title = "顶点 ${mesh!!.vertices.size / 3} / 面 ${mesh!!.faceCount}"
    }

    /** 找最近目录里的 quick.stl（二进制）或 quick.obj 解析 */
    private fun loadLatestMesh(): MeshExporter.Mesh? {
        val base = getExternalFilesDir(null) ?: return null
        val cand = base.listFiles()?.sortedByDescending { it.name } ?: return null
        for (d in cand) {
            File(d, "quick.stl").takeIf { it.exists() }?.let { return parseBinaryStl(it) }
            File(d, "quick.obj").takeIf { it.exists() }?.let { return parseObj(it) }
        }
        return null
    }

    private fun parseBinaryStl(f: File): MeshExporter.Mesh? = try {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        b.position(80)
        val n = b.int
        val verts = FloatArray(n * 9)
        val faces = IntArray(n * 3)
        for (i in 0 until n) {
            b.float; b.float; b.float // normal 跳过
            for (v in 0 until 3) {
                verts[i * 9 + v * 3] = b.float
                verts[i * 9 + v * 3 + 1] = b.float
                verts[i * 9 + v * 3 + 2] = b.float
                faces[i * 3 + v] = i * 3 + v
            }
            b.short
        }
        MeshExporter.Mesh(verts, faces)
    } catch (e: Exception) { null }

    private fun parseObj(f: File): MeshExporter.Mesh? = try {
        val vs = mutableListOf<Float>()
        val fs = mutableListOf<Int>()
        f.readLines().forEach { l ->
            val p = l.trim().split(" ")
            when (p.firstOrNull()) {
                "v" -> { vs.add(p[1].toFloat()); vs.add(p[2].toFloat()); vs.add(p[3].toFloat()) }
                "f" -> p.drop(1).forEach { fs.add(it.split("/")[0].toInt() - 1) }
            }
        }
        // OBJ 顶点色暂不解析；三角化假设 f 为三角形
        val vArr = FloatArray(vs.size) { vs[it] }
        MeshExporter.Mesh(vArr, fs.toIntArray())
    } catch (e: Exception) { null }

    // ---------------- 渲染 ----------------

    private var rotX = -25f
    private var rotY = 0f
    private var lastX = 0f
    private var lastY = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y }
            MotionEvent.ACTION_MOVE -> {
                rotY += (e.x - lastX) * 0.4f
                rotX += (e.y - lastY) * 0.4f
                lastX = e.x; lastY = e.y
            }
        }
        return true
    }

    inner class Renderer : GLSurfaceView.Renderer {
        private var prog = 0
        private var posHandle = 0
        private var mvpHandle = 0
        private var vertexBuf: FloatBuffer? = null
        private var count = 0
        private val mvp = FloatArray(16)
        private val proj = FloatArray(16)
        private val view = FloatArray(16)
        private val model = FloatArray(16)
        private var scale = 1f
        private var cx = 0f; private var cy = 0f; private var cz = 0f

        override fun onSurfaceCreated(gl: GL10?, c: EGLConfig?) {
            GLES20.glClearColor(0.08f, 0.08f, 0.1f, 1f)
            val vs = """
                attribute vec3 aPos; uniform mat4 uMVP;
                void main(){ gl_Position = uMVP * vec4(aPos,1.0); }
            """.trimIndent()
            val fs = """
                precision mediump float;
                void main(){ gl_FragColor = vec4(0.55, 0.75, 0.95, 1.0); }
            """.trimIndent()
            fun sh(type: Int, src: String) = GLES20.glCreateShader(type).also {
                GLES20.glShaderSource(it, src); GLES20.glCompileShader(it)
            }
            prog = GLES20.glCreateProgram().also {
                GLES20.glAttachShader(it, sh(GLES20.GL_VERTEX_SHADER, vs))
                GLES20.glAttachShader(it, sh(GLES20.GL_FRAGMENT_SHADER, fs))
                GLES20.glLinkProgram(it)
            }
            posHandle = GLES20.glGetAttribLocation(prog, "aPos")
            mvpHandle = GLES20.glGetUniformLocation(prog, "uMVP")

            val m = mesh
            if (m != null) {
                // 展开为独立三角形顶点
                val n = m.faceCount
                val arr = FloatArray(n * 9)
                var mm = 0f; var MM = Float.NEGATIVE_INFINITY
                for (i in 0 until n) {
                    for (v in 0 until 3) {
                        val vi = m.faces[i * 3 + v]
                        for (k in 0 until 3) {
                            val x = m.vertices.getOrNull(vi * 3 + k) ?: 0f
                            arr[i * 9 + v * 3 + k] = x
                            mm = minOf(mm, x); MM = maxOf(MM, x)
                        }
                    }
                }
                val span = (MM - mm).takeIf { it > 1e-6f } ?: 1f
                scale = 1.6f / span
                cx = (mm + MM) / 2f
                cy = cx
                cz = cx
                for (i in arr.indices) {
                    arr[i] = arr[i] - floatArrayOf(cx, cy, cz)[i % 3]
                }
                vertexBuf = ByteBuffer.allocateDirect(arr.size * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer().put(arr)
                count = n * 3
            }
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
            GLES20.glUseProgram(prog)
            android.opengl.Matrix.setLookAtM(view, 0, 0f, 0f, 3f, 0f, 0f, 0f, 0f, 1f, 0f)
            android.opengl.Matrix.setIdentityM(model, 0)
            android.opengl.Matrix.translateM(model, 0, 0f, 0f, 0f)
            android.opengl.Matrix.rotateM(model, 0, rotX, 1f, 0f, 0f)
            android.opengl.Matrix.rotateM(model, 0, rotY, 0f, 1f, 0f)
            android.opengl.Matrix.scaleM(model, 0, scale, scale, scale)
            android.opengl.Matrix.multiplyMM(mvp, 0, view, 0, model, 0)
            android.opengl.Matrix.multiplyMM(mvp, 0, proj, 0, mvp, 0)
            GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvp, 0)
            vertexBuf?.let {
                it.position(0)
                GLES20.glEnableVertexAttribArray(posHandle)
                GLES20.glVertexAttribPointer(posHandle, 3, GLES20.GL_FLOAT, false, 12, it)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, count)
            }
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            GLES20.glViewport(0, 0, w, h)
            val r = w.toFloat() / h
            android.opengl.Matrix.frustumM(proj, 0, -r, r, -1f, 1f, 1f, 10f)
        }
    }
}
