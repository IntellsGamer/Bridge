package dev.idebugger.bridge.transfer

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 1.0.28: install a received .apk or .apks ourselves, with the
 * PackageInstaller session API, instead of handing the file to a
 * third-party installer with ACTION_VIEW. A single .apk goes in as
 * one write; a .apks is a zip of the base APK plus its splits, and
 * every .apk entry is written into the same session, so the whole
 * app lands in one atomic install. The result comes back through a
 * one-shot BroadcastReceiver; the caller gets (success, message)
 * on the main thread.
 *
 * Installing needs "Install unknown apps" allowed for Bridge
 * (Settings > Apps > Special app access). When it is not allowed,
 * the callback reports success=false with [RESULT_UNKNOWN_APPS],
 * and the caller should send the user to that Settings page.
 */
object ApkInstaller {
    const val ACTION_INSTALL_RESULT = "dev.idebugger.bridge.INSTALL_RESULT"
    const val RESULT_UNKNOWN_APPS = "unknown_apps_not_allowed"

    // Lazy, so loading the class does not touch android.os.Handler:
    // the pure helpers (isInstallableFile, buildApksFile) must stay
    // runnable in a plain JVM unit test, where no Android runtime
    // exists. The handler is only created when an install actually
    // runs, on a real device.
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    fun isInstallableFile(name: String): Boolean =
        name.endsWith(".apk", ignoreCase = true) ||
            name.endsWith(".apks", ignoreCase = true)

