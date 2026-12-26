package com.zaya.m5chub

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Monitor
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.zaya.m5chub.camera.CameraEngine
import com.zaya.m5chub.data.PrinterRepo
import com.zaya.m5chub.printables.PrintablesApi
import com.zaya.m5chub.slicer.GcodePreview
import com.zaya.m5chub.slicer.GcodePreviewCanvas
import com.zaya.m5chub.slicer.Slicer
import com.zaya.m5chub.ui.AppTheme
import com.zaya.m5chub.ui.ModelCard
import com.zaya.m5chub.ui.ModelDetailContent
import com.zaya.m5chub.ui.PrepareScreen
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    private lateinit var repo: PrinterRepo
    private lateinit var engine: CameraEngine
    private lateinit var engineInit: Any
    private var previewView: PreviewView? = null

    private val cameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        AppPrefs.init(this)
        AdminReceiver.reschedule(this)
        repo = PrinterRepo(lifecycleScope)
        engine = CameraEngine.get(this)
        engine.onDetectionAlert = { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            if (AppPrefs.autoStop) repo.stopPrint()
        }

        // debug: auto-open prepare screen with STL from intent extra
        intent?.getStringExtra("test_prepare_stl")?.let { path ->
            val f = File(path)
            if (f.exists()) debugPrepareStl = f
        }

        ContextCompat.startForegroundService(this, Intent(this, BackendService::class.java))
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }

        repo.connect()
        setContent { AppRoot() }
    }

    companion object {
        @JvmStatic
        var debugPrepareStl: File? = null
    }

    // ==================== root + right-side nav rail ====================

    @Composable
    fun AppRoot() {
        var dark by remember { mutableStateOf(AppPrefs.darkMode) }
        var screen by remember { mutableIntStateOf(if (debugPrepareStl != null) 2 else 0) } // 0 Monitor, 2 Print, 3 Gallery, 4 Settings
        var jumpToPrint by remember { mutableStateOf(debugPrepareStl != null) }
        val lifecycleOwner = LocalLifecycleOwner.current
        val ctx = LocalContext.current

        // keep capture+analysis bound app-wide so layer timelapse works on any screen
        DisposableEffect(Unit) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
                engine.rebind(ctx, lifecycleOwner, null)
            }
            onDispose { }
        }

        // wire print/layer events to the capture engine
        LaunchedEffect(Unit) {
            engine.detectionEnabled = AppPrefs.detection
            engine.detectionSensitivity = AppPrefs.sensitivity
            engine.useAiModel = AppPrefs.useAiModel
            engine.nightMode = AppPrefs.nightMode
            engine.nightTorch = AppPrefs.nightTorch
            engine.autoFrame = AppPrefs.autoFrame
            engine.sweepOrphanCaptures()
            if (AppPrefs.detection && AppPrefs.useAiModel) engine.warmupAi()
            // print/layer events are collected inside CameraEngine itself (works UI-closed)
        }

        MaterialTheme(colorScheme = AppTheme.scheme(dark)) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    when (screen) {
                        0 -> MonitorScreen(onOpenPrint = { screen = 2; jumpToPrint = false })
                        2 -> PrintSelectScreen(startInPrintables = jumpToPrint)
                        3 -> GalleryScreen()
                        else -> SettingsScreen(onDarkChanged = { dark = it })
                    }
                }
                NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceVariant) {
                    NavigationRailItem(
                        selected = screen == 4,
                        onClick = { screen = 4 },
                        icon = { Icon(Icons.Filled.Settings, null) },
                        label = { Text("Settings", fontSize = 10.sp) })
                    val items = listOf(
                        Triple("Monitor", Icons.Filled.Monitor, 0),
                        Triple("Print", Icons.Filled.PlayCircle, 2),
                        Triple("Timelapse", Icons.Filled.Movie, 3))
                    items.forEach { (name, icon, idx) ->
                        NavigationRailItem(selected = screen == idx,
                            onClick = { screen = idx; jumpToPrint = false },
                            icon = { Icon(icon, null) },
                            label = { Text(name, fontSize = 10.sp) })
                    }
                }
            }
        }
    }

    // ============================= MONITOR =============================

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun MonitorScreen(onOpenPrint: () -> Unit) {
        val s by repo.state.collectAsState()
        var nozzlePending by remember { mutableIntStateOf(-1) }
        var bedPending by remember { mutableIntStateOf(-1) }
        var fanLocal by remember(s.fanSpeed) { mutableIntStateOf(s.fanSpeed) }

        Column(
            Modifier.fillMaxSize().padding(8.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // ---- top: camera LEFT, stats RIGHT ----
            Row(Modifier.fillMaxWidth().height(252.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Card(modifier = Modifier.weight(1.15f).fillMaxHeight()) {
                    CameraPreview(Modifier.fillMaxSize())
                }
                Card(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Column(Modifier.padding(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (s.printing) "●" else "○",
                                color = if (s.printing) Color(0xFF4CAF50) else Color(0xFF9E9E9E),
                                fontSize = 16.sp)
                            Text(
                                if (s.printing) "Printing" else if (s.paused) "Paused" else "Idle",
                                fontSize = 16.sp, modifier = Modifier.weight(1f))
                        }
                        Text(s.filename.ifEmpty { "—" }, fontSize = 12.sp, color = Color.Gray,
                            maxLines = 1)
                        Spacer(Modifier.height(4.dp))
                        TempRow("Nozzle", s.nozzleTemp, s.nozzleTarget)
                        TempRow("Bed", s.bedTemp, s.bedTarget)
                        MiniStat("Fan ${s.fanSpeed}%   Speed ${s.printSpeed}%   Flow ${s.flow}%")
                        MiniStat("Elapsed " + fmtMin(s.elapsedMinutes) +
                            "   Left " + fmtMin(s.remainingMinutes))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { repo.stopPrint() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB3261E)),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                                Icon(Icons.Filled.Stop, null); Text("STOP", fontSize = 12.sp)
                            }
                            if (s.paused) {
                                OutlinedButton(onClick = { repo.resumePrint() },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                                    Text("Resume", fontSize = 12.sp)
                                }
                            } else {
                                OutlinedButton(onClick = { repo.pausePrint() }, enabled = s.printing,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                                    Icon(Icons.Filled.Pause, null); Text("Pause", fontSize = 12.sp)
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { repo.setNozzleTemp(205); repo.setBedTemp(60) },
                                enabled = !s.printing,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE85D26)),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                                Icon(Icons.Filled.LocalFireDepartment, null)
                                Text("Preheat PLA 205/60", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            // ---- print time progress bar ----
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(vertical = 8.dp, horizontal = 10.dp)) {
                    LinearProgressIndicator(progress = { s.progressPercent / 100f },
                        modifier = Modifier.fillMaxWidth().height(12.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Layer ${s.currentLayer}/${if (s.totalLayers > 0) s.totalLayers else "?"}",
                            fontSize = 12.sp)
                        Text("${s.progressPercent}%", fontSize = 12.sp)
                    }
                }
            }

            // ---- selected model card ----
            Card(onClick = onOpenPrint, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Description, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text("Selected model", fontSize = 11.sp, color = Color.Gray)
                        Text(if (PrintState.selectedName.isEmpty()) "None — tap to choose a file"
                        else PrintState.selectedName, fontSize = 15.sp)
                    }
                    Icon(Icons.Filled.ChevronRight, null)
                }
            }
        }
    }

    @Composable
    fun CameraPreview(modifier: Modifier) {
        val lifecycleOwner = LocalLifecycleOwner.current
        val ctx = LocalContext.current
        DisposableEffect(Unit) {
            onDispose { engine.unbindPreview() }
        }
        AndroidView(
            factory = { ctx2 ->
                PreviewView(ctx2).also { pv ->
                    previewView = pv
                    // bind AFTER the view is attached to the window — binding an
                    // unattached PreviewView renders black until it's recreated
                    // (the old tab-switch-to-fix-the-black-screen glitch)
                    pv.post { if (pv.isAttachedToWindow) engine.rebind(ctx, lifecycleOwner, pv) }
                }
            },
            update = { pv ->
                // safety net: if the camera isn't streaming but the view is
                // attached, bind now (covers race with the attach callback)
                pv.post {
                    if (pv.isAttachedToWindow && previewView === pv &&
                        engine.previewView !== pv && pv.display != null) {
                        engine.rebind(ctx, lifecycleOwner, pv)
                    }
                }
            },
            modifier = modifier)
    }

    @Composable
    fun TempRow(label: String, current: Double, target: Double) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text("${"%.0f".format(current)} → ${"%.0f".format(target)} °C", fontSize = 13.sp)
        }
    }

    @Composable
    fun MiniStat(text: String) {
        Text(text, fontSize = 12.sp, color = Color.Gray)
    }

    @Composable
    fun TargetStepper(label: String, current: Double, stepDef: Int, pending: Int, onSet: (Int) -> Unit) {
        var v by remember { mutableIntStateOf(if (pending >= 0) pending else current.toInt()) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$label $v°", fontSize = 12.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { v -= stepDef; onSet(v) }) { Text("▼", fontSize = 10.sp) }
            TextButton(onClick = { v += stepDef; onSet(v) }) { Text("▲", fontSize = 10.sp) }
        }
    }

    @Composable
    fun JogPad() {
        var step by remember { mutableIntStateOf(PrintState.jogStep) }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                listOf(1, 10, 50, 100).forEach { s ->
                    TextButton(onClick = { step = s; PrintState.jogStep = s }) {
                        Text("$s", fontSize = 12.sp,
                            color = if (step == s) MaterialTheme.colorScheme.primary else Color.Gray)
                    }
                }
            }
            // Y+ / X- X+ / Y- grid
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("▲", fontSize = 18.sp, modifier = Modifier.padding(8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("X", fontSize = 14.sp)
                Text("Y", fontSize = 14.sp)
                Text("Z", fontSize = 14.sp)
            }
            Text("Z: ▲ up / ▼ down", fontSize = 11.sp, color = Color.Gray)
        }
    }

    @Composable
    fun JogCol(label: String, step: Int, onJog: (Int) -> Unit) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            TextButton(onClick = { onJog(step) }) { Text("▲", fontSize = 14.sp) }
            Text(label, fontSize = 14.sp)
            TextButton(onClick = { onJog(-step) }) { Text("▼", fontSize = 14.sp) }
        }
    }

    // ============================= PRINT SELECT =============================

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun PrintSelectScreen(startInPrintables: Boolean) {
        val scope = rememberCoroutineScope()
        val ctx = LocalContext.current
        var source by remember { mutableIntStateOf(if (startInPrintables) 1 else 0) }
        var query by remember { mutableStateOf("") }
        var token by remember { mutableStateOf(AppPrefs.printablesToken) }
        var models by remember { mutableStateOf(listOf<PrintablesApi.Model>()) }
        var pfiles by remember { mutableStateOf(listOf<PrintablesApi.GcodeFile>()) }
        var selectedModel by remember { mutableStateOf<PrintablesApi.Model?>(null) }
        var internalFiles by remember { mutableStateOf(listOf<File>()) }
        var selectedInternal by remember { mutableStateOf<File?>(null) }
        var selectedRemote by remember { mutableStateOf<PrintablesApi.GcodeFile?>(null) }
        var status by remember { mutableStateOf("") }
        var detail by remember { mutableStateOf<PrintablesApi.ModelDetail?>(null) }
        var detailLoading by remember { mutableStateOf(false) }
        var detailComments by remember { mutableStateOf(listOf<PrintablesApi.Comment>()) }
        val api = remember(token) { PrintablesApi(token) }
        val modelsDir = remember { File(ctx.filesDir, "models").apply { mkdirs() } }

        // slice-in-app state (Bambu Handy style: STL → prepare → slice → preview → PRINT NOW)
        var prepareStl by remember { mutableStateOf<File?>(debugPrepareStl) }  // STL opened in the 3D prepare screen
        LaunchedEffect(Unit) { MainActivity.debugPrepareStl = null }
        var slicing by remember { mutableStateOf(false) }
        var slicePreview by remember { mutableStateOf<GcodePreview.Result?>(null) }
        var lastQualityLabel by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }   // save/upload spinner

        fun refreshInternal() {
            scope.launch(Dispatchers.IO) {
                internalFiles = (modelsDir.listFiles { f ->
                    f.extension == "gcode" || f.extension == "gco"
                } ?: arrayOf<File>()).sortedByDescending { it.lastModified() }.toList()
            }
        }

        /** Upload a local gcode to the printer and start it. Caller: Dispatchers.IO. */
        suspend fun doPrint(local: File) {
            busy = true
            status = "Uploading ${local.name}…"
            val ok = repo.uploadGcode(local, local.name, startPrint = true)
            busy = false
            status = if (ok) "Sent! Confirm on the printer if prompted."
            else "Upload failed — printer online?"
        }

        /** Download an STL then open the 3D prepare screen. */
        fun openPrepare(f: PrintablesApi.GcodeFile) {
            slicing = true
            slicePreview = null
            status = "Downloading ${f.name}…"
            scope.launch(Dispatchers.IO) {
                val stl = File(ctx.cacheDir, f.name)
                if (!api.download(f, stl)) {
                    status = "Download failed"; slicing = false; return@launch
                }
                slicing = false
                prepareStl = stl
                status = ""
            }
        }

        /** Slice a prepared (transformed) STL from the 3D screen. */
        fun slicePrepared(prepared: File, preset: Slicer.Preset, quality: Slicer.Quality,
                          supports: Boolean, infill: Int) {
            slicing = true
            lastQualityLabel = "${quality.name} ${quality.layerHeightMm}mm · ${preset.name}"
            slicePreview = null
            status = "Slicing ${prepared.name} — ${quality.name}, ${preset.name}…"
            scope.launch(Dispatchers.IO) {
                val out = File(modelsDir,
                    prepared.name.removeSuffix("_prepared.stl").substringBeforeLast('.') + ".gcode")
                val res = Slicer.slice(ctx, prepared, out, preset, quality,
                    infill, supports, prePositioned = true)
                prepared.delete()
                slicing = false
                prepareStl = null
                if (res.error != null) {
                    status = "Slice failed: ${res.error}"
                } else {
                    refreshInternal()
                    source = 0; selectedRemote = null; selectedInternal = out
                    PrintState.selectedName = out.name
                    status = "Sliced → ${out.name} — ready to PRINT NOW."
                    val pv = runCatching { GcodePreview.parse(out) }
                        .onFailure { android.util.Log.e("SliceFlow", "preview parse failed", it) }
                        .getOrNull()
                    android.util.Log.i("SliceFlow", "preview: ${pv?.segments?.size ?: -1} floats, ${pv?.layers} layers")
                    slicePreview = pv
                }
            }
        }

        // 3D prepare screen replaces the whole tab while a model is open
        prepareStl?.let { stl ->
            com.zaya.m5chub.ui.PrepareScreen(
                stlFile = stl,
                onSlice = { f, preset, quality, supports, infill ->
                    slicePrepared(f, preset, quality, supports, infill)
                },
                onDismiss = { prepareStl = null },
            )
            return
        }

        LaunchedEffect(Unit) { refreshInternal() }

        // entering the Download tab: load featured/popular models right away
        LaunchedEffect(source, token) {
            if (source == 1 && models.isEmpty()) {
                status = "Loading models…"
                scope.launch(Dispatchers.IO) {
                    runCatching { api.search(query).first }
                        .onSuccess {
                            models = it
                            status = if (it.isEmpty()) "No models found" else ""
                        }
                        .onFailure { status = "Search failed: ${it.javaClass.simpleName}: ${it.message ?: "?"}" }
                }
            }
        }

        Column(Modifier.fillMaxSize().padding(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { source = 0; selectedRemote = null },
                    colors = if (source == 0) ButtonDefaults.buttonColors()
                    else ButtonDefaults.buttonColors(containerColor = Color(0xFF333333))) {
                    Text("Internal", fontSize = 13.sp)
                }
                Button(onClick = { source = 1; selectedInternal = null },
                    colors = if (source == 1) ButtonDefaults.buttonColors()
                    else ButtonDefaults.buttonColors(containerColor = Color(0xFF333333))) {
                    Icon(Icons.Filled.CloudDownload, null); Text("Download more", fontSize = 13.sp)
                }
            }

            // status + busy spinner (slice / save / upload), shown on both tabs
            if (status.isNotEmpty() || slicing || busy) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 4.dp)) {
                    if (slicing || busy || detailLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.width(16.dp).height(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(status, fontSize = 12.sp, color = MaterialTheme.colorScheme.tertiary)
                }
            }

            if (source == 0) {
                if (internalFiles.isEmpty()) {
                    Text(
                        "No .gcode files stored on the phone yet.\nDownload some from Printables, or copy files into the app's models folder.",
                        fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(top = 12.dp))
                }
                LazyColumn(Modifier.weight(1f).padding(top = 6.dp)) {
                    items(internalFiles) { f ->
                        Card(onClick = {
                                selectedInternal = f; selectedRemote = null
                                PrintState.selectedName = f.name
                            },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (selectedInternal == f)
                                    MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surface)) {
                            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Description, null)
                                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                    Text(f.name, fontSize = 13.sp, maxLines = 1)
                                    Text("%.1f MB".format(f.length() / 1e6), fontSize = 11.sp,
                                        color = Color.Gray)
                                }
                                if (selectedInternal == f) {
                                    Text("✓", color = Color(0xFF4CAF50), fontSize = 16.sp)
                                }
                            }
                        }
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Printables", fontSize = 13.sp, color = Color.Gray,
                        modifier = Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (detail != null || selectedModel != null) {
                        IconButton(onClick = {
                            if (detail != null) { detail = null; detailComments = emptyList() }
                            else { selectedModel = null; pfiles = emptyList() }
                        }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) }
                    }
                    OutlinedTextField(query, { query = it }, modifier = Modifier.weight(1f),
                        singleLine = true, label = { Text("Search Printables") },
                        textStyle = MaterialTheme.typography.bodySmall)
                    IconButton(onClick = {
                        detail = null; selectedModel = null
                        scope.launch(Dispatchers.IO) {
                            status = "Searching…"
                            runCatching { api.search(query).first }
                                .onSuccess {
                                    models = it
                                    status = if (it.isEmpty()) "No models found" else ""
                                }
                                .onFailure { status = "Search failed: ${it.javaClass.simpleName}: ${it.message ?: "?"}" }
                        }
                    }) { Icon(Icons.Filled.Search, null) }
                }
                val d = detail
                when {
                    detailLoading -> Box(Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center) {
                        Text("Loading model page…", color = Color.Gray)
                    }
                    d != null -> ModelDetailContent(
                        d = d,
                        comments = detailComments,
                        files = pfiles,
                        selectedRemote = selectedRemote,
                        onSelect = { f ->
                            selectedRemote = f; selectedInternal = null
                            PrintState.selectedName = f.name
                            status = "Selected ${f.name} — PRINT NOW when ready."
                        },
                        onSave = { f ->
                            scope.launch(Dispatchers.IO) {
                                busy = true
                                status = "Saving ${f.name}…"
                                val dst = File(modelsDir, f.name)
                                if (api.download(f, dst)) {
                                    status = "Saved to internal."
                                } else status = "Save failed"
                                busy = false
                                refreshInternal()
                            }
                        },
                        onSlice = { f ->
                            if (f.type == "stl") openPrepare(f)
                            else status = "Only STL files can be sliced in-app — open the model page and pick the .stl."
                        },
                    )
                    selectedModel == null -> LazyVerticalGrid(
                        columns = GridCells.Adaptive(175.dp),
                        modifier = Modifier.weight(1f).padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        gridItems(models) { m ->
                            ModelCard(m) {
                                selectedModel = m
                                detailLoading = true
                                scope.launch(Dispatchers.IO) {
                                    detail = api.modelDetail(m.id)
                                    detailComments = api.comments(m.id)
                                    pfiles = api.files(m.id)
                                    detailLoading = false
                                }
                            }
                        }
                    }
                    else -> LazyColumn(Modifier.weight(1f).padding(top = 6.dp)) {
                        items(pfiles) { f ->
                            Card(onClick = {
                                    selectedRemote = f; selectedInternal = null
                                    PrintState.selectedName = f.name
                                    status = "Selected ${f.name}."
                                },
                                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (selectedRemote == f)
                                        MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surface)) {
                                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(f.name, fontSize = 13.sp, maxLines = 1)
                                        Text("${f.type.uppercase()} · %.1f MB".format(f.size / 1e6), fontSize = 11.sp,
                                            color = Color.Gray)
                                    }
                                    if (f.type == "stl") {
                                        TextButton(onClick = { openPrepare(f) }, enabled = !slicing) {
                                            Text("Slice", fontSize = 12.sp)
                                        }
                                    }
                                    TextButton(onClick = {
                                        scope.launch(Dispatchers.IO) {
                                            busy = true
                                            status = "Saving ${f.name}…"
                                            val dst = File(modelsDir, f.name)
                                            if (api.download(f, dst)) {
                                                status = "Saved to internal."
                                            } else status = "Save failed"
                                            busy = false
                                            refreshInternal()
                                        }
                                    }, enabled = selectedRemote != f) {
                                        Text("Save", fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // sliced-model preview (top-down extrusion paths)
            slicePreview?.let { pv ->
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { slicePreview = null },
                    title = { Text("Sliced preview", fontSize = 15.sp) },
                    text = {
                        Column {
                            GcodePreviewCanvas(pv,
                                Modifier.fillMaxWidth().height(260.dp)
                                    .background(Color(0xFF111111), MaterialTheme.shapes.medium))
                            Spacer(Modifier.height(8.dp))
                            Text("${pv.layers} layers · ${"%.0f".format(pv.width)}×${"%.0f".format(pv.height)} mm" +
                                " · $lastQualityLabel",
                                fontSize = 11.sp, color = Color.Gray)
                        }
                    },
                    confirmButton = {
                        Button(onClick = {
                            val f = selectedInternal; slicePreview = null
                            if (f != null) scope.launch(Dispatchers.IO) { doPrint(f) }
                        }, enabled = !busy) { Text("PRINT NOW") }
                    },
                    dismissButton = {
                        TextButton(onClick = { slicePreview = null }) { Text("Close") }
                    },
                )
            }

            Button(
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        busy = true
                        val local: File? = selectedInternal ?: selectedRemote?.let { f ->
                            status = "Fetching ${f.name}…"
                            val tmp = File(ctx.cacheDir, f.name)
                            if (!api.download(f, tmp)) {
                                status = "Download failed"; busy = false; return@launch
                            }
                            tmp
                        }
                        if (local == null) {
                            busy = false
                            status = "Select a file first"; return@launch
                        }
                        doPrint(local)
                        runCatching {
                            if (local.parentFile == ctx.cacheDir) local.delete()
                        }
                    }
                },
                enabled = !busy && !slicing,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32))
            ) {
                if (busy) CircularProgressIndicator(Modifier.width(18.dp).height(18.dp),
                    strokeWidth = 2.dp, color = Color.White)
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Filled.PlayCircle, null); Text("PRINT NOW", fontSize = 16.sp)
            }
        }
    }

    // ============================= GALLERY =============================

    @Composable
    fun GalleryScreen() {
        val ctx = LocalContext.current
        var videos by remember { mutableStateOf(engine.galleryVideos()) }
        var inProgress by remember { mutableStateOf(engine.inProgressInfo()) }

        LaunchedEffect(Unit) {
            videos = engine.galleryVideos()
            inProgress = engine.inProgressInfo()
        }

        Column(Modifier.fillMaxSize().padding(10.dp)) {
            Text("Timelapse Gallery", fontSize = 16.sp)
            inProgress.second?.let { name ->
                Card(Modifier.fillMaxWidth().padding(top = 6.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Column(Modifier.padding(10.dp)) {
                        Text("Recording: $name", fontSize = 13.sp)
                        Text("${inProgress.first} layers captured so far", fontSize = 11.sp,
                            color = Color.Gray)
                    }
                }
            }
            if (videos.isEmpty()) {
                Text("No timelapses yet — they are recorded automatically during prints.\n" +
                    "${inProgress.first} finished videos · stored in the app's timelapses folder",
                    fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(top = 12.dp))
            }
            LazyColumn(Modifier.weight(1f).padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(videos) { v ->
                    Card(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Movie, null, tint = MaterialTheme.colorScheme.primary)
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(v.name, fontSize = 13.sp, maxLines = 1)
                                val date = SimpleDateFormat("MMM d, HH:mm", Locale.US)
                                    .format(Date(v.date))
                                Text("%.1f MB   ·   $date".format(v.sizeMb), fontSize = 11.sp,
                                    color = Color.Gray)
                            }
                            TextButton(onClick = {
                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(
                                        androidx.core.content.FileProvider.getUriForFile(
                                            ctx, "com.zaya.m5chub.fileprovider", v.file),
                                        "video/mp4")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                runCatching { ctx.startActivity(intent) }
                                    .onFailure { Toast.makeText(ctx, "No video player found", Toast.LENGTH_SHORT).show() }
                            }) { Text("Play") }
                            TextButton(onClick = {
                                engine.deleteVideo(v.file)
                                videos = engine.galleryVideos()
                            }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }

    // ============================= SETTINGS =============================

    @Composable
    fun SettingsScreen(onDarkChanged: (Boolean) -> Unit) {
        val backendReady by NativeBridge.backendReady.collectAsState()
        var dark by remember { mutableStateOf(AppPrefs.darkMode) }
        var detection by remember { mutableStateOf(AppPrefs.detection) }
        var autoStop by remember { mutableStateOf(AppPrefs.autoStop) }
        var useAi by remember { mutableStateOf(AppPrefs.useAiModel) }
        var camStream by remember { mutableStateOf(AppPrefs.cameraStream) }
        var night by remember { mutableStateOf(AppPrefs.nightMode) }
        var nightTorch by remember { mutableStateOf(AppPrefs.nightTorch) }
        var autoFrame by remember { mutableStateOf(AppPrefs.autoFrame) }
        var sensitivity by remember { mutableStateOf(AppPrefs.sensitivity.toFloat()) }
        var token by remember { mutableStateOf(AppPrefs.printablesToken) }
        val videoCount = remember { engine.galleryVideos().size }

        Column(Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Settings", fontSize = 18.sp)

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Appearance", fontSize = 12.sp, color = Color.Gray)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Dark mode", fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Switch(dark, {
                            dark = it; AppPrefs.darkMode = it; onDarkChanged(it)
                        })
                    }
                }
            }

            ConnectionCard(repo, backendReady)

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("LAN webcam", fontSize = 12.sp, color = Color.Gray)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Stream phone camera", fontSize = 14.sp)
                            Text("MJPEG on port 4471 — usable as a webcam by ankerctl on your LAN",
                                fontSize = 11.sp, color = Color.Gray)
                        }
                        Switch(camStream, { camStream = it; AppPrefs.cameraStream = it })
                    }
                    val lanUrl = remember {
                        val ip = (getSystemService(android.net.wifi.WifiManager::class.java)
                            ?.connectionInfo?.ipAddress ?: 0).let { ip ->
                            if (ip == 0) null else String.format(
                                java.util.Locale.US, "%d.%d.%d.%d",
                                ip and 0xff, ip shr 8 and 0xff, ip shr 16 and 0xff, ip shr 24 and 0xff)
                        } ?: java.net.NetworkInterface.getNetworkInterfaces().toList().asSequence()
                            .filter { it.isUp && !it.isLoopback }
                            .flatMap { it.inetAddresses.toList().asSequence() }
                            .firstOrNull { !it.isLoopbackAddress && it is java.net.Inet4Address }
                            ?.hostAddress
                        ip?.let { "http://$it:4471/webcam" }
                    }
                    Text(lanUrl ?: "http://<phone-ip>:4471/webcam", fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.tertiary)
                }
            }

            // app self-update
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("App updates", fontSize = 12.sp, color = Color.Gray)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Auto-update", fontSize = 14.sp)
                            Text("Checks GitHub daily; downloads a new build and asks to install",
                                fontSize = 11.sp, color = Color.Gray)
                        }
                        var updStatus by remember { mutableStateOf("") }
                        val ctx = androidx.compose.ui.platform.LocalContext.current
                        Button(onClick = {
                            updStatus = "checking…"
                            lifecycleScope.launch { updStatus = Updater.checkNow(ctx) }
                        }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                            Text("Check now", fontSize = 12.sp)
                        }
                        if (updStatus.isNotEmpty()) {
                            Spacer(Modifier.width(8.dp))
                            Text(updStatus, fontSize = 11.sp, color = Color.Gray,
                                modifier = Modifier.width(140.dp))
                        }
                    }
                }
            }

            // night mode
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Night mode", fontSize = 12.sp, color = Color.Gray)
                    Text(
                        when (night) {
                            2 -> "Always boosted (max exposure" + (if (nightTorch) " + torch" else "") + ")"
                            1 -> if (engine.nightActive) "Dark detected — boosted" else "Watching for darkness…"
                            else -> "Off"
                        },
                        fontSize = 11.sp, color = Color.Gray)
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 6.dp)) {
                        listOf(0 to "Off", 1 to "Auto", 2 to "On").forEach { (v, label) ->
                            Button(onClick = {
                                night = v; AppPrefs.nightMode = v; engine.nightMode = v
                            }, colors = if (night == v) ButtonDefaults.buttonColors()
                            else ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                                Text(label, fontSize = 12.sp)
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 6.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Use LED torch", fontSize = 14.sp)
                            Text("Light the scene when night vision engages",
                                fontSize = 11.sp, color = Color.Gray)
                        }
                        Switch(nightTorch, {
                            nightTorch = it; AppPrefs.nightTorch = it; engine.nightTorch = it
                            engine.applyTorchNow()
                        })
                    }
                }
            }

            // auto-framing
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-frame build plate", fontSize = 14.sp)
                        Text("Detects the plate and zooms to fill the view",
                            fontSize = 11.sp, color = Color.Gray)
                    }
                    Switch(autoFrame, {
                        autoFrame = it; AppPrefs.autoFrame = it; engine.autoFrame = it
                    })
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Failure detection", fontSize = 12.sp, color = Color.Gray)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Enabled", fontSize = 14.sp)
                            Text("On-device AI model, runs fully on this phone", fontSize = 11.sp,
                                color = Color.Gray)
                        }
                        Switch(detection, {
                            detection = it; AppPrefs.detection = it; engine.detectionEnabled = it
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Use AI model", fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Switch(useAi, { useAi = it; AppPrefs.useAiModel = it; engine.useAiModel = it })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Auto-stop on anomaly", fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Switch(autoStop, { autoStop = it; AppPrefs.autoStop = it })
                    }
                    Text("Sensitivity ${sensitivity.toInt()}", fontSize = 12.sp)
                    Slider(sensitivity, {
                        sensitivity = it; AppPrefs.sensitivity = it.toInt()
                        engine.detectionSensitivity = it.toInt()
                    }, valueRange = 1f..5f)
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Printables", fontSize = 12.sp, color = Color.Gray)
                    OutlinedTextField(token, { token = it; AppPrefs.printablesToken = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("API token (printables.com → Account → API)") },
                        textStyle = MaterialTheme.typography.bodySmall, singleLine = true)
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Timelapses", fontSize = 12.sp, color = Color.Gray)
                    Text("$videoCount finished videos · stored in the app's timelapses folder",
                        fontSize = 13.sp)
                    Text("A photo is captured on every layer change during prints.",
                        fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }

    private fun postJson(path: String, obj: JSONObject) {
        runCatching {
            val req = okhttp3.Request.Builder().url("http://127.0.0.1:4470$path")
                .post(obj.toString().toRequestBody("application/json".toMediaType())).build()
            okhttp3.OkHttpClient().newCall(req).execute().use { }
        }
    }
}

