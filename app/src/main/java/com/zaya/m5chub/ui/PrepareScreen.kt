package com.zaya.m5chub.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.zaya.m5chub.slicer.PrepareView
import com.zaya.m5chub.slicer.Slicer
import com.zaya.m5chub.slicer.StlMesh
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Full-screen 3D prepare screen: touchable model on the M5C bed with
 * move/rotate/scale, lay-flat (auto + tap-a-face), supports, material and
 * quality profile — then slice. Reports the transformed STL back to the caller.
 */
@Composable
fun PrepareScreen(
    stlFile: File,
    onSlice: (transformedStl: File, preset: Slicer.Preset, quality: Slicer.Quality,
              supports: Boolean, infill: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var mesh by remember { mutableStateOf<StlMesh?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var view by remember { mutableStateOf<PrepareView?>(null) }
    var mode by remember { mutableStateOf(PrepareView.Mode.ORBIT) }
    var pickFace by remember { mutableStateOf(false) }
    var pickedNormal by remember { mutableStateOf<FloatArray?>(null) }
    var supports by remember { mutableStateOf(false) }
    var preset by remember { mutableStateOf(Slicer.Preset.PLA) }
    var quality by remember { mutableStateOf(Slicer.Quality.NORMAL) }
    var info by remember { mutableStateOf("") }
    var preparing by remember { mutableStateOf(false) }

    LaunchedEffect(stlFile) {
        withContext(Dispatchers.IO) {
            runCatching { StlMesh.load(stlFile) }
                .onSuccess { mesh = it }
                .onFailure { loadError = it.message ?: "failed to load STL" }
        }
    }

    fun doSlice() {
        val v = view ?: return
        val mm = mesh ?: return
        if (preparing) return
        preparing = true
        info = "baking transform…"
        val out = File(stlFile.parentFile, stlFile.nameWithoutExtension + "_prepared.stl")
        val prepared = runCatching {
            mm.transformed(v.objectMatrix()).writeToStl(out)
            out
        }.onFailure { info = "transform failed: ${it.message}" }.getOrNull()
        preparing = false
        if (prepared != null) onSlice(prepared, preset, quality, supports, 15)
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF101014))) {
        // header
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Prepare", fontSize = 16.sp, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)) {
                Text("Close", fontSize = 12.sp)
            }
        }

        val m = mesh
        if (m == null) {
            Box(Modifier.fillMaxWidth().height(300.dp), contentAlignment = Alignment.Center) {
                if (loadError != null) Text("Load failed: $loadError", color = Color.Gray, fontSize = 13.sp)
                else CircularProgressIndicator()
            }
            return@Column
        }

        // ---- 3D view ----
        AndroidView(
            factory = { ctx ->
                PrepareView(ctx, m).also { created ->
                    view = created
                    created.onPickFace = { n ->
                        pickedNormal = n
                        info = "face picked — tap 'Lay on face'"
                    }
                }
            },
            update = { v ->
                v.mode = mode
                v.pickFaceMode = pickFace
            },
            modifier = Modifier.fillMaxWidth().height(165.dp),
        )
        Text(info.ifEmpty {
            "%.0f×%.0f×%.0f mm".format(m.maxX - m.minX, m.maxY - m.minY, m.maxZ - m.minZ)
        }, fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(horizontal = 10.dp))

        // ---- controls ----
        Column(Modifier.fillMaxSize().padding(horizontal = 10.dp).verticalScroll(rememberScrollState())) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 6.dp).horizontalScroll(rememberScrollState())) {
                PrepareView.Mode.entries.forEach { md ->
                    Button(onClick = { mode = md; pickFace = false },
                        colors = chipColors(mode == md)) { Text(md.name, fontSize = 12.sp) }
                }
                OutlinedButton(onClick = { pickFace = !pickFace; mode = PrepareView.Mode.ORBIT },
                    colors = chipColors(pickFace)) {
                    Text(if (pickFace) "Tap a face…" else "Pick face", fontSize = 12.sp)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 6.dp)) {
                OutlinedButton(onClick = {
                    // auto: largest-area face to the bed
                    var bestA = -1f; var bestN: FloatArray? = null
                    for (t in 0 until m.triangleCount) {
                        val a = m.faceArea(t)
                        if (a > bestA) { bestA = a; bestN = m.faceNormal(t) }
                    }
                    bestN?.let { n -> view?.layFlat(n) }
                }, enabled = view != null) { Text("Lay flat", fontSize = 12.sp) }
                if (pickedNormal != null) {
                    Button(onClick = {
                        pickedNormal?.let { n -> view?.layFlat(n) }
                        pickedNormal = null
                        info = ""
                    }, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32))) {
                        Text("Lay on face", fontSize = 12.sp)
                    }
                }
                OutlinedButton(onClick = { view?.resetObject(); pickedNormal = null },
                    enabled = view != null) { Text("Reset", fontSize = 12.sp) }
            }

            // supports
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 8.dp)) {
                Text("Support material", fontSize = 13.sp, modifier = Modifier.weight(1f))
                Switch(supports, { supports = it })
            }

            // material
            Text("Material", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(top = 8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 2.dp)) {
                Slicer.Preset.ALL.forEach { p ->
                    Button(onClick = { preset = p }, colors = chipColors(preset == p)) {
                        Text("${p.name} ${p.nozzleTemp}°", fontSize = 12.sp)
                    }
                }
            }

            // quality
            Text("Quality", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(top = 8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 2.dp)) {
                Slicer.Quality.ALL.forEach { q ->
                    Button(onClick = { quality = q }, colors = chipColors(quality == q)) {
                        Text("${q.name} ${q.layerHeightMm}", fontSize = 12.sp)
                    }
                }
            }

            // slice
            Button(
                onClick = { doSlice() },
                enabled = view != null && !preparing,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)),
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp),
            ) {
                if (preparing) CircularProgressIndicator(Modifier.width(16.dp).height(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
                Text("SLICE", fontSize = 15.sp)
            }
        }
    }
}

@Composable
private fun chipColors(selected: Boolean) =
    if (selected) ButtonDefaults.buttonColors()
    else ButtonDefaults.buttonColors(containerColor = Color(0xFF333333))
