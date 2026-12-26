package ru.gmadmin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.json.JSONObject

/** Уведомление о новой версии: одно на каждый релиз. */
object Updates {
    fun schedule(c: Context) {
        val js = c.getSystemService(Context.JOB_SCHEDULER_SERVICE) as android.app.job.JobScheduler
        if (js.getPendingJob(78) != null) return
        js.schedule(android.app.job.JobInfo.Builder(78, android.content.ComponentName(c, UpdateJob::class.java))
            .setRequiredNetworkType(android.app.job.JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(15 * 60 * 1000L).setPersisted(true).build())
    }

    @Suppress("DEPRECATION")
    fun notifyIfNew(c: Context, done: () -> Unit = {}) {
        val repo = c.getString(R.string.update_repo)
        if (repo.isEmpty()) { done(); return }
        Thread {
            try {
                val con = java.net.URL("https://api.github.com/repos/$repo/releases/latest").openConnection()
                con.connectTimeout = 7000; con.readTimeout = 7000
                con.setRequestProperty("User-Agent", "GMAdminHelper-Android")
                val code = JSONObject(con.getInputStream().bufferedReader().use { it.readText() }).getString("tag_name").removePrefix("v").toInt()
                val mine = c.packageManager.getPackageInfo(c.packageName, 0).versionCode
                if (code <= mine || Cfg.get(c, "notified") == code.toString()) return@Thread
                val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (!nm.areNotificationsEnabled()) return@Thread
                nm.createNotificationChannel(NotificationChannel("updates", "Обновления", NotificationManager.IMPORTANCE_HIGH))
                val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
                nm.notify(77, Notification.Builder(c, "updates")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Дружок, вышло обновление, скачивайся!")
                    .setContentText("Нажми, чтобы открыть приложение.")
                    .setContentIntent(open).setAutoCancel(true).build())
                Cfg.set(c, "notified", code.toString())
            } catch (e: Exception) { } finally { done() }
        }.start()
    }
}
