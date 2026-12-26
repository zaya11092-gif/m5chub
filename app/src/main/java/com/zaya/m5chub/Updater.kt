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
        // fast retry loop: cheap when up-to-date (one API call), but installs a
        // print-deferred update within ~30 min of the print ending
        wm.enqueueUniquePeriodicWork(
            "m5chub-update-retry",
            ExistingPeriodicWorkPolicy.KEEP,
            androidx.work.PeriodicWorkRequestBuilder<UpdateWorker>(30, TimeUnit.MINUTES).build())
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
            val updatesDir = File(context.filesDir, "updates").apply { mkdirs() }
            val dest = File(updatesDir, "update-${versionCode}.apk")
            val complete = dest.exists() && dest.length() == apkSize && apkSize > 0
            if (!complete) {
                // resume-friendly download: fetch to a temp file, then move into place
                val tmp = File(updatesDir, "update-${versionCode}.part")
                val dl = okhttp3.Request.Builder().url(apkUrl).build()
                client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
                    .newCall(dl).execute().use { r ->
                        if (!r.isSuccessful) return@withContext "apk download failed (HTTP ${r.code})"
                        tmp.outputStream().use { o -> r.body!!.byteStream().copyTo(o) }
                    }
                if (tmp.length() != apkSize) {
                    tmp.delete()
                    return@withContext "apk download incomplete (${tmp.length()}/$apkSize bytes) — will retry"
                }
                tmp.renameTo(dest)
            }
            pruneOldUpdates(updatesDir, keep = 2) // newest pending + previous for rollback
            // never interrupt an active or paused print — the update waits for the
            // periodic retry worker; already-downloaded APK is reused next time
            if (com.zaya.m5chub.data.PrinterRepo.printingNow) {
                return@withContext "print in progress — update v$versionCode saved, installs after it ends"
            }
            // one-time gate: without the "install unknown apps" grant, commit() fails
            // silently — send the user to the toggle instead
            if (!context.packageManager.canRequestPackageInstalls()) {
                val grant = android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:com.zaya.m5chub"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(grant)
                return@withContext "grant 'Install unknown apps' for M5C Hub, then tap Check now"
            }
            queueInstall(context, dest)
            if (complete) "pending update v$versionCode — confirm to install"
            else "update v$versionCode downloaded (${apkSize / 1e6} MB) — confirm to install"
        } catch (e: Exception) {
            "update check failed: ${e.message}"
        }
    }

    /**
     * Keep only the newest [keep] APKs (pending install + previous for rollback);
     * older versions are deleted.
     */
    private fun pruneOldUpdates(dir: File, keep: Int) {
        val apks = dir.listFiles { f -> f.name.startsWith("update-") && f.extension == "apk" }
            ?.sortedByDescending { f -> f.name.removePrefix("update-").removeSuffix(".apk").toIntOrNull() ?: 0 }
            ?: return
        for (f in apks.drop(keep)) {
            runCatching { f.delete() }
            android.util.Log.i("Updater", "pruned old update ${f.name}")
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
        val intent = android.content.Intent(context, UpdateStatusReceiver::class.java)
        // MUST be mutable: the system writes EXTRA_STATUS into this PendingIntent
        val pending = android.app.PendingIntent.getBroadcast(
            context, 0, intent,
            android.app.PendingIntent.FLAG_MUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        session.commit(pending.intentSender)
        session.close()
    }
}

/**
 * Receives install-session status. When the system needs user action, the real
 * confirmation dialog (or "install unknown apps" grant screen) arrives as
 * EXTRA_INTENT — start it on top of the app.
 */
class UpdateStatusReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = @Suppress("DEPRECATION")
                intent.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)
                confirm?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                android.util.Log.i("Updater", "user action needed — launching confirm dialog")
                confirm?.let { context.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS ->
                android.util.Log.i("Updater", "update applied")
            else ->
                android.util.Log.e("Updater", "install failed: status=$status " +
                    intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
        }
    }
}

class UpdateWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Updater.checkNow(applicationContext)
        return Result.success()
    }
}
