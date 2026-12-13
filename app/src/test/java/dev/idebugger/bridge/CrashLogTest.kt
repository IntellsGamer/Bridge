package dev.idebugger.bridge

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2.3.39: the crash report Settings shows. The summary lines come
 * first (time, version, device, thread, exception), then the full
 * stack trace with causes, so a crash can be reported exactly
 * instead of from memory.
 */
class CrashLogTest {

    @Test
    fun reportHasSummaryAndStackTrace() {
        val cause = IllegalStateException("deque corrupted")
        val error = RuntimeException("receiver died at 100%", cause)
        val report = CrashLog.formatReport(
            timeMs = 1_797_000_000_000L,
            appVersion = "2.3.39 (141)",
            device = "samsung SM-T295",
            androidVersion = "13 (API 33)",
            threadName = "DefaultDispatcher-worker-3",
            error = error
        )
        assertTrue(report.contains("Time: "))
        assertTrue(report.contains("App: Bridge 2.3.39 (141)"))
        assertTrue(report.contains("Device: samsung SM-T295"))
        assertTrue(report.contains("Android: 13 (API 33)"))
        assertTrue(report.contains("Thread: DefaultDispatcher-worker-3"))
        assertTrue(
            report.contains(
                "Crash: java.lang.RuntimeException: receiver died at 100%"
            )
        )
        // Full stack trace, including the cause chain.
        assertTrue(report.contains("Caused by: java.lang.IllegalStateException: deque corrupted"))
        assertTrue(report.contains("CrashLogTest"))
    }
}
