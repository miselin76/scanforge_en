package com.scanforge.app.export

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * 网格导出：STL（二进制，切片软件直接用）/ OBJ（顶点色）。
 */
object MeshExporter {

    data class Mesh(val vertices: FloatArray, val faces: IntArray) {
        val faceCount: Int get() = faces.size / 3
    }

    /** 二进制 STL（84 字节头 + 每三角 50 字节）。无颜色（3D 打印不需要）。 */
    fun writeStl(mesh: Mesh, out: File) {
        val n = mesh.faceCount
        val buf = ByteBuffer.allocate(84 + n * 50).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("scanforge binary stl".toByteArray(StandardCharsets.US_ASCII))
        buf.position(80)
        buf.putInt(n)
        for (i in 0 until n) {
            val a = idx(mesh.faces, i * 3)
            val b = idx(mesh.faces, i * 3 + 1)
            val c = idx(mesh.faces, i * 3 + 2)
            val normal = normal(mesh, a, b, c)
            buf.putFloat(normal[0]); buf.putFloat(normal[1]); buf.putFloat(normal[2])
            putV(buf, mesh, a); putV(buf, mesh, b); putV(buf, mesh, c)
            buf.putShort(0) // attribute byte count
        }
        out.writeBytes(buf.array())
    }

    /** OBJ：v 行 + f 行（1-based 索引）。 */
    fun writeObj(mesh: Mesh, out: File) {
        val sb = StringBuilder("# scanforge mesh\n")
        for (i in mesh.vertices.indices step 3) {
            sb.append("v ").append(mesh.vertices[i])
                .append(' ').append(mesh.vertices[i + 1])
                .append(' ').append(mesh.vertices[i + 2]).append('\n')
        }
        for (i in mesh.faces.indices step 3) {
            sb.append("f ").append(mesh.faces[i] + 1)
                .append(' ').append(mesh.faces[i + 1] + 1)
                .append(' ').append(mesh.faces[i + 2] + 1).append('\n')
        }
        out.writeText(sb.toString())
    }

    private fun idx(faces: IntArray, i: Int): Int =
        if (i < faces.size) faces[i] else 0

    private fun putV(buf: ByteBuffer, m: Mesh, vi: Int) {
        val base = vi * 3
        buf.putFloat(if (base + 2 < m.vertices.size) m.vertices[base] else 0f)
        buf.putFloat(if (base + 2 < m.vertices.size) m.vertices[base + 1] else 0f)
        buf.putFloat(if (base + 2 < m.vertices.size) m.vertices[base + 2] else 0f)
    }

    private fun normal(m: Mesh, a: Int, b: Int, c: Int): FloatArray {
        val v = { i: Int, k: Int -> if (i * 3 + k < m.vertices.size) m.vertices[i * 3 + k] else 0f }
        val ux = v(b, 0) - v(a, 0); val uy = v(b, 1) - v(a, 1); val uz = v(b, 2) - v(a, 2)
        val wx = v(c, 0) - v(a, 0); val wy = v(c, 1) - v(a, 1); val wz = v(c, 2) - v(a, 2)
        var nx = uy * wz - uz * wy; var ny = uz * wx - ux * wz; var nz = ux * wy - uy * wx
        val len = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
        if (len > 1e-12f) { nx /= len; ny /= len; nz /= len }
        return floatArrayOf(nx, ny, nz)
    }
}
