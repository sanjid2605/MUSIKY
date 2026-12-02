package com.musiky.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.net.URL
import java.net.HttpURLConnection

object AppUpdates {
    private const val CHANNEL = "musiky_updates"
    private const val RELEASE_API = "https://api.github.com/repos/sanjid2605/MUSIKY/releases/latest"
    private const val RELEASE_PAGE = "https://github.com/sanjid2605/MUSIKY/releases/latest"
    data class Release(val code: Long, val name: String, val url: String)
    private fun prefs(context: Context) = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    @Synchronized fun check(context: Context, force: Boolean = false): Release? {
        val p = prefs(context)
        if (!force && System.currentTimeMillis() - p.getLong("checked", 0) < 6 * 60 * 60 * 1000L) {
            return cached(context)
        }
        p.edit().putLong("checked", System.currentTimeMillis()).apply()
        return try {
            val connection = URL(RELEASE_API).openConnection() as HttpURLConnection
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "MUSIKY-Android")
            try {
                if (connection.responseCode != 200) return cached(context)
                val release = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                val code = Regex("^build-([0-9]+)$").matchEntire(release.optString("tag_name"))?.groupValues?.get(1)?.toLongOrNull()
                    ?: return cached(context)
                val assets = release.getJSONArray("assets")
                val hasApk = (0 until assets.length()).any { assets.getJSONObject(it).optString("name") == "MUSIKY.apk" }
                if (!hasApk || release.optBoolean("prerelease") || release.optBoolean("draft")) return cached(context)
                p.edit().putLong("checked", System.currentTimeMillis()).putLong("code", code)
                    .putString("name", release.optString("name").ifBlank { "Build $code" }).apply()
                cached(context)
            } finally { connection.disconnect() }
        } catch (_: Exception) { cached(context) }
    }
    private fun cached(context: Context): Release? {
        val p = prefs(context)
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val installed = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        val code = p.getLong("code", 0)
        return if (code > installed) Release(code, p.getString("name", "New version") ?: "New version", RELEASE_PAGE) else null
    }
    fun notify(context: Context, release: Release) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        if (!manager.areNotificationsEnabled() || prefs(context).getLong("notified", 0) == release.code) return
        val intent = PendingIntent.getActivity(context, 51, Intent(Intent.ACTION_VIEW, Uri.parse(release.url)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            manager.notify(51, Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle("MUSIKY update available")
                .setContentText(release.name + " — tap to download").setContentIntent(intent).setAutoCancel(true).build())
            prefs(context).edit().putLong("notified", release.code).apply()
        } catch (_: SecurityException) {}
    }
    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(51) == null) scheduler.schedule(JobInfo.Builder(51, ComponentName(context, UpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).setPeriodic(24 * 60 * 60 * 1000L).build())
    }
}
class UpdateJob : JobService() {
    @Volatile private var stopped = false
    override fun onStartJob(params: JobParameters): Boolean {
        stopped = false
        Thread {
            val release = AppUpdates.check(applicationContext)
            if (!stopped) {
                if (release != null) AppUpdates.notify(applicationContext, release)
                jobFinished(params, false)
            }
        }.start()
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { stopped = true; return true }
}
