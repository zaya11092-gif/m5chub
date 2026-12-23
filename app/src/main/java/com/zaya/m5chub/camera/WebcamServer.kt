package com.zaya.m5chub.camera

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tiny HTTP server exposing the phone camera on the LAN so ankerctl instances
 * and browsers on the network can use it as a webcam.
 *
 *   GET /webcam       → multipart/x-mixed-replace MJPEG stream (camera rate, ~15-25fps)
 *   GET /snapshot.jpg → latest single JPEG frame
 *
 * Runs from BackendService; frames come from CameraEngine.latestJpeg.
 */
class WebcamServer(
    private val engine: CameraEngine,
    private val port: Int = 4471,
) : Thread("webcam-server") {

    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null

    override fun start() {
        // onStartCommand can fire more than once; only ever bind one server
        if (!started.compareAndSet(false, true)) {
            android.util.Log.i("WebcamServer", "already running — skipping duplicate start")
            return
        }
        engine.streamRequested = true
        running.set(true)
        super.start()
    }

    fun stopServer() {
        running.set(false)
        engine.streamRequested = false
        runCatching { serverSocket?.close() }
    }

    override fun run() {
        try {
            serverSocket = ServerSocket(port, 16, InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)))
            android.util.Log.i("WebcamServer", "streaming on port $port")
            while (running.get()) {
                val client = try {
                    serverSocket!!.accept()
                } catch (e: SocketException) {
                    break // socket closed while stopping
                }
                if (!running.get()) { client.close(); break }
                Thread { handle(client) }.start()
            }
        } catch (e: Exception) {
            android.util.Log.e("WebcamServer", "server died", e)
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val requestLine = reader.readLine() ?: return
            // drain headers
            while (reader.readLine()?.isNotEmpty() == true) {}
            android.util.Log.i("WebcamServer", "req: $requestLine from ${sock.inetAddress.hostAddress}")

            val out = BufferedOutputStream(sock.getOutputStream())
            when {
                requestLine.startsWith("GET /webcam") -> streamMjpeg(out, sock)
                requestLine.startsWith("GET /snapshot") -> sendSnapshot(out)
                requestLine.startsWith("GET /timelapses") -> sendTimelapseList(out)
                requestLine.startsWith("GET /timelapse/") -> sendTimelapseVideo(requestLine, reader, out)
                requestLine.startsWith("GET ") -> sendStatus(out)
                else -> sendStatus(out)
            }
        } catch (_: Exception) {
            // client disconnects are normal for MJPEG consumers
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun streamMjpeg(out: java.io.OutputStream, sock: Socket) {
        out.write(
            ("HTTP/1.0 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.flush()
        var lastSeq = -1L
        while (running.get() && !sock.isClosed) {
            val seq = engine.frameSeq.get()
            if (seq != lastSeq) {
                val frame = engine.latestJpeg.get()
                if (frame != null) {
                    lastSeq = seq
                    out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n".toByteArray())
                    out.write(frame)
                    out.write("\r\n".toByteArray())
                    out.flush()
                }
            }
            Thread.sleep(15) // poll for new frames; camera rate (~15-25fps) is the ceiling
        }
    }

    private fun sendSnapshot(out: java.io.OutputStream) {
        val frame = engine.latestJpeg.get()
        if (frame == null) {
            out.write("HTTP/1.0 503 Service Unavailable\r\nContent-Type: text/plain\r\n\r\nno camera frame yet".toByteArray())
            out.flush()
            return
        }
        out.write("HTTP/1.0 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n".toByteArray())
        out.write(frame)
        out.flush()
    }

    private fun sendStatus(out: java.io.OutputStream) {
        val body = "M5C Hub webcam\n  /webcam       MJPEG stream\n  /snapshot.jpg still frame\n" +
            "  /timelapses   timelapse video list (JSON)\n  /timelapse/<name> timelapse video\n"
        out.write(("HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\n\r\n").toByteArray())
        out.write(body.toByteArray())
        out.flush()
    }

    // ================= timelapses stored on this phone =================

    private fun sendTimelapseList(out: java.io.OutputStream) {
        val videos = engine.timelapseRoot.listFiles { f -> f.extension == "mp4" }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                val d = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date(f.lastModified()))
                """{"filename":${org.json.JSONObject.quote(f.name)},""" +
                    """"size_bytes":${f.length()},"created_at":"$d"}"""
            } ?: emptyList()
        val body = """{"videos":[${videos.joinToString(",")}],"enabled":true}"""
        out.write("HTTP/1.0 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n".toByteArray())
        out.write(body.toByteArray())
        out.flush()
    }

    /** Streams a timelapse mp4; supports Range requests so <video> playback works. */
    private fun sendTimelapseVideo(requestLine: String, reader: BufferedReader, out: java.io.OutputStream) {
        val name = requestLine.removePrefix("GET /timelapse/").substringBefore(' ')
            .let { java.net.URLDecoder.decode(it, "UTF-8") }
        if (name.contains('/') || name.contains('\\') || name.contains("..")) {
            out.write("HTTP/1.0 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush(); return
        }
        val file = File(engine.timelapseRoot, name)
        if (!file.isFile) {
            out.write("HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush(); return
        }
        val len = file.length()
        // find Range header
        var rangeStart = 0L
        var rangeEnd = len - 1
        var isRange = false
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            val m = Regex("(?i)range:\\s*bytes=(\\d*)-(\\d*)").find(line)
            if (m != null) {
                isRange = true
                m.groupValues[1].toLongOrNull()?.let { rangeStart = it }
                m.groupValues[2].toLongOrNull()?.let { rangeEnd = it }
            }
        }
        if (rangeStart >= len) {
            out.write("HTTP/1.0 416 Range Not Satisfiable\r\nContent-Length: 0\r\n\r\n".toByteArray())
            out.flush(); return
        }
        rangeEnd = rangeEnd.coerceAtMost(len - 1)
        val status = if (isRange) "206 Partial Content" else "200 OK"
        out.write(("HTTP/1.1 $status\r\n" +
            "Content-Type: video/mp4\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Content-Range: bytes $rangeStart-$rangeEnd/$len\r\n" +
            "Content-Length: ${rangeEnd - rangeStart + 1}\r\n\r\n").toByteArray())
        java.io.FileInputStream(file).use { ins ->
            ins.skip(rangeStart)
            val buf = ByteArray(64 * 1024)
            var remaining = rangeEnd - rangeStart + 1
            while (remaining > 0) {
                val n = ins.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
        }
        out.flush()
    }
}
