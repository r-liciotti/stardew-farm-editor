package com.rliciotti.stardewfarmeditor

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLogger {
    private const val MAX_LINES = 250
    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private var logFile: File? = null
    private var crashFlagFile: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            val dir = context.filesDir
            logFile = File(dir, "app_debug.log")
            crashFlagFile = File(dir, "last_crash.flag")
            // Carica eventuali log della sessione precedente (incluso eventuale crash!)
            logFile?.let { f ->
                if (f.exists()) {
                    try {
                        f.readLines().takeLast(MAX_LINES - 10).forEach { lines.addLast(it) }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        log("APP", "=== Avvio StardewFarmEditor · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) ===")
    }

    fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                log("CRASH", "Thread=${thread.name}\n$sw")
                crashFlagFile?.writeText(System.currentTimeMillis().toString())
            } catch (_: Exception) {
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    fun log(tag: String, message: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val entry = "[$ts][$tag] $message"
        synchronized(lock) {
            for (l in entry.lines()) {
                lines.addLast(l)
                while (lines.size > MAX_LINES) lines.removeFirst()
            }
            try {
                logFile?.writeText(lines.joinToString("\n"))
            } catch (_: Exception) {
            }
        }
    }

    fun logError(tag: String, contextMsg: String, t: Throwable) {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        val shortStack = sw.toString().lines().take(8).joinToString("\n")
        log(tag, "$contextMsg: ${t.javaClass.simpleName}: ${t.message}\n$shortStack")
    }

    fun getLogsText(): String {
        synchronized(lock) {
            return if (lines.isEmpty()) "(Nessun log registrato)" else lines.joinToString("\n")
        }
    }

    fun hasCrashFlag(): Boolean {
        return crashFlagFile?.exists() == true
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
            try { logFile?.delete() } catch (_: Exception) {}
            try { crashFlagFile?.delete() } catch (_: Exception) {}
        }
    }
}
