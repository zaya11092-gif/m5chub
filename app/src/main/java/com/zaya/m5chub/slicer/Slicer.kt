package com.zaya.m5chub.slicer

import android.content.Context
import java.io.File

/**
 * Runs the bundled CuraEngine (legacy 15.04) binary against an STL to produce
 * M5C gcode. The engine is packaged as libcuraengine.so so Android ships it in
 * jniLibs (exec from data dirs is blocked on Android >=10; nativeLibraryDir
 * binaries are allowed).
 */
object Slicer {

    data class Result(val gcode: File?, val error: String?)

    /** Print quality profiles: layer height + matching speed overrides. */
    data class Quality(
        val name: String,
        val layerHeightMm: Double,
        val printSpeed: Int,
        val outerSpeed: Int,
        val infillSpeed: Int,
        val skinSpeed: Int,
    ) {
        companion object {
            val PRECISION = Quality("Precision", 0.12, 45, 30, 50, 30)
            val NORMAL = Quality("Normal", 0.2, 80, 50, 80, 50)
            val FAST = Quality("Fast", 0.28, 150, 80, 150, 80)
            val ALL = listOf(PRECISION, NORMAL, FAST)
        }
    }

    /** Simple material presets applied on top of the bundled m5c.cfg profile. */
    data class Preset(
        val name: String,
        val nozzleTemp: Int,
        val bedTemp: Int,
    ) {
        companion object {
            val PLA = Preset("PLA", 205, 60)
            val PETG = Preset("PETG", 235, 70)
            val ABS = Preset("ABS", 250, 95)
            val ALL = listOf(PLA, PETG, ABS)
        }
    }

    private fun startCode(nozzle: Int, bed: Int): String = listOf(
        "G21", "G90", "M82",
        "M140 S$bed", "M104 S$nozzle",
        "G28",
        "M190 S$bed", "M109 S$nozzle",
        "G92 E0", "G1 F2400 E4", "G92 E0",
    ).joinToString("\n")

    private fun endCode(): String = listOf(
        "M107", "M104 S0", "M140 S0",
        "G91", "G1 E-2 F300", "G90",
        "G1 X110 Y220 F9000",
        "M84",
    ).joinToString("\n")

    /**
     * Slice [stl] to [outGcode]. Runs synchronously — call from Dispatchers.IO.
     * @param quality quality profile (layer height + speeds)
     * @param infillPercent 5..100
     * @param support add auto support material
     * @param prePositioned the STL was already transformed (rotated/scaled/moved)
     *   by the prepare screen: honor its coordinates (no auto-centering)
     */
    fun slice(
        context: Context,
        stl: File,
        outGcode: File,
        preset: Preset = Preset.PLA,
        quality: Quality = Quality.NORMAL,
        infillPercent: Int = 15,
        support: Boolean = false,
        prePositioned: Boolean = false,
    ): Result {
        val engine = File(context.applicationInfo.nativeLibraryDir, "libcuraengine.so")
        if (!engine.exists()) return Result(null, "CuraEngine binary missing from APK")

        val cfg = File(context.cacheDir, "m5c_slice.cfg")
        val overrides = mutableMapOf(
            "layerThickness" to ((quality.layerHeightMm.coerceIn(0.08, 0.4)) * 1000).toInt().toString(),
            "initialLayerThickness" to "300",
            "sparseInfillLineDistance" to
                (if (infillPercent >= 100) "0"
                 else (100 * 420 / infillPercent.coerceIn(5, 90)).toString()),
            "supportAngle" to (if (support) "50" else "-1"),
            "printSpeed" to quality.printSpeed.toString(),
            "inset0Speed" to quality.outerSpeed.toString(),
            "insetXSpeed" to quality.printSpeed.toString(),
            "infillSpeed" to quality.infillSpeed.toString(),
            "skinSpeed" to quality.skinSpeed.toString(),
            "startCode" to startCode(preset.nozzleTemp, preset.bedTemp),
            "endCode" to endCode(),
        )
        if (prePositioned) {
            // honor the prepare screen's move: keep coordinates, don't auto-center
            overrides["autoCenter"] = "2"
            overrides["posx"] = "0"
            overrides["posy"] = "0"
            overrides["objectSink"] = "0"
        }
        writeCfg(context, cfg, overrides)

        return try {
            val proc = ProcessBuilder(
                engine.absolutePath,
                "-c", cfg.absolutePath,
                "-o", outGcode.absolutePath,
                stl.absolutePath,
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val code = proc.waitFor()
            if (code == 0 && outGcode.exists() && outGcode.length() > 0) Result(outGcode, null)
            else Result(null, "CuraEngine exit $code\n" + out.takeLast(400))
        } catch (e: Exception) {
            Result(null, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Copy the bundled profile, replacing plain keys and the start/endCode blocks. */
    private fun writeCfg(context: Context, dst: File, overrides: Map<String, String>) {
        val text = context.assets.open("cura/m5c.cfg").bufferedReader().use { it.readText() }
        val sb = StringBuilder()
        var inStart = false
        var inEnd = false
        var replacedStart = false
        var replacedEnd = false
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("startCode")) { inStart = true; i++; continue }
            if (trimmed.startsWith("endCode")) { inEnd = true; i++; continue }
            if (inStart || inEnd) {
                if (trimmed == "\"\"\"") {
                    if (inStart) {
                        sb.append("startCode = \"\"\"\n${overrides["startCode"]}\n\"\"\"\n")
                        replacedStart = true; inStart = false
                    } else {
                        sb.append("endCode = \"\"\"\n${overrides["endCode"]}\n\"\"\"\n")
                        replacedEnd = true; inEnd = false
                    }
                }
                i++; continue
            }
            val eq = trimmed.indexOf('=')
            var out = lines[i]
            if (eq > 0) {
                val key = trimmed.substring(0, eq).trim()
                if (overrides.containsKey(key)) out = "$key = ${overrides[key]}"
            }
            sb.append(out).append('\n')
            i++
        }
        if (!replacedStart) sb.append("startCode = \"\"\"\n${overrides["startCode"]}\n\"\"\"\n")
        if (!replacedEnd) sb.append("endCode = \"\"\"\n${overrides["endCode"]}\n\"\"\"\n")
        dst.writeText(sb.toString())
    }
}
