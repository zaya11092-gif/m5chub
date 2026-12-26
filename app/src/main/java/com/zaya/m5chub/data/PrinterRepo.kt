package com.zaya.m5chub.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** Live printer state parsed from the printer's MQTT payloads (via backend /ws/mqtt). */
data class PrinterState(
    val connected: Boolean = false,
    val printing: Boolean = false,
    val paused: Boolean = false,
    val filename: String = "",
    val progressPercent: Int = 0,
    val currentLayer: Int = 0,
    val totalLayers: Int = 0,
    val nozzleTemp: Double = 0.0,
    val nozzleTarget: Double = 0.0,
    val bedTemp: Double = 0.0,
    val bedTarget: Double = 0.0,
    val fanSpeed: Int = 0,          // percent
    val printSpeed: Int = 100,      // percent (M220)
    val flow: Int = 100,            // percent (M221)
    val remainingMinutes: Int = -1,
    val elapsedMinutes: Int = -1,
    val totalTimeMinutes: Int = -1,
)

class PrinterRepo(private val scope: CoroutineScope) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // websocket: no read timeout
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(PrinterState())
    val state: StateFlow<PrinterState> = _state

    private val _wsConnected = MutableStateFlow(false)
    val wsConnected: StateFlow<Boolean> = _wsConnected

    private var ws: WebSocket? = null
    private var printing = false
    private var paused = false
    private var lastPayloadAt = 0L

    companion object {
        /**
         * Global print-active flag, watched by the updater to defer installs.
         * Only true while MQTT state is FRESH (payload within the last 2 min) —
         * a dropped connection mid-print must never wedge this true forever.
         */
        @Volatile
        var printingNow = false
    }

    fun connect() {
        if (ws != null) return
        val req = Request.Builder().url("http://127.0.0.1:4470/ws/mqtt").build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                _wsConnected.value = true
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                _wsConnected.value = false
                ws = null
                printingNow = false // connection gone: print state unknown, don't block updates
                _state.value = _state.value.copy(connected = false)
                scope.launch {
                    kotlinx.coroutines.delay(3000)
                    connect()
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                handle(text)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _wsConnected.value = false
                ws = null
                scope.launch {
                    kotlinx.coroutines.delay(3000)
                    connect()
                }
            }
        })
    }

    private fun handle(text: String) {
        runCatching {
            val objs = mutableListOf<JSONObject>()
            val trimmed = text.trim()
            if (trimmed.startsWith("[")) {
                val arr = org.json.JSONArray(trimmed)
                for (i in 0 until arr.length()) objs.add(arr.getJSONObject(i))
            } else objs.add(JSONObject(trimmed))
            for (o in objs) handlePayload(o)
        }
    }

    private fun handlePayload(o: JSONObject) {
        if (!o.has("commandType")) return
        val ct = o.optInt("commandType", -1)
        var s = _state.value
        when (ct) {
            1000 -> {
                val v = o.optInt("value", -1)
                if (v == 1) { printing = true; paused = false }
                if (v == 0) { printing = false; paused = false }
                if (v == 2) paused = true
                if (v == 3) paused = false
            }
            1001 -> { // event notify: progress (percent*100) + times (seconds)
                // live payload: {"progress": 1301, "time": <remaining s>, "totalTime": <elapsed s>, "name": ...}
                val pct = normalizeProgress(o.optInt("progress", -1))
                val remainSec = o.optInt("time", -1)
                val elapsedSec = o.optInt("totalTime", -1)
                s = s.copy(
                    progressPercent = if (pct >= 0) pct else s.progressPercent,
                    remainingMinutes = if (remainSec >= 0) remainSec / 60 else s.remainingMinutes,
                    elapsedMinutes = if (elapsedSec >= 0) elapsedSec / 60 else s.elapsedMinutes,
                    totalTimeMinutes = if (elapsedSec >= 0) elapsedSec / 60 else s.totalTimeMinutes,
                    filename = o.optString("name", s.filename),
                )
            }
            1002 -> s = s.copy(progressPercent = o.optInt("progress", o.optInt("ct", s.progressPercent)))
            1003 -> s = s.copy(nozzleTemp = o.optDouble("currentTemp", s.nozzleTemp) / 10.0,
                               nozzleTarget = o.optDouble("targetTemp", s.nozzleTarget * 10) / 10.0)
            1004 -> s = s.copy(bedTemp = o.optDouble("currentTemp", s.bedTemp) / 10.0,
                               bedTarget = o.optDouble("targetTemp", s.bedTarget * 10) / 10.0)
            1005 -> s = s.copy(fanSpeed = percent(o.optInt("value", s.fanSpeed)))
            1006 -> s = s.copy(printSpeed = o.optInt("value", s.printSpeed))
            1044 -> s = s.copy(filename = o.optString("filename", s.filename))
            1052 -> s = s.copy(currentLayer = o.optInt("real_print_layer", o.optInt("value", s.currentLayer)),
                               totalLayers = o.optInt("total_layer", o.optInt("total", s.totalLayers)))
        }
        lastPayloadAt = System.currentTimeMillis()
        printingNow = (printing || paused) && System.currentTimeMillis() - lastPayloadAt < 120_000
        s = s.copy(connected = true, printing = printing, paused = paused)
        _state.value = s
    }

    private fun percent(raw: Int) = ((raw.coerceIn(0, 255)) * 100 + 127) / 255

    /** Progress arrives as percent*100 (e.g. 1301 = 13%); accept plain percents too. */
    private fun normalizeProgress(raw: Int): Int = when {
        raw < 0 -> -1
        raw <= 100 -> raw
        raw <= 10000 -> raw / 100
        else -> 100
    }

    // ---- REST helpers ----
    private fun post(path: String, body: String): Boolean {
        return try {
            val req = Request.Builder()
                .url("http://127.0.0.1:4470$path")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()
                .newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) { false }
    }

    fun stopPrint() = post("/api/printer/control", """{"value":0}""")
    fun startPrint() = post("/api/printer/control", """{"value":1}""")
    fun pausePrint() = post("/api/printer/control", """{"value":2}""")
    fun resumePrint() = post("/api/printer/control", """{"value":3}""")
    fun sendGcode(gcode: String) = post("/api/printer/gcode", JSONObject().put("gcode", gcode).toString())
    fun autoLevel() = post("/api/printer/autolevel", "{}")

    fun homeAll() = sendGcode("G28")
    fun homeAxis(axis: String) = sendGcode("G28 $axis")
    fun jog(dx: Int = 0, dy: Int = 0, dz: Int = 0, feed: Int = 3000) =
        sendGcode("G91\nG0 X$dx Y$dy Z$dz F$feed\nG90")
    fun setNozzleTemp(celsius: Int) = sendGcode("M104 S$celsius")
    fun setBedTemp(celsius: Int) = sendGcode("M140 S$celsius")
    fun setFan(percent: Int) = sendGcode("M106 S${percent * 255 / 100}")
    fun setSpeedPercent(pct: Int) = sendGcode("M220 S$pct")
    fun setFlowPercent(pct: Int) = sendGcode("M221 S$pct")

    /** Upload a gcode file; set startPrint=true to auto-start printing after transfer. */
    fun uploadGcode(file: File, filename: String, startPrint: Boolean = false): Boolean {
        return try {
            val mime = "application/octet-stream".toMediaType()
            val body = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("file", filename, file.asRequestBody(mime))
                .addFormDataPart("path", "/")
                .addFormDataPart("print", if (startPrint) "true" else "false")
                .build()
            val req = Request.Builder().url("http://127.0.0.1:4470/api/files/local").post(body).build()
            client.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
                .newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) { false }
    }

    /** GET /api/filaments → raw JSON array of profiles. */
    fun filamentProfiles(): String? {
        return try {
            val req = Request.Builder().url("http://127.0.0.1:4470/api/filaments").build()
            client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()
                .newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
        } catch (e: Exception) { null }
    }
}
