package com.zaya.m5chub.slicer

import android.content.Context
import android.opengl.GLES10
import android.opengl.GLSurfaceView
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Touchable 3D view of an STL on the printer bed: orbit/pinch camera, plus
 * Move / Rotate / Scale / pick-face object modes feeding the slicer transform.
 * Fixed-function GLES1 — no extra dependencies.
 */
class PrepareView(
    context: Context,
    val mesh: StlMesh,
    private val bedSize: Float = 220f,
) : GLSurfaceView(context) {

    enum class Mode { ORBIT, MOVE, ROTATE, SCALE }

    var mode = Mode.ORBIT
    var pickFaceMode = false
    var onPickFace: ((FloatArray) -> Unit)? = null   // tapped face normal (world space)
    var onObjectChanged: (() -> Unit)? = null        // move/rotate/scale changed

    val renderer = Renderer()

    init {
        setEGLContextClientVersion(1)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    /** Current object transform as row-major 4x4 (rotation+scale+translation). */
    fun objectMatrix(): FloatArray = renderer.objectMatrix()

    fun resetObject() = renderer.resetObject()

    fun layFlat(normal: FloatArray) = renderer.layFlat(normal)

    fun spinZ(deg: Float) = renderer.applyWorldRotation(StlMesh.rotationZ(deg))

    // ---------------- input ----------------

    private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (pickFaceMode) {
                queueEvent {
                    val n = renderer.pickFace(e.x, e.y)
                    if (n != null) post { onPickFace?.invoke(n) }
                }
                return true
            }
            return false
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            when (mode) {
                Mode.ORBIT -> renderer.orbit(dx, dy)
                Mode.MOVE -> queueEvent { renderer.moveByScreen(dx, dy) }
                Mode.ROTATE -> renderer.applyWorldRotation(
                    StlMesh.multiply(StlMesh.rotationZ(-dx * 0.5f), StlMesh.rotationX(dy * 0.5f)))
                Mode.SCALE -> {}
            }
            post { onObjectChanged?.invoke() }
            return true
        }
    })

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (mode == Mode.SCALE) {
                renderer.setObjectScale(renderer.objectScale * detector.scaleFactor)
            } else {
                renderer.zoom(detector.scaleFactor)
            }
            post { onObjectChanged?.invoke() }
            return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        if (!pinch.isInProgress) gesture.onTouchEvent(e)
        return true
    }

    // ---------------- renderer ----------------

    inner class Renderer : GLSurfaceView.Renderer {

        // camera
        @Volatile private var camAz = 45f
        @Volatile private var camEl = 32f
        @Volatile private var camDist = 380f

        // object transform
        private val lock = Any()
        private var rotM: FloatArray = StlMesh.identity()
        var objectScale: Float = 1f; private set
        private var moveX = 0f
        private var moveY = 0f

        // object bbox center (rotate/scale pivot)
        private val cx = (mesh.maxX + mesh.minX) / 2f
        private val cy = (mesh.maxY + mesh.minY) / 2f
        private val cz = (mesh.maxZ + mesh.minZ) / 2f

        private lateinit var meshBuf: ByteBuffer
        private lateinit var gridBuf: FloatBuffer

        private val proj = FloatArray(16)
        private val viewM = FloatArray(16)   // camera-only view matrix (for unprojection)
        private val viewport = IntArray(4)

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES10.glEnable(GLES10.GL_DEPTH_TEST)
            GLES10.glEnable(GLES10.GL_LIGHTING)
            GLES10.glEnable(GLES10.GL_LIGHT0)
            GLES10.glEnable(GLES10.GL_NORMALIZE)
            // STL winding isn't guaranteed — don't cull faces
            GLES10.glDisable(GLES10.GL_CULL_FACE)

            GLES10.glLightfv(GLES10.GL_LIGHT0, GLES10.GL_POSITION,
                floatArrayOf(0.4f, 0.3f, 1f, 0f), 0)
            GLES10.glLightfv(GLES10.GL_LIGHT0, GLES10.GL_DIFFUSE,
                floatArrayOf(0.85f, 0.85f, 0.85f, 1f), 0)
            GLES10.glLightfv(GLES10.GL_LIGHT0, GLES10.GL_AMBIENT,
                floatArrayOf(0.25f, 0.25f, 0.25f, 1f), 0)
            GLES10.glLightModelfv(GLES10.GL_LIGHT_MODEL_AMBIENT,
                floatArrayOf(0.30f, 0.30f, 0.32f, 1f), 0)

            GLES10.glMaterialfv(GLES10.GL_FRONT_AND_BACK, GLES10.GL_AMBIENT_AND_DIFFUSE,
                floatArrayOf(0.95f, 0.55f, 0.20f, 1f), 0)
            GLES10.glMaterialfv(GLES10.GL_FRONT_AND_BACK, GLES10.GL_SPECULAR,
                floatArrayOf(0.1f, 0.1f, 0.1f, 1f), 0)

            GLES10.glClearColor(0.08f, 0.08f, 0.10f, 1f)

            // mesh: interleaved [normal(3) + vertex(3)] per corner, 18 floats per tri
            val n = mesh.triangleCount
            val bb = ByteBuffer.allocateDirect(n * 18 * 4).order(ByteOrder.nativeOrder())
            for (t in 0 until n) {
                val normal = mesh.faceNormal(t) ?: floatArrayOf(0f, 0f, 1f)
                for (v in 0 until 3) {
                    for (k in 0 until 3) bb.putFloat(normal[k])
                    bb.putFloat(mesh.tris[t * 9 + v * 3])
                    bb.putFloat(mesh.tris[t * 9 + v * 3 + 1])
                    bb.putFloat(mesh.tris[t * 9 + v * 3 + 2])
                }
            }
            bb.position(0)
            meshBuf = bb

            // bed grid: 10mm cells on z=0
            val half = bedSize / 2f
            val lines = ArrayList<Float>()
            var d = -half
            while (d <= half + 0.01f) {
                lines.add(d); lines.add(-half); lines.add(0f)
                lines.add(d); lines.add(half); lines.add(0f)
                lines.add(-half); lines.add(d); lines.add(0f)
                lines.add(half); lines.add(d); lines.add(0f)
                d += 10f
            }
            gridBuf = floatBuffer(lines.toFloatArray())
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES10.glViewport(0, 0, width, height)
            viewport[0] = 0; viewport[1] = 0; viewport[2] = width; viewport[3] = height
            GLES10.glMatrixMode(GLES10.GL_PROJECTION)
            GLES10.glLoadIdentity()
            synchronized(proj) {
                perspective(proj, 45f, width.toFloat() / max(1, height).toFloat(), 1f, 3000f)
                GLES10.glLoadMatrixf(transposed(proj), 0)  // GL wants column-major
            }
            GLES10.glMatrixMode(GLES10.GL_MODELVIEW)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES10.glClear(GLES10.GL_COLOR_BUFFER_BIT or GLES10.GL_DEPTH_BUFFER_BIT)
            GLES10.glMatrixMode(GLES10.GL_MODELVIEW)
            GLES10.glLoadIdentity()

            val az = Math.toRadians(camAz.toDouble()).toFloat()
            val el = Math.toRadians(camEl.toDouble()).toFloat()
            val ex = camDist * cos(el) * cos(az)
            val ey = camDist * cos(el) * sin(az)
            val ez = camDist * sin(el)
            synchronized(viewM) {
                lookAt(viewM, ex, ey, ez, 0f, 0f, 25f, 0f, 0f, 1f)
                GLES10.glLoadMatrixf(transposed(viewM), 0)
            }

            // ---- bed ----
            val half = bedSize / 2f
            GLES10.glDisable(GLES10.GL_LIGHTING)
            GLES10.glEnableClientState(GLES10.GL_VERTEX_ARRAY)
            // fill
            GLES10.glColor4f(0.16f, 0.17f, 0.22f, 1f)
            GLES10.glVertexPointer(3, GLES10.GL_FLOAT, 0,
                floatBuffer(floatArrayOf(-half, -half, 0f, half, -half, 0f, half, half, 0f,
                    -half, -half, 0f, half, half, 0f, -half, half, 0f)))
            GLES10.glDrawArrays(GLES10.GL_TRIANGLES, 0, 6)
            // grid
            GLES10.glColor4f(0.30f, 0.32f, 0.38f, 1f)
            GLES10.glLineWidth(1f)
            GLES10.glVertexPointer(3, GLES10.GL_FLOAT, 0, gridBuf)
            GLES10.glDrawArrays(GLES10.GL_LINES, 0, gridBuf.capacity() / 3)
            // border
            GLES10.glColor4f(0.9f, 0.55f, 0.15f, 1f)
            GLES10.glLineWidth(2f)
            GLES10.glVertexPointer(3, GLES10.GL_FLOAT, 0, floatBuffer(floatArrayOf(
                -half, -half, 0f, half, -half, 0f,
                half, -half, 0f, half, half, 0f,
                half, half, 0f, -half, half, 0f,
                -half, half, 0f, -half, -half, 0f)))
            GLES10.glDrawArrays(GLES10.GL_LINES, 0, 8)

            // ---- mesh ----
            val m = synchronized(lock) { modelMatrix() }
            GLES10.glEnable(GLES10.GL_LIGHTING)
            GLES10.glLoadMatrixf(transposed(m), 0)
            meshBuf.position(0)
            GLES10.glEnableClientState(GLES10.GL_NORMAL_ARRAY)
            GLES10.glNormalPointer(GLES10.GL_FLOAT, 24, meshBuf)
            GLES10.glEnableClientState(GLES10.GL_VERTEX_ARRAY)
            meshBuf.position(12) // vertices start after the 3-float normal
            GLES10.glVertexPointer(3, GLES10.GL_FLOAT, 24, meshBuf)
            GLES10.glDrawArrays(GLES10.GL_TRIANGLES, 0, mesh.triangleCount * 3)
            GLES10.glDisableClientState(GLES10.GL_NORMAL_ARRAY)
            GLES10.glDisableClientState(GLES10.GL_VERTEX_ARRAY)
        }

        // ---- camera ----
        fun orbit(dx: Float, dy: Float) {
            camAz -= dx * 0.35f
            camEl = (camEl + dy * 0.35f).coerceIn(5f, 88f)
        }

        fun zoom(factor: Float) {
            camDist = (camDist / factor).coerceIn(120f, 1200f)
        }

        // ---- object transform ----
        fun objectMatrix(): FloatArray = synchronized(lock) { modelMatrix() }

        fun resetObject() = synchronized(lock) {
            rotM = StlMesh.identity(); objectScale = 1f; moveX = 0f; moveY = 0f
        }

        fun setObjectScale(s: Float) = synchronized(lock) {
            objectScale = s.coerceIn(0.25f, 4f)
        }

        fun applyWorldRotation(r: FloatArray) = synchronized(lock) {
            rotM = StlMesh.multiply(r, rotM)
        }

        fun layFlat(normal: FloatArray) = synchronized(lock) {
            val align = StlMesh.rotationAlign(normal, floatArrayOf(0f, 0f, -1f))
            rotM = StlMesh.multiply(align, rotM)
        }

        fun moveByScreen(dxPx: Float, dyPx: Float) {
            // drag delta mapped onto the z=0 bed plane
            val w = viewport[2].toFloat(); val h = viewport[3].toFloat()
            val ray0 = screenRay(w / 2f, h / 2f) ?: return
            val ray1 = screenRay(w / 2f + dxPx, h / 2f + dyPx) ?: return
            val p0 = intersectZ(ray0.first, ray0.second) ?: return
            val p1 = intersectZ(ray1.first, ray1.second) ?: return
            synchronized(lock) {
                moveX = (moveX + (p1[0] - p0[0])).coerceIn(-bedSize / 2f, bedSize / 2f)
                moveY = (moveY + (p1[1] - p0[1])).coerceIn(-bedSize / 2f, bedSize / 2f)
            }
        }

        /** Current object world position (bed mm) for UI display. */
        fun objectPos(): Pair<Float, Float> = synchronized(lock) { moveX to moveY }

        /** Row-major 4x4 model matrix: T(center+move+dropZ) * R * S * T(-center). */
        private fun modelMatrix(): FloatArray {
            val pre = StlMesh.translation(-cx, -cy, -cz)
            val body = StlMesh.multiply(rotM, StlMesh.multiply(StlMesh.scale(objectScale), pre))
            // transformed bbox minZ so the object sits on the bed
            var minZ = Float.MAX_VALUE
            for (cxr in intArrayOf(0, 1)) for (cyr in intArrayOf(0, 1)) for (czr in intArrayOf(0, 1)) {
                val x = if (cxr == 1) mesh.maxX else mesh.minX
                val y = if (cyr == 1) mesh.maxY else mesh.minY
                val z = if (czr == 1) mesh.maxZ else mesh.minZ
                val tx = x - cx; val ty = y - cy; val tz = z - cz
                val wz = body[2] * tx + body[6] * ty + body[10] * tz
                if (wz < minZ) minZ = wz
            }
            val post = StlMesh.translation(cx + moveX, cy + moveY, -minZ)
            return StlMesh.multiply(post, body)
        }

        // ---- picking ----

        /** Face normal (world space) of the mesh triangle under a screen tap. */
        fun pickFace(viewX: Float, viewY: Float): FloatArray? {
            val ray = screenRay(viewX, viewY) ?: return null
            val (o, f) = ray
            val dir = normalize(floatArrayOf(f[0] - o[0], f[1] - o[1], f[2] - o[2]))
            val m = synchronized(lock) { modelMatrix() }
            var bestT = Float.MAX_VALUE
            var bestN: FloatArray? = null
            val w = FloatArray(9)
            for (t in 0 until mesh.triangleCount) {
                for (k in 0 until 3) {
                    val x = mesh.tris[t * 9 + k * 3]
                    val y = mesh.tris[t * 9 + k * 3 + 1]
                    val z = mesh.tris[t * 9 + k * 3 + 2]
                    w[k * 3]     = m[0] * x + m[4] * y + m[8]  * z + m[12]
                    w[k * 3 + 1] = m[1] * x + m[5] * y + m[9]  * z + m[13]
                    w[k * 3 + 2] = m[2] * x + m[6] * y + m[10] * z + m[14]
                }
                val tHit = rayTri(o, dir, w)
                if (tHit != null && tHit < bestT) {
                    bestT = tHit
                    val n = mesh.faceNormal(t) ?: continue
                    // world normal: rotation part of m, normalized
                    bestN = normalize(floatArrayOf(
                        m[0] * n[0] + m[4] * n[1] + m[8]  * n[2],
                        m[1] * n[0] + m[5] * n[1] + m[9]  * n[2],
                        m[2] * n[0] + m[6] * n[1] + m[10] * n[2]))
                }
            }
            return bestN
        }

        // ---- helpers ----

        /** Near and far world-space points under a screen coordinate. */
        private fun screenRay(x: Float, y: Float): Pair<FloatArray, FloatArray>? {
            // inverse(viewProj) via android.opengl.Matrix (column-major)
            val vp = FloatArray(16)
            android.opengl.Matrix.multiplyMM(vp, 0, proj, 0, viewM, 0)
            val inv = FloatArray(16)
            if (!android.opengl.Matrix.invertM(inv, 0, vp, 0)) return null
            fun unproject(winZ: Float): FloatArray? {
                val clip = floatArrayOf(
                    2f * x / viewport[2] - 1f,
                    2f * (viewport[3] - y) / viewport[3] - 1f,
                    2f * winZ - 1f, 1f)
                val out = FloatArray(4)
                android.opengl.Matrix.multiplyMV(out, 0, inv, 0, clip, 0)
                if (out[3] == 0f) return null
                return floatArrayOf(out[0] / out[3], out[1] / out[3], out[2] / out[3])
            }
            val n = unproject(0f) ?: return null
            val f = unproject(1f) ?: return null
            return n to f
        }

        private fun intersectZ(near: FloatArray, far: FloatArray, z: Float = 0f): FloatArray? {
            val dz = far[2] - near[2]
            if (kotlin.math.abs(dz) < 1e-9f) return null
            val t = (z - near[2]) / dz
            return floatArrayOf(near[0] + (far[0] - near[0]) * t,
                near[1] + (far[1] - near[1]) * t, z)
        }

        private fun rayTri(o: FloatArray, d: FloatArray, v: FloatArray): Float? {
            val e1 = floatArrayOf(v[3] - v[0], v[4] - v[1], v[5] - v[2])
            val e2 = floatArrayOf(v[6] - v[0], v[7] - v[1], v[8] - v[2])
            val p = cross(d, e2)
            val det = dot(e1, p)
            if (kotlin.math.abs(det) < 1e-9f) return null
            val inv = 1f / det
            val t0 = floatArrayOf(o[0] - v[0], o[1] - v[1], o[2] - v[2])
            val u = dot(t0, p) * inv
            if (u < 0f || u > 1f) return null
            val q = cross(t0, e1)
            val vv = dot(d, q) * inv
            if (vv < 0f || u + vv > 1f) return null
            val t = dot(e2, q) * inv
            return if (t > 0f) t else null
        }

        private fun floatBuffer(arr: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer().apply { put(arr); position(0) }
    }

    companion object {
        /** Perspective projection matrix, row-major, right-handed (looking down -Z). */
        private fun perspective(out: FloatArray, fovyDeg: Float, aspect: Float, near: Float, far: Float) {
            java.util.Arrays.fill(out, 0f)
            val f = 1f / kotlin.math.tan(Math.toRadians(fovyDeg.toDouble()) / 2).toFloat()
            out[0] = f / aspect
            out[5] = f
            out[10] = (far + near) / (near - far)      // row 2 col 2
            out[11] = 2f * far * near / (near - far)   // row 2 col 3
            out[14] = -1f                              // row 3 col 2: clip.w = -z_eye
        }

        /** Look-at view matrix, row-major. */
        private fun lookAt(out: FloatArray, ex: Float, ey: Float, ez: Float,
                           cx: Float, cy: Float, cz: Float,
                           ux: Float, uy: Float, uz: Float) {
            var zx = ex - cx; var zy = ey - cy; var zz = ez - cz
            val zl = sqrt(zx*zx + zy*zy + zz*zz); zx /= zl; zy /= zl; zz /= zl
            var xx = uy*zz - uz*zy; var xy = uz*zx - ux*zz; var xz = ux*zy - uy*zx
            val xl = sqrt(xx*xx + xy*xy + xz*xz); xx /= xl; xy /= xl; xz /= xl
            val yx = zy*xz - zz*xy; val yy = zz*xx - zx*xz; val yz = zx*xy - zy*xx
            // row-major: camera basis vectors in rows
            out[0]=xx; out[1]=xy; out[2]=xz; out[3]=0f
            out[4]=yx; out[5]=yy; out[6]=yz; out[7]=0f
            out[8]=zx; out[9]=zy; out[10]=zz; out[11]=0f
            out[12]=-(xx*ex + xy*ey + xz*ez)
            out[13]=-(yx*ex + yy*ey + yz*ez)
            out[14]=-(zx*ex + zy*ey + zz*ez)
            out[15]=1f
        }

        /** row-major → column-major (OpenGL memory layout) */
        private fun transposed(m: FloatArray): FloatArray = FloatArray(16).also { o ->
            for (r in 0 until 4) for (c in 0 until 4) o[c * 4 + r] = m[r * 4 + c]
        }

        private fun cross(a: FloatArray, b: FloatArray) = floatArrayOf(
            a[1]*b[2] - a[2]*b[1], a[2]*b[0] - a[0]*b[2], a[0]*b[1] - a[1]*b[0])
        private fun dot(a: FloatArray, b: FloatArray) = a[0]*b[0] + a[1]*b[1] + a[2]*b[2]
        private fun normalize(v: FloatArray): FloatArray {
            val l = sqrt(v[0]*v[0] + v[1]*v[1] + v[2]*v[2])
            return if (l < 1e-9f) floatArrayOf(0f, 0f, 1f) else floatArrayOf(v[0]/l, v[1]/l, v[2]/l)
        }
    }
}
