package io.github.anyims.util

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

object AnyImsLog {
    private const val TAG = "AnyIMS"
    private const val MAX_LINES = 600
    private const val MAX_FILE_BYTES = 256 * 1024L // 256 KB rotation cap

    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val listeners = CopyOnWriteArraySet<(String) -> Unit>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // Dedicated single-thread async writer so IMS/Binder threads never block on disk I/O
    private val diskWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AnyIMS-LogIO").apply { isDaemon = true }
    }

    @Volatile
    private var logFile: File? = null

    fun init(context: Context) {
        if (logFile != null) return
        try {
            val deCtx = context.createDeviceProtectedStorageContext()
            val dir = deCtx.filesDir
            if (!dir.exists()) dir.mkdirs()
            logFile = File(dir, "anyims_poc1.log")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to init DE log file: ${t.message}")
        }
    }

    fun i(component: String, msg: String) = append("I", component, msg, null)
    fun w(component: String, msg: String) = append("W", component, msg, null)
    fun e(component: String, msg: String, t: Throwable? = null) = append("E", component, msg, t)

    private fun append(level: String, component: String, msg: String, t: Throwable?) {
        val fullMsg = if (t != null) "$msg | ${t.javaClass.simpleName}: ${t.message}" else msg
        when (level) {
            "E" -> Log.e("$TAG/$component", fullMsg, t)
            "W" -> Log.w("$TAG/$component", fullMsg)
            else -> Log.i("$TAG/$component", fullMsg)
        }
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "$ts [$level/$component] $fullMsg"
        synchronized(lock) {
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast(line)
        }
        val target = logFile
        if (target != null) {
            diskWriter.execute {
                try {
                    if (target.exists() && target.length() >= MAX_FILE_BYTES) {
                        val backup = File(target.parentFile, "${target.name}.1")
                        if (backup.exists()) backup.delete()
                        target.renameTo(backup)
                    }
                    target.appendText("$line\n")
                } catch (_: Throwable) {
                }
            }
        }
        for (l in listeners) {
            try {
                l(line)
            } catch (_: Throwable) {
            }
        }
    }

    fun snapshot(): String = synchronized(lock) { lines.joinToString("\n") }

    fun snapshotLines(): List<String> = synchronized(lock) { lines.toList() }

    fun lineCount(): Int = synchronized(lock) { lines.size }

    fun getLogFilePath(): String? = logFile?.absolutePath

    fun clear() {
        synchronized(lock) {
            lines.clear()
        }
        val target = logFile
        if (target != null) {
            diskWriter.execute {
                try {
                    target.writeText("")
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun addListener(l: (String) -> Unit) = listeners.add(l)
    fun removeListener(l: (String) -> Unit) = listeners.remove(l)
}
