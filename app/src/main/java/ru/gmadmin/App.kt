package ru.gmadmin

import android.app.Application
import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Запоминает падения и ошибки панели, чтобы их можно было прочитать в приложении (Запуск → Ошибки). */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        try { Inbox.init(this) } catch (e: Throwable) { Diag.log(this, "Inbox.init при запуске: " + Log.getStackTraceString(e)) }
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { Diag.log(this, "ПАДЕНИЕ " + t.name + ": " + Log.getStackTraceString(e)) } catch (x: Throwable) {}
            old?.uncaughtException(t, e)
        }
    }
}

object Diag {
    fun log(c: Context, s: String) {
        try {
            synchronized(this) {
                val p = c.getSharedPreferences("gmdata", Context.MODE_PRIVATE)
                val t = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(Date())
                val n = (p.getString("diag", "") + "\n[" + t + "] " + s).takeLast(60000)
                p.edit().putString("diag", n).commit()      // commit: при падении apply() не успеет записать
            }
        } catch (e: Throwable) {}
    }
    fun get(c: Context): String = try { c.getSharedPreferences("gmdata", Context.MODE_PRIVATE).getString("diag", "").orEmpty().trim() } catch (e: Throwable) { "Не удалось прочитать журнал: " + Log.getStackTraceString(e) }
    fun clear(c: Context) { try { c.getSharedPreferences("gmdata", Context.MODE_PRIVATE).edit().remove("diag").commit() } catch (_: Throwable) {} }
}
