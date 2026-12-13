package dev.idebugger.bridge

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 2.3.39: last-crash log for diagnostics.
 *
 * A crash used to leave nothing behind: the app force-stopped and
 * the only description possible was "it crashed at 100%". Now an
 * uncaught-exception handler installed at process start (see
 * BridgeApplication) writes the crash — time, app version, device,
 * thread, and the full stack trace with causes — to a file in
 * internal storage before handing over to the system's handler, so
 * the app still crashes exactly as before, but the next launch can
 * show what happened in Settings > Diagnostics.
 *
 * The handler covers every thread: main, IO, download, service.
 * It never swallows the crash and never throws itself; a failure
 * to write the log must not change how the crash plays out.
 */
object CrashLog {

    private const val FILE_NAME = "last-crash.txt"
    private val installed = AtomicBoolean(false)
    private val handling = AtomicBoolean(false)

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // A crash inside the crash handler must not loop.
            if (handling.compareAndSet(false, true)) {
                try {
                    val report = formatReport(
                        timeMs = System.currentTimeMillis(),
                        appVersion = appVersion(appContext),
                        device = "${Build.MANUFACTURER} ${Build.MODEL}",
                        androidVersion = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                        threadName = thread.name,
                        error = error
                    )
                    // Synchronous write: the process is about to die.
                    File(appContext.filesDir, FILE_NAME).writeText(report)
                } catch (_: Throwable) {
                    // Diagnostics must never make a crash worse.
                }
            }
            // The crash still crashes, exactly as it would have
            // without us: the system handler shows the dialog and
            // kills the process.
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /** The last recorded crash report, or null if none. */
    fun read(context: Context): String? {
        return try {
            val file = File(context.filesDir, FILE_NAME)
            if (file.exists()) file.readText().ifBlank { null } else null
        } catch (_: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        try {
            File(context.filesDir, FILE_NAME).delete()
        } catch (_: Exception) {
        }
    }

    /**
     * The report text. Pure formatting, no Android calls, so it is
     * unit-testable. The first lines are the summary Settings
     * shows collapsed; the full stack trace follows.
     */
    fun formatReport(
        timeMs: Long,
        appVersion: String,
        device: String,
        androidVersion: String,
        threadName: String,
        error: Throwable
    ): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timeMs))
        val stack = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        return buildString {
            appendLine("Time: $time")
            appendLine("App: Bridge $appVersion")
            appendLine("Device: $device")
            appendLine("Android: $androidVersion")
            appendLine("Thread: $threadName")
            appendLine("Crash: ${error.javaClass.name}: ${error.message ?: ""}")
            appendLine()
            append(stack)
        }
    }

    private fun appVersion(context: Context): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName} ($code)"
        } catch (_: Exception) {
            "Unknown"
        }
    }
}
