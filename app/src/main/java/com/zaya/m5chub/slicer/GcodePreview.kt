package com.zaya.m5chub.slicer

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import java.io.File

/**
 * Minimal top-down G-code path preview: parses extrusion moves and stores them
 * as flat [x1,y1,x2,y2] segments (mm) for drawing on a Canvas. Not a full 3D
 * preview — just enough to see the model shape after slicing.
 */
object GcodePreview {

    data class Result(
        val segments: FloatArray, // x1,y1,x2,y2, ...
        val width: Float,         // mm bounds of extruded area
        val height: Float,
        val layers: Int,
        val minX: Float,          // bounds origin (bed coords)
        val minY: Float,
    )

    /** Parse extrusion moves (absolute + relative modes). Runs on Dispatchers.IO. */
    fun parse(file: File, maxSegments: Int = 120_000): Result? {
        var x = 0f; var y = 0f; var z = 0f; var e = 0f
        var relPos = false
        var relExtrude = false
        var lastZ = Float.NaN
        var layers = 0
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        var count = 0
        val segs = ArrayList<Float>()

        fun num(line: String, i: Int): Float {
            var j = i + 1
            while (j < line.length && (line[j].isDigit() || line[j] == '.' || line[j] == '-')) j++
            return line.substring(i + 1, j).toFloatOrNull() ?: Float.NaN
        }

        file.bufferedReader().useLines { lines ->
            outer@ for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line[0] == ';') continue
                when {
                    line.startsWith("G90") -> { relPos = false; continue }
                    line.startsWith("G91") -> { relPos = true; continue }
                    line.startsWith("M82") -> { relExtrude = false; continue }
                    line.startsWith("M83") -> { relExtrude = true; continue }
                    line.startsWith("G92") -> {
                        // G92 E0 — reset extruder / position without moving
                        val i = line.indexOf('E')
                        if (i >= 0) num(line, i).takeIf { !it.isNaN() }?.let { e = it }
                        continue
                    }
                    !(line.startsWith("G0") || line.startsWith("G1")) -> continue
                }

                var nx = x; var ny = y; var nz = z; var ne = e
                var i = 2
                while (i < line.length) {
                    val c = line[i]
                    if (c == ';') break
                    if (c == ' ') { i++; continue }
                    val v = num(line, i)
                    if (!v.isNaN()) when (c) {
                        'X' -> nx = if (relPos) x + v else v
                        'Y' -> ny = if (relPos) y + v else v
                        'Z' -> nz = if (relPos) z + v else v
                        'E' -> ne = if (relExtrude) e + v else v
                    }
                    i++
                    while (i < line.length && line[i] != ' ') i++
                }

                if (nz != lastZ) { if (!lastZ.isNaN()) layers++; lastZ = nz }

                if (ne > e + 0.0001f && (nx != x || ny != y)) {
                    segs.add(x); segs.add(y); segs.add(nx); segs.add(ny)
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                    if (nx < minX) minX = nx
                    if (ny < minY) minY = ny
                    if (nx > maxX) maxX = nx
                    if (ny > maxY) maxY = ny
                    count++
                    if (count >= maxSegments) break@outer
                }
                x = nx; y = ny; z = nz; e = ne
            }
        }
        if (segs.isEmpty()) return null
        return Result(segs.toFloatArray(),
            (maxX - minX).coerceAtLeast(1f), (maxY - minY).coerceAtLeast(1f), layers, minX, minY)
    }
}

/**
 * Top-down render of extrusion paths. The path is built once per preview
 * (mm coordinates) and drawn as a single drawPath — per-segment drawLine
 * calls on the main thread caused an ANR on large models.
 */
@Composable
fun GcodePreviewCanvas(res: GcodePreview.Result, modifier: Modifier, color: Color = Color(0xFF69F0AE)) {
    val path = remember(res) {
        Path().apply {
            var i = 0
            while (i + 3 < res.segments.size) {
                moveTo(res.segments[i], res.segments[i + 1])
                lineTo(res.segments[i + 2], res.segments[i + 3])
                i += 4
            }
        }
    }
    Canvas(modifier) {
        val s = minOf(size.width / res.width, size.height / res.height) * 0.92f
        val ox = (size.width - res.width * s) / 2f
        val oy = (size.height - res.height * s) / 2f
        // px = ox + (x-minX)*s ; py = (H - oy) - (y-minY)*s  (flip Y: printer up = screen up)
        withTransform({
            translate(ox - res.minX * s, size.height - oy + res.minY * s)
            scale(s, -s, pivot = Offset.Zero)
        }) {
            drawPath(path, color, style = Stroke(width = 1.2f / s))
        }
    }
}
