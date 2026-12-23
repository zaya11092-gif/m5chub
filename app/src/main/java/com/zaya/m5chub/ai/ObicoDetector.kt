package com.zaya.m5chub.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Runs Obico's released failure-detection model (single class: "failure")
 * fully on-device via ONNX Runtime.
 *
 * Inference spec ported from Obico's ml_api/lib/onnx.py:
 *  - input: 1x3xHxW, /255 (simple stretch resize)
 *  - output layouts handled (model exports vary):
 *      A) two outputs: boxes [1,N,4 | 1,N,1,4], confs [1,N | 1,N,C]
 *      B) single YOLO-style output: [1, 4+C, N]
 *    box coords may be normalized (<= ~1.5) or input-pixel scale (auto-detected);
 *    center+size (cx,cy,w,h) is converted to corners when detected.
 *  - post: conf threshold -> per-class NMS -> scale to frame pixels
 */
class ObicoDetector(context: Context, assetName: String = "ai/obico_failure.onnx") {

    data class Detection(val conf: Float, val cls: Int,
                         val left: Int, val top: Int, val right: Int, val bottom: Int)

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: ai.onnxruntime.OrtSession
    val inputW: Int
    val inputH: Int

    private var loggedShapes = false

    init {
        // copy asset to a real file once, then let ORT mmap it (keeps the model out of the Java heap)
        val f = File(context.filesDir, assetName)
        if (!f.exists() || f.length() < 1_000_000) {
            f.parentFile?.mkdirs()
            context.assets.open(assetName).use { input ->
                java.io.FileOutputStream(f).use { output -> input.copyTo(output) }
            }
        }
        session = env.createSession(f.absolutePath, ai.onnxruntime.OrtSession.SessionOptions())
        val shape = session.inputInfo.values.first().info.let { it as ai.onnxruntime.TensorInfo }.shape
        inputH = shape[2].toInt()
        inputW = shape[3].toInt()
        Log.i("ObicoDetector", "model loaded: input ${inputW}x${inputH}, outputs=${session.outputNames}")
    }

    fun close() = session.close()

    // ---- shape-agnostic tensor flattening ----

    private class Flat(val data: FloatArray, val dims: List<Int>)

    /** Recursively flatten any nested float array/scalar into (data, dims). */
    private fun flatten(v: Any?, dims: MutableList<Int> = mutableListOf()): Flat {
        when (v) {
            is FloatArray -> { dims.add(v.size); return Flat(v, dims) }
            is Array<*> -> {
                dims.add(v.size)
                val collected = mutableListOf<Float>()
                collectFloats(v, collected)
                return Flat(collected.toFloatArray(), dims)
            }
            is Float -> return Flat(floatArrayOf(v), dims)
            is Number -> return Flat(floatArrayOf(v.toFloat()), dims)
            else -> throw IllegalStateException("unexpected ONNX value type: ${v?.javaClass}")
        }
    }

    private fun collectFloats(v: Any?, out: MutableList<Float>) {
        when (v) {
            is FloatArray -> out.addAll(v.toList())
            is Float -> out.add(v)
            is Number -> out.add(v.toFloat())
            is Array<*> -> for (e in v) collectFloats(e, out)
            else -> throw IllegalStateException("unexpected ONNX element: ${v?.javaClass}")
        }
    }

    private fun sigmoid(x: Float) = (1f / (1f + exp(-x)))

