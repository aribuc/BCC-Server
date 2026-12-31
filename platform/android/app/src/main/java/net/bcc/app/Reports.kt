package net.bcc.app

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONObject
import kotlin.concurrent.thread

/** Sends app errors/crashes to the server log (journalctl -u bcc-api), so problems can be fixed without a cable. */
object Reports {
    private fun version(c: Context) = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (e: Exception) { "?" }

    fun install(c: Context) {
        val prefs = c.getSharedPreferences("crash", Context.MODE_PRIVATE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            prefs.edit().putString("trace", "CRASH in ${t.name}\n" + Log.getStackTraceString(e)).commit()
            previous?.uncaughtException(t, e)
        }
        prefs.getString("trace", null)?.let { trace ->
            thread { if (post(c, trace)) prefs.edit().remove("trace").apply() }
        }
    }

    fun send(c: Context, where: String, e: Throwable) {
        thread { post(c, "ERROR in $where\n" + Log.getStackTraceString(e)) }
    }

    /** A note for the server log (no error), e.g. how the move to the new app went. [onSent] runs once it arrived. */
    fun info(c: Context, text: String, onSent: (() -> Unit)? = null) {
        thread { if (post(c, "INFO $text")) onSent?.invoke() }
    }

    private fun post(c: Context, text: String): Boolean = try {
        Api(c, null).postJson("/api/app/report", JSONObject().put("text", "BCC app ${version(c)} / Android ${Build.VERSION.RELEASE} / ${Build.MODEL}\n$text"))
        true
    } catch (e: Exception) {
        false
    }
}
