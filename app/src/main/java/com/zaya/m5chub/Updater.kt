package com.zaya.m5chub

import android.content.Context
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Daily background update check against the GitHub "nightly" release.
 * If version.json on the release has a higher versionCode, the APK is
 * downloaded and queued through PackageInstaller (a one-tap system
 * confirmation appears; the app then updates itself).
 */
object Updater {

    const val REPO = "zaya11092-gif/m5chub"
    private const val RELEASE = "nightly"

    fun schedule(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniquePeriodicWork(
            "m5chub-update-check",
            ExistingPeriodicWorkPolicy.KEEP,
            androidx.work.PeriodicWorkRequestBuilder<UpdateWorker>(1, TimeUnit.DAYS).build())
    }

    /** Returns a status string for the UI. */
    suspend fun checkNow(context: Context): String = withContext(Dispatchers.IO) {
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS).build()
            val req = okhttp3.Request.Builder()
                .url("https://api.github.com/repos/$REPO/releases/tags/$RELEASE")
                .header("Accept", "application/vnd.github+json").build()
            val body = client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@withContext "release check failed (HTTP ${r.code})"
                r.body!!.string()
            }
            val rel = JSONObject(body)
            val assets = rel.optJSONArray("assets") ?: return@withContext "no release assets"
            var versionCode = -1
            var apkUrl: String? = null
            var apkSize = 0L
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                when (a.optString("name")) {
                    "version.json" -> {
                        val v = JSONObject(
                            okhttp3.Request.Builder().url(a.getString("browser_download_url")).build()
                            .let { client.newCall(it).execute().use { r -> if (r.isSuccessful) r.body!!.string() else "{}" } })
                        versionCode = v.optInt("versionCode", -1)
                    }
                    "app-debug.apk" -> { apkUrl = a.getString("browser_download_url"); apkSize = a.getLong("size") }
                }
            }
            val current = AppPrefs.versionCode(context)
            if (versionCode <= current) return@withContext "up to date (v$versionCode)"
            if (apkUrl == null) return@withContext "release has no APK"
            val dest = File(context.cacheDir, "update-${versionCode}.apk")
            val dl = okhttp3.Request.Builder().url(apkUrl).build()
            client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
                .newCall(dl).execute().use { r ->
                    if (!r.isSuccessful) return@withContext "apk download failed (HTTP ${r.code})"
                    dest.outputStream().use { o -> r.body!!.byteStream().copyTo(o) }
                }
            queueInstall(context, dest)
            "update v$versionCode downloaded (${apkSize / 1e6} MB) — confirm to install"
        } catch (e: Exception) {
            "update check failed: ${e.message}"
        }
    }

    /** Queues the APK through PackageInstaller; a system confirm dialog appears. */
    private fun queueInstall(context: Context, apk: File) {
        val pi = context.packageManager.packageInstaller
        val sessionId = pi.createSession(
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        val session = pi.openSession(sessionId)
        session.openWrite("update.apk", 0, apk.length()).use { out ->
            apk.inputStream().use { it.copyTo(out) }
            session.fsync(out)
        }
        val intent = android.content.Intent(context, MainActivity::class.java)
        val pending = android.app.PendingIntent.getActivity(
            context, 0, intent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        session.commit(pending.intentSender)
        session.close()
    }
}

class UpdateWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Updater.checkNow(applicationContext)
        return Result.success()
    }
}
