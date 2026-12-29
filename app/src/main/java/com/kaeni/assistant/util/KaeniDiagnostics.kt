package com.kaeni.assistant.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local-only diagnostic ring log (0.12.4). Events only: no user
 * speech text, no keys, nothing leaves the phone. Exists so any
 * future silence has a written reason the user can read or copy.
 */
object KaeniDiagnostics {
    private const val MAX_BYTES = 256 * 1024
    @Volatile private var logFile: File? = null
    private val lock = Any()

    fun init(context: Context) {
        if (logFile != null) return
        synchronized(lock) {
            if (logFile == null) {
                val dir = File(context.applicationContext.filesDir, "diagnostics")
                runCatching { dir.mkdirs() }
                logFile = File(dir, "kaeni-events.log")
            }
        }
    }

    fun log(event: String, detail: String = "") {
        val file = logFile ?: return
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val line = if (detail.isBlank()) "$stamp $event\n"
            else "$stamp $event: ${detail.take(300)}\n"
        synchronized(lock) {
            runCatching {
                if (file.exists() && file.length() > MAX_BYTES) {
                    val tail = file.readText().takeLast(MAX_BYTES / 2)
                    file.writeText(tail.substringAfter('\n', tail))
                }
                file.appendText(line)
            }
        }
    }

    fun logError(event: String, error: Throwable) {
        log(event, "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
    }

    fun readTail(maxChars: Int = 6000): String {
        val file = logFile ?: return "لسه مفيش سجل أخطاء."
        return runCatching {
            if (!file.exists() || file.length() == 0L) "لسه مفيش أحداث مسجلة."
            else file.readText().takeLast(maxChars)
        }.getOrDefault("معرفتش أقرا سجل الأخطاء.")
    }

    fun clear() {
        synchronized(lock) { runCatching { logFile?.writeText("") } }
    }
}