@Composable
fun ConnectionCard(repo: PrinterRepo, backendReady: Boolean) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var printerName by remember { mutableStateOf("") }
    var svcs by remember { mutableStateOf("" to "") }
    var msg by remember { mutableStateOf("") }
    var showLogin by remember { mutableStateOf(false) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var country by remember { mutableStateOf("US") }
    var captchaUrl by remember { mutableStateOf("") }
    var captchaText by remember { mutableStateOf("") }
    var captchaId by remember { mutableStateOf("") }
    var tokenPaste by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }

    fun restartServices() {
        msg = "Restarting services…"
        scope.launch(Dispatchers.IO) {
            runCatching {
                okhttp3.OkHttpClient().newCall(
                    okhttp3.Request.Builder().url("http://127.0.0.1:4470/api/ankerctl/server/reload")
                        .get().build()).execute().use { }
            }
            msg = ""
        }
    }

    fun postLogin(withCaptcha: Boolean) {
        scope.launch(Dispatchers.IO) {
            msg = "Signing in…"
            runCatching {
                val form = okhttp3.FormBody.Builder()
                    .add("login_email", email)
                    .add("login_password", password)
                    .add("login_country", country)
                    .apply {
                        if (withCaptcha) {
                            add("login_captcha_id", captchaId)
                            add("login_captcha_text", captchaText)
                        }
                    }.build()
                okhttp3.OkHttpClient().newCall(
                    okhttp3.Request.Builder().url("http://127.0.0.1:4470/api/ankerctl/config/login")
                        .post(form).build()).execute().use { r ->
                    val body = r.body?.string() ?: "{}"
                    val o = JSONObject(body)
                    if (o.has("captcha_id")) {
                        captchaId = o.getString("captcha_id")
                        captchaUrl = o.getString("captcha_url")
                        msg = "Captcha required — enter the text below."
                    } else if (o.has("error")) {
                        msg = o.getString("error")
                    } else {
                        msg = "Signed in — reloading services…"
                        okhttp3.OkHttpClient().newCall(
                            okhttp3.Request.Builder()
                                .url("http://127.0.0.1:4470/api/ankerctl/server/reload")
                                .get().build()).execute().use { }
                        msg = "Signed in. Printer connecting…"
                    }
                }
            }.onFailure { msg = "Error: ${it.message}" }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (backendReady) "✓ Backend: ankerctl on port 4470"
                    else "⏳ Backend: starting…",
                    fontSize = 13.sp,
                    color = if (backendReady) Color(0xFF4CAF50) else Color.Gray,
                    modifier = Modifier.weight(1f))
            }
            Text(if (printerName.isNotEmpty()) "Printer: $printerName"
            else "Printer connection: see Monitor tab", fontSize = 12.sp, color = Color.Gray,
                modifier = Modifier.padding(top = 2.dp))
            if (msg.isNotEmpty()) {
                Text(msg, fontSize = 12.sp, color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(top = 4.dp))
            }
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { restartServices() }) { Text("Reconnect", fontSize = 12.sp) }
                TextButton(onClick = { showLogin = !showLogin }) {
                    Text(if (showLogin) "Hide sign-in" else "Cloud sign-in", fontSize = 12.sp)
                }
            }
            if (showLogin) {
                OutlinedTextField(email, { email = it },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    label = { Text("Email") }, textStyle = MaterialTheme.typography.bodySmall,
                    singleLine = true)
                OutlinedTextField(password, { password = it },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    label = { Text("Password") }, textStyle = MaterialTheme.typography.bodySmall,
                    singleLine = true)
                OutlinedTextField(country, { country = it },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    label = { Text("Country code (US, DE, CN…)") },
                    textStyle = MaterialTheme.typography.bodySmall, singleLine = true)
                if (captchaUrl.isNotEmpty()) {
                    coil.compose.AsyncImage(model = captchaUrl, contentDescription = "captcha",
                        modifier = Modifier.fillMaxWidth().height(60.dp).padding(top = 6.dp))
                    OutlinedTextField(captchaText, { captchaText = it },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        label = { Text("Captcha text") }, textStyle = MaterialTheme.typography.bodySmall,
                        singleLine = true)
                }
                Button(onClick = { postLogin(captchaUrl.isNotEmpty()) },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                    Text("Sign in to AnkerMake", fontSize = 13.sp)
                }
                Text("Connection trouble? Re-login to AnkerMake, or use 'Apply token' below.",
                    fontSize = 11.sp, color = Color.Gray, modifier = Modifier.padding(top = 6.dp))
                OutlinedTextField(tokenPaste, { tokenPaste = it },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    label = { Text("Paste auth_token (advanced)") },
                    textStyle = MaterialTheme.typography.bodySmall, singleLine = true)
                if (tokenPaste.length > 20) {
                    TextButton(onClick = {
                        if (tokenPaste.length < 20) { message = "Token too short"; return@TextButton }
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                val jsonBody = "{\"auth_token\":\"$tokenPaste\"}"
                                    .toRequestBody("application/json".toMediaType())
                                val req = okhttp3.Request.Builder()
                                    .url("http://127.0.0.1:4470/api/app/set_token")
                                    .post(jsonBody).build()
                                okhttp3.OkHttpClient().newCall(req).execute().use { r ->
                                    val body = r.body!!.string()
                                    message = if (r.isSuccessful) "Token applied — services restarting."
                                    else "Failed: " + body.take(140)
                                }
                            }.onFailure { message = "Error: ${it.message}" }
                        }
                    }) { Text("Apply token", fontSize = 12.sp) }
                }
            }
        }
    }
}