    /** Run detection; returns failure boxes in bitmap pixel coords. */
    fun detect(bitmap: Bitmap, confThresh: Float = 0.25f, nmsThresh: Float = 0.4f): List<Detection> {
        val input = preprocess(bitmap)
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input),
            longArrayOf(1, 3, inputH.toLong(), inputW.toLong()))
        val outputs = session.run(mapOf(session.inputNames.first() to tensor))
        try {
            val flats = session.outputNames.map { name -> flatten(outputs[name].get().value) }
            if (!loggedShapes) {
                loggedShapes = true
                Log.i("ObicoDetector", "output shapes: ${flats.map { it.dims }} (counts=${flats.map { it.data.size }})")
            }

            // extract (boxes flat [N*4 in x1,y1,x2,y2 or cx,cy,w,h], confs flat [N*C])
            val n: Int
            val numClasses: Int
            lateinit var boxes: FloatArray
            lateinit var confs: FloatArray

            val dimsA = flats.getOrNull(0)?.dims ?: emptyList()
            val dimsB = flats.getOrNull(1)?.dims

            if (flats.size >= 2) {
                // Layout A: boxes then confs
                boxes = flats[0].data
                confs = flats[1].data
                // N from confs length / classes: classes = last dim of confs tensor (or 1)
                numClasses = dimsB?.lastOrNull()?.takeIf { dimsB.size >= 2 && it > 1 && it <= 20 } ?: 1
                n = confs.size / numClasses
            } else {
                // Layout B: single output [1, 4+C, N] (or [1, N, 4+C])
                val f = flats[0]
                val d = f.dims
                if (d.size != 3 || d[1] < 5) {
                    Log.e("ObicoDetector", "unsupported output shape $d — detection skipped")
                    return emptyList()
                }
                val cCount = d[1] - 4
                var rows = d[1]; var cols = d[2]
                var rowMajor = false // data stored [C][N] when last dim is N
                if (d[2] in 5..20 && d[1] > 100) { rows = d[2]; cols = d[1]; rowMajor = true } // [1,N,4+C]
                val N = if (rowMajor) cols else rows
                n = N
                numClasses = cCount
                boxes = FloatArray(N * 4)
                confs = FloatArray(N * cCount)
                for (i in 0 until N) {
                    for (k in 0 until 4) {
                        boxes[i * 4 + k] = if (rowMajor) f.data[i * cols + k]
                                           else f.data[(k) * N + i]
                    }
                    for (c in 0 until cCount) {
                        confs[i * cCount + c] = if (rowMajor) f.data[i * cols + 4 + c]
                                                else f.data[(4 + c) * N + i]
                    }
                }
            }
            if (n <= 0) return emptyList()

            // normalize coords if the model emitted input-pixel scale
            var maxCoord = 0f
            for (i in 0 until n * 4) if (boxes[i] > maxCoord) maxCoord = boxes[i]
            val pixelScale = maxCoord > 2.0f
            // detect center+size format: second half smaller than first (w < x) for most boxes
            var centerFmt = 0
            for (i in 0 until min(n, 200)) {
                if (boxes[i * 4] > boxes[i * 4 + 2] && boxes[i * 4 + 1] > boxes[i * 4 + 3]) centerFmt++
            }
            val isCenter = centerFmt > n / 2

            fun coord(v: Float, isX: Boolean): Float {
                var x = v
                if (pixelScale) x /= (if (isX) inputW.toFloat() else inputH.toFloat())
                return x
            }

            // gather candidates
            data class Cand(val box: FloatArray, val conf: Float, val cls: Int)
            val candidates = mutableListOf<Cand>()
            for (i in 0 until n) {
                var bestCls = 0
                var bestConf = -1f
                for (c in 0 until numClasses) {
                    var v = confs[i * numClasses + c]
                    if (v > 1.0f || v < 0.0f) v = sigmoid(v) // raw logits
                    if (v > bestConf) { bestConf = v; bestCls = c }
                }
                if (bestConf > confThresh) {
                    val x1: Float; val y1: Float; val x2: Float; val y2: Float
                    if (isCenter) {
                        val cx = coord(boxes[i * 4], true); val cy = coord(boxes[i * 4 + 1], false)
                        val w2 = coord(boxes[i * 4 + 2], true) / 2f; val h2 = coord(boxes[i * 4 + 3], false) / 2f
                        x1 = cx - w2; y1 = cy - h2; x2 = cx + w2; y2 = cy + h2
                    } else {
                        x1 = coord(boxes[i * 4], true); y1 = coord(boxes[i * 4 + 1], false)
                        x2 = coord(boxes[i * 4 + 2], true); y2 = coord(boxes[i * 4 + 3], false)
                    }
                    candidates.add(Cand(floatArrayOf(x1, y1, x2, y2), bestConf, bestCls))
                }
            }
            if (candidates.isNotEmpty()) {
                Log.i("ObicoDetector",
                    "hits=${candidates.size} best=${"%.2f".format(candidates.maxOf { it.conf })}")
            }

            // NMS per class
            val byClass = candidates.groupBy { it.cls }
            val keptAll = mutableListOf<Cand>()
            for ((_, cands) in byClass) {
                val sorted = cands.sortedByDescending { it.conf }
                val kept = mutableListOf<Cand>()
                for (cand in sorted) {
                    var ok = true
                    for (k in kept) if (iou(cand.box, k.box) > nmsThresh) { ok = false; break }
                    if (ok) kept.add(cand)
                }
                keptAll.addAll(kept)
            }

            val w = bitmap.width.toFloat()
            val h = bitmap.height.toFloat()
            return keptAll.map { c ->
                Detection(
                    c.conf,
                    c.cls,
                    (c.box[0] * w).toInt().coerceIn(0, bitmap.width - 1),
                    (c.box[1] * h).toInt().coerceIn(0, bitmap.height - 1),
                    (c.box[2] * w).toInt().coerceIn(0, bitmap.width - 1),
                    (c.box[3] * h).toInt().coerceIn(0, bitmap.height - 1))
            }
        } finally {
            outputs.close()
        }
    }

    /** Bitmap -> FloatArray [1,3,H,W] RGB /255 (stretch resize). */
    private fun preprocess(bitmap: Bitmap): FloatArray {
        val scaled = Bitmap.createScaledBitmap(bitmap, inputW, inputH, true)
        val px = IntArray(inputW * inputH)
        scaled.getPixels(px, 0, inputW, 0, 0, inputW, inputH)
        val out = FloatArray(3 * inputW * inputH)
        val area = inputW * inputH
        for (i in px.indices) {
            val r = (px[i] shr 16 and 0xFF) / 255f
            val g = (px[i] shr 8 and 0xFF) / 255f
            val b = (px[i] and 0xFF) / 255f
            out[i] = r
            out[i + area] = g
            out[i + 2 * area] = b
        }
        if (scaled !== bitmap) scaled.recycle()
        return out
    }

    private fun iou(a: FloatArray, b: FloatArray): Float {
        val x1 = max(a[0], b[0]); val y1 = max(a[1], b[1])
        val x2 = min(a[2], b[2]); val y2 = min(a[3], b[3])
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        val areaA = (a[2] - a[0]) * (a[3] - a[1])
        val areaB = (b[2] - b[0]) * (b[3] - b[1])
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }
}
