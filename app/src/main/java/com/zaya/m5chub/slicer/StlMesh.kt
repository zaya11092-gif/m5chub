package com.zaya.m5chub.slicer

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

/**
 * STL mesh (triangle soup) with simple 4x4 transform utilities.
 * Coordinates in mm, Z up, matching the slicer / bed conventions.
 */
class StlMesh(
    /** 9 floats per triangle: 3x (x,y,z). Normals are recomputed on demand. */
    val tris: FloatArray,
) {
    val triangleCount: Int get() = tris.size / 9

    /** bounding box */
    var minX = Float.MAX_VALUE; private set
    var minY = Float.MAX_VALUE; private set
    var minZ = Float.MAX_VALUE; private set
    var maxX = -Float.MAX_VALUE; private set
    var maxY = -Float.MAX_VALUE; private set
    var maxZ = -Float.MAX_VALUE; private set

    init {
        var i = 0
        while (i < tris.size) {
            var v = 0
            while (v < 9) {
                val x = tris[i + v]; val y = tris[i + v + 1]; val z = tris[i + v + 2]
                if (x < minX) minX = x
                if (y < minY) minY = y
                if (z < minZ) minZ = z
                if (x > maxX) maxX = x
                if (y > maxY) maxY = y
                if (z > maxZ) maxZ = z
                v += 3
            }
            i += 9
        }
    }

    /** Face normal of triangle [i] (unit length, or null if degenerate). */
    fun faceNormal(i: Int): FloatArray? {
        val o = i * 9
        val ax = tris[o + 3] - tris[o];     val ay = tris[o + 4] - tris[o + 1]; val az = tris[o + 5] - tris[o + 2]
        val bx = tris[o + 6] - tris[o];     val by = tris[o + 7] - tris[o + 1]; val bz = tris[o + 8] - tris[o + 2]
        var nx = ay * bz - az * by
        var ny = az * bx - ax * bz
        var nz = ax * by - ay * bx
        val len = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
        if (len < 1e-9f) return null
        nx /= len; ny /= len; nz /= len
        return floatArrayOf(nx, ny, nz)
    }

    /** Area of triangle [i]. */
    fun faceArea(i: Int): Float {
        val o = i * 9
        val ax = tris[o + 3] - tris[o]; val ay = tris[o + 4] - tris[o + 1]; val az = tris[o + 5] - tris[o + 2]
        val bx = tris[o + 6] - tris[o]; val by = tris[o + 7] - tris[o + 1]; val bz = tris[o + 8] - tris[o + 2]
        val cx = ay * bz - az * by; val cy = az * bx - ax * bz; val cz = ax * by - ay * bx
        return 0.5f * kotlin.math.sqrt(cx * cx + cy * cy + cz * cz)
    }

    // ---------- transforms ----------

    /** Apply a 4x4 matrix (row-major, m[12..14] = translation) to a copy. */
    fun transformed(m: FloatArray): StlMesh {
        val out = FloatArray(tris.size)
        var i = 0
        while (i < tris.size) {
            var v = 0
            while (v < 9) {
                val x = tris[i + v]; val y = tris[i + v + 1]; val z = tris[i + v + 2]
                out[i + v]     = m[0] * x + m[4] * y + m[8]  * z + m[12]
                out[i + v + 1] = m[1] * x + m[5] * y + m[9]  * z + m[13]
                out[i + v + 2] = m[2] * x + m[6] * y + m[10] * z + m[14]
                v += 3
            }
            i += 9
        }
        return StlMesh(out)
    }

    /** Write as binary STL. */
    fun writeToStl(file: File) {
        val n = triangleCount
        val buf = ByteBuffer.allocate(84 + n * 50).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(ByteArray(80)) // header
        buf.putInt(n)
        var i = 0
        while (i < tris.size) {
            val normal = faceNormal(i / 9) ?: floatArrayOf(0f, 0f, 0f)
            buf.putFloat(normal[0]); buf.putFloat(normal[1]); buf.putFloat(normal[2])
            var v = 0
            while (v < 9) { buf.putFloat(tris[i + v]); v++ }
            buf.putShort(0)
            i += 9
        }
        file.writeBytes(buf.array())
    }

    companion object {
        /** Parse binary or ASCII STL. */
        fun load(file: File): StlMesh {
            val bytes = file.readBytes()
            if (bytes.size >= 84) {
                val n = ByteBuffer.wrap(bytes, 80, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val expected = 84L + n * 50L
                if (n in 1..5_000_000 && bytes.size >= expected) return parseBinary(bytes, n)
            }
            return parseAscii(String(bytes, Charsets.US_ASCII))
        }

        private fun parseBinary(bytes: ByteArray, n: Int): StlMesh {
            val tris = FloatArray(n * 9)
            val bb = ByteBuffer.wrap(bytes, 84, bytes.size - 84).order(ByteOrder.LITTLE_ENDIAN)
            for (t in 0 until n) {
                bb.position(84 + t * 50 + 12) // skip normal
                for (k in 0 until 9) tris[t * 9 + k] = bb.float
            }
            return StlMesh(tris)
        }

        private fun parseAscii(text: String): StlMesh {
            val verts = ArrayList<Float>(30_000)
            val stack = FloatArray(3)
            var si = 0
            for (raw in text.lines()) {
                val t = raw.trim()
                if (t.startsWith("vertex")) {
                    val parts = t.split(Regex("\\s+"))
                    if (parts.size >= 4) {
                        stack[si++] = parts[1].toFloatOrNull() ?: 0f
                        stack[si++] = parts[2].toFloatOrNull() ?: 0f
                        stack[si++] = parts[3].toFloatOrNull() ?: 0f
                        if (si == 3) { verts.addAll(stack.toList()); si = 0 }
                    }
                }
            }
            val arr = verts.toFloatArray()
            return StlMesh(if (arr.size % 9 == 0) arr else arr.copyOf((arr.size / 9) * 9))
        }

        // ---------- matrix helpers (row-major 4x4, like Android Matrix) ----------

        fun identity(): FloatArray = floatArrayOf(
            1f,0f,0f,0f,  0f,1f,0f,0f,  0f,0f,1f,0f,  0f,0f,0f,1f)

        fun multiply(a: FloatArray, b: FloatArray): FloatArray {
            val out = FloatArray(16)
            for (r in 0 until 4) for (c in 0 until 4) {
                var s = 0f
                for (k in 0 until 4) s += a[r * 4 + k] * b[k * 4 + c]
                out[r * 4 + c] = s
            }
            return out
        }

        fun rotationX(deg: Float): FloatArray {
            val r = Math.toRadians(deg.toDouble()); val c = cos(r).toFloat(); val s = sin(r).toFloat()
            return floatArrayOf(1f,0f,0f,0f, 0f,c,-s,0f, 0f,s,c,0f, 0f,0f,0f,1f)
        }

        fun rotationY(deg: Float): FloatArray {
            val r = Math.toRadians(deg.toDouble()); val c = cos(r).toFloat(); val s = sin(r).toFloat()
            return floatArrayOf(c,0f,s,0f, 0f,1f,0f,0f, -s,0f,c,0f, 0f,0f,0f,1f)
        }

        fun rotationZ(deg: Float): FloatArray {
            val r = Math.toRadians(deg.toDouble()); val c = cos(r).toFloat(); val s = sin(r).toFloat()
            return floatArrayOf(c,-s,0f,0f, s,c,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f)
        }

        fun scale(s: Float): FloatArray = floatArrayOf(
            s,0f,0f,0f, 0f,s,0f,0f, 0f,0f,s,0f, 0f,0f,0f,1f)

        fun translation(tx: Float, ty: Float, tz: Float): FloatArray = floatArrayOf(
            1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, tx,ty,tz,1f)

        /**
         * Rotation that maps unit vector [n] onto [target] (both unit), keeping the
         * rotation minimal — used to lay a face flat onto the bed (target = -Z).
         */
        fun rotationAlign(n: FloatArray, target: FloatArray): FloatArray {
            val a = normalize(n); val b = normalize(target)
            val d = dot(a, b).coerceIn(-1f, 1f)
            if (d > 0.9999f) return identity()
            if (d < -0.9999f) {
                // 180° around any axis perpendicular to a
                val ax = perpendicular(a)
                return axisAngle(ax, Math.PI.toFloat())
            }
            val axis = cross(a, b)
            return axisAngle(normalize(axis), kotlin.math.acos(d))
        }

        fun axisAngle(axis: FloatArray, angleRad: Float): FloatArray {
            val (x, y, z) = Triple(axis[0], axis[1], axis[2])
            val c = cos(angleRad.toDouble()).toFloat(); val s = sin(angleRad.toDouble()).toFloat(); val t = 1f - c
            return floatArrayOf(
                t*x*x + c,   t*x*y - s*z, t*x*z + s*y, 0f,
                t*x*y + s*z, t*y*y + c,   t*y*z - s*x, 0f,
                t*x*z - s*y, t*y*z + s*x, t*z*z + c,   0f,
                0f, 0f, 0f, 1f)
        }

        private fun normalize(v: FloatArray): FloatArray {
            val l = kotlin.math.sqrt(v[0]*v[0] + v[1]*v[1] + v[2]*v[2])
            if (l < 1e-9f) return floatArrayOf(0f, 0f, 1f)
            return floatArrayOf(v[0]/l, v[1]/l, v[2]/l)
        }

        private fun dot(a: FloatArray, b: FloatArray) = a[0]*b[0] + a[1]*b[1] + a[2]*b[2]

        private fun cross(a: FloatArray, b: FloatArray) = floatArrayOf(
            a[1]*b[2] - a[2]*b[1], a[2]*b[0] - a[0]*b[2], a[0]*b[1] - a[1]*b[0])

        private fun perpendicular(v: FloatArray): FloatArray {
            val p = if (kotlin.math.abs(v[0]) < 0.9f) floatArrayOf(1f,0f,0f) else floatArrayOf(0f,1f,0f)
            return normalize(cross(v, p))
        }
    }
}
