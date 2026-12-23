package com.zaya.m5chub

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.zaya.m5chub.camera.CameraEngine
import com.zaya.m5chub.camera.WebcamServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * Foreground service that runs the vendored ankerctl webserver via Chaquopy,
 * and (when enabled + permitted) keeps the camera bound so the phone can act
 * as a LAN webcam for ankerctl instances running on other machines.
 */
class BackendService : Service() {

    companion object {
        /** App-wide camera engine singleton lives in CameraEngine itself. */
    }

    /** Minimal LifecycleOwner so CameraX can bind from a Service context. */
    private class ServiceLifecycle : LifecycleOwner {
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private val camLifecycle = ServiceLifecycle()
    private var webcamServer: WebcamServer? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        CoroutineScope(Dispatchers.Default).launch {
            try { startBackend() } catch (t: Throwable) {
                android.util.Log.e("BackendService", "backend start failed", t)
            }
            try { startWebcam() } catch (t: Throwable) {
                android.util.Log.e("BackendService", "webcam start failed", t)
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel("backend", "Printer backend", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
        val notif = NotificationCompat.Builder(this, "backend")
            .setContentTitle("M5C Hub backend running")
            .setContentText("ankerctl serving on port 4470 — PrusaSlicer can connect")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
        val camOk = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val type = if (camOk && AppPrefs.cameraStream)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notif, type)
        } else {
            startForeground(1, notif)
        }
    }

    private fun startBackend() {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }
        val py = Python.getInstance()
        // copy bootstrap config from assets once
        val dst = File(filesDir, "default_config.json")
        if (!dst.exists()) {
            assets.open("default_config.json").use { input ->
                dst.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val backend = py.getModule("backend_main")
        backend.callAttr("start_background", filesDir.absolutePath, "0.0.0.0", 4470L)
        // wait until the webserver answers
        val client = okhttp3.OkHttpClient()
        val req = okhttp3.Request.Builder().url("http://127.0.0.1:4470/api/health").build()
        repeat(60) {
            try {
                client.newCall(req).execute().use { r ->
                    if (r.isSuccessful) { NativeBridge.markReady(); return }
                }
            } catch (_: Exception) {}
            Thread.sleep(1000)
        }
    }

    private fun startWebcam() {
        if (!AppPrefs.cameraStream) {
            android.util.Log.i("BackendService", "camera stream disabled in settings")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            android.util.Log.i("BackendService", "camera permission not granted — no webcam stream")
            return
        }
        val engine = CameraEngine.get(this)
        // bind capture+analysis with no preview; survives the UI being closed
        engine.rebind(this, camLifecycle, view = null)
        engine.sweepOrphanCaptures()
        webcamServer = WebcamServer(engine).also { it.start() }
    }

    override fun onDestroy() {
        webcamServer?.stopServer()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