/** Small cross-screen state holder. */
object PrintState {
    var selectedName: String = ""
    var jogStep: Int = 10
}

/** Tiny file-backed prefs (java.util.prefs is unavailable on Android). */
object AppPrefs {
    private var props = java.util.Properties()
    private var file: File? = null

    fun init(context: android.content.Context) {
        file = File(context.filesDir, "m5chub_prefs.properties")
        file?.takeIf { it.exists() }?.let { runCatching { it.inputStream().use { props.load(it) } } }
    }

    private fun save() {
        file?.let { runCatching { it.outputStream().use { o -> props.store(o, null) } } }
    }

    var printablesToken: String
        get() = props.getProperty("ptoken", "")
        set(v) { props.setProperty("ptoken", v); save() }

    var detection: Boolean
        get() = props.getProperty("detect", "false") == "true"
        set(v) { props.setProperty("detect", v.toString()); save() }

    var autoStop: Boolean
        get() = props.getProperty("autostop", "false") == "true"
        set(v) { props.setProperty("autostop", v.toString()); save() }

    var sensitivity: Int
        get() = props.getProperty("sens", "3").toIntOrNull() ?: 3
        set(v) { props.setProperty("sens", v.toString()); save() }

    var darkMode: Boolean
        get() = props.getProperty("dark", "true") == "true"
        set(v) { props.setProperty("dark", v.toString()); save() }