    /**
     * The Install button's one call: install [file] and tell the
     * user what happened. When Bridge is not yet allowed to install
     * unknown apps, it says so and opens that Settings page instead
     * of failing silently. The result callback runs on the main
     * thread, so toasts are safe here.
     */
    fun installWithPrompt(context: Context, file: File) {
        if (!file.exists()) {
            Toast.makeText(context, "File no longer there", Toast.LENGTH_SHORT).show()
            return
        }
        installAppFile(context, file) { ok, msg ->
            when {
                msg == RESULT_UNKNOWN_APPS -> {
                    Toast.makeText(
                        context,
                        "Allow Bridge to install apps first",
                        Toast.LENGTH_LONG
                    ).show()
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES
                    ).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                }
                ok -> Toast.makeText(context, "Installed", Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(
                    context,
                    "Install failed: ${msg ?: "unknown error"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * Package the APKs of one app (base + splits) into a single
     * .apks file: a plain zip of the APKs, the SAI-style container.
     * Returns the written file in [outDir], named "<label>.apks".
     * Pure file work, so it is unit-testable; callers run it off
     * the main thread for a big app.
     */
    fun buildApksFile(label: String, apkPaths: List<String>, outDir: File): File {
        require(apkPaths.isNotEmpty()) { "no APKs to package" }
        val outFile = File(outDir, sanitizeFolderName(label) + ".apks")
        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            for (path in apkPaths) {
                val f = File(path)
                if (!f.exists()) continue
                zos.putNextEntry(ZipEntry(f.name))
                f.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return outFile
    }

    /** The APK paths of one installed app: base plus its splits. */
    fun apkPathsFor(context: Context, packageName: String): List<String> {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        val paths = mutableListOf(info.sourceDir)
        info.splitSourceDirs?.let { paths.addAll(it) }
        return paths
    }

    fun installAppFile(context: Context, file: File, onResult: (Boolean, String?) -> Unit) {
        val postResult: (Boolean, String?) -> Unit = { ok, msg ->
            mainHandler.post { onResult(ok, msg) }
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            postResult(false, RESULT_UNKNOWN_APPS)
            return
        }
        Thread {
            try {
                val installer = context.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL
                )
                val sessionId = installer.createSession(params)
                val session = installer.openSession(sessionId)
                var committed = false
                var resultReceiver: BroadcastReceiver? = null
                val timeoutRef = arrayOfNulls<Runnable>(1)
                try {
                    if (file.name.endsWith(".apks", ignoreCase = true)) {
                        ZipFile(file).use { zip ->
                            val all = zip.entries().toList()
                            val entries = all
                                .filter { it.name.endsWith(".apk", ignoreCase = true) }
                            val dupes = entries.groupBy {
                                it.name.substringAfterLast('/').lowercase()
                            }.any { it.value.size > 1 }
                            if (all.size > 64 || dupes) {
                                try { session.abandon() } catch (_: Exception) { }
                                postResult(false, "Bad .apks file")
                                return@Thread
                            }
                            // 2.3.45: zip-bomb caps + abandon the
                            // session instead of leaking it.
                            if (entries.isEmpty() || entries.size > 64 ||
                                entries.sumOf { it.size.coerceAtLeast(0) } > 2L * 1024 * 1024 * 1024
                            ) {
                                try { session.abandon() } catch (_: Exception) { }
                                postResult(false, "No usable APKs inside this .apks file")
                                return@Thread
                            }
                            for (entry in entries) {
                                session.openWrite(entry.name.substringAfterLast('/'), 0, entry.size).use { out ->
                                    zip.getInputStream(entry).use { input ->
                                        // Bounded copy: declared zip
                                        // size can lie.
                                        val buf = ByteArray(256 * 1024)
                                        var copied = 0L
                                        while (true) {
                                            val n = input.read(buf)
                                            if (n == -1) break
                                            copied += n
                                            if (copied > entry.size.coerceAtLeast(0) + 1024 * 1024) {
                                                throw Exception("APK entry larger than declared")
                                            }
                                            out.write(buf, 0, n)
                                        }
                                    }
                                    session.fsync(out)
                                }
                            }
                        }
                    } else {
                        session.openWrite(file.name, 0, file.length()).use { out ->
                            FileInputStream(file).use { it.copyTo(out) }
                            session.fsync(out)
                        }
                    }
                    // 1.0.29: the status intent MUST be explicit.
                    // On Android 14+ (target SDK 34) a mutable
                    // PendingIntent with an implicit intent is
                    // disallowed: getBroadcast() throws
                    // "Targeting U+ (version 34 and above)
                    // disallows creating a PendingIntent with an
                    // implicit Intent", the session is never
                    // committed, and the install fails. setPackage
                    // makes it explicit (and only our own receiver
                    // can get it), while FLAG_MUTABLE stays so the
                    // system can still write EXTRA_STATUS back.
                    val intent = Intent(ACTION_INSTALL_RESULT).apply {
                        setPackage(context.packageName)
                        putExtra("bridge_session", sessionId)
                        data = android.net.Uri.parse("bridge://install/$sessionId")
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            PendingIntent.FLAG_MUTABLE
                        } else {
                            0
                        }
                    val pending = PendingIntent.getBroadcast(
                        context, sessionId, intent, flags
                    )
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(c: Context, i: Intent) {
                            // 2.3.73: ignore results for other
                            // concurrent install sessions.
                            val sid = i.getIntExtra(
                                PackageInstaller.EXTRA_SESSION_ID, -1
                            )
                            if (sid != sessionId) return
                            val status = i.getIntExtra(
                                PackageInstaller.EXTRA_STATUS,
                                PackageInstaller.STATUS_FAILURE
                            )
                            // 2.2.11: the system may need the user to
                            // confirm the install first
                            // (STATUS_PENDING_USER_ACTION). That is not
                            // a failure: launch the confirmation
                            // activity from EXTRA_INTENT and keep
                            // waiting — the final result comes back
                            // through this same receiver. The old code
                            // treated the first callback as terminal,
                            // unregistered, and reported "unknown
                            // error" because the message is null for
                            // this status, and the confirmation screen
                            // never appeared, so the install never ran.
                            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                                @Suppress("DEPRECATION")
                                val confirmIntent =
                                    i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                                if (confirmIntent != null) {
                                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    try {
                                        c.startActivity(confirmIntent)
                                    } catch (e: Exception) {
                                        finish(
                                            false,
                                            "Could not show install confirmation: ${e.message}"
                                        )
                                    }
                                } else {
                                    finish(
                                        false,
                                        "Install needs confirmation but the system gave no confirmation screen"
                                    )
                                }
                                return
                            }
                            val msg = i.getStringExtra(
                                PackageInstaller.EXTRA_STATUS_MESSAGE
                            )
                            finish(
                                status == PackageInstaller.STATUS_SUCCESS,
                                // A real failure with no message from
                                // the system now names its status code
                                // instead of "unknown error".
                                msg ?: "Install failed (status=$status)"
                            )
                        }

                        private fun finish(ok: Boolean, msg: String?) {
                            timeoutRef[0]?.let { mainHandler.removeCallbacks(it) }
                            try {
                                context.unregisterReceiver(this)
                            } catch (_: Exception) {
                            }
                            postResult(ok, msg)
                        }
                    }
                    // 2.3.70: not-exported on every API level; the
                    // pre-33 default let any app fake install
                    // success with a spoofed broadcast.
                    resultReceiver = receiver
                    androidx.core.content.ContextCompat.registerReceiver(
                        context,
                        receiver,
                        IntentFilter(ACTION_INSTALL_RESULT),
                        androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
                    )
                    // 2.3.75: if the system never reports (OEM
                    // quirks), unregister instead of leaking.
                    val timeoutRunnable = Runnable {
                        try {
                            context.unregisterReceiver(receiver)
                            postResult(false, "Install timed out waiting for the system")
                        } catch (_: Exception) { }
                    }
                    timeoutRef[0] = timeoutRunnable
                    mainHandler.postDelayed(timeoutRunnable, 10 * 60 * 1000L)
                    session.commit(pending.intentSender)
                    committed = true
                } catch (e: Exception) {
                    if (!committed) {
                        try { session.abandon() } catch (_: Exception) { }
                        resultReceiver?.let {
                            try { context.unregisterReceiver(it) } catch (_: Exception) { }
                        }
                    }
                    throw e
                } finally {
                    session.close()
                }
            } catch (e: Exception) {
                postResult(false, e.message)
            }
        }.start()
    }
}