    var useAiModel: Boolean
        get() = props.getProperty("useai", "true") == "true"
        set(v) { props.setProperty("useai", v.toString()); save() }

    /** Stream the phone camera as a LAN webcam (MJPEG on port 4471). */
    var cameraStream: Boolean
        get() = props.getProperty("camstream", "true") == "true"
        set(v) { props.setProperty("camstream", v.toString()); save() }

    /** Night mode: 0 off / 1 auto (darkness detection) / 2 always on. */
    var nightMode: Int
        get() = props.getProperty("night", "0").toIntOrNull() ?: 0
        set(v) { props.setProperty("night", v.toString()); save() }

    /** Allow the LED torch when night vision engages. */
    var nightTorch: Boolean
        get() = props.getProperty("nighttorch", "true") == "true"
        set(v) { props.setProperty("nighttorch", v.toString()); save() }

    /** Auto-frame: detect the build plate and zoom to fill the view. */
    var autoFrame: Boolean
        get() = props.getProperty("autoframe", "true") == "true"
        set(v) { props.setProperty("autoframe", v.toString()); save() }
}

fun AppPrefs.versionCode(context: android.content.Context): Int = try {
    context.packageManager.getPackageInfo(context.packageName, 0).let {
        if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode.toInt() else it.versionCode
    }
} catch (e: Exception) { 0 }

private fun fmtMin(minutes: Int): String =
    if (minutes < 0) "—" else "%dh %02dm".format(minutes / 60, minutes % 60)
