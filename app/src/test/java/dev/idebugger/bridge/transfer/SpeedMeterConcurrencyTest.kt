package dev.idebugger.bridge.transfer

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2.3.38: the receiver force-stopped at 100% when several files
 * landed together while new ones ramped up. Up to 3 downloads
 * report progress from their own threads, and at 100% the
 * once-a-second throttle is bypassed, so all of them called
 * SpeedMeter.add() at the same moment on a plain ArrayDeque.
 * Concurrent addLast/removeFirst corrupts the deque and throws.
 * This hammers one meter from many threads the same way and
 * asserts nothing throws and the reading stays sane.
 */
class SpeedMeterConcurrencyTest {

    @Test
    fun concurrentAddsDoNotThrow() {
        val meter = SpeedMeter()
        val failure = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(1)
        val threads = (0 until 8).map { t ->
            thread {
                try {
                    start.await()
                    var bytes = 0L
                    for (i in 0 until 20_000) {
                        bytes += 4096
                        val now = System.currentTimeMillis()
                        meter.add(now, bytes + t)
                        meter.bytesPerSecond(now)
                    }
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                }
            }
        }
        start.countDown()
        threads.forEach { it.join() }
        assertNull("concurrent SpeedMeter use threw: ${failure.get()}", failure.get())
        assertTrue(meter.bytesPerSecond(System.currentTimeMillis()) >= 0.0)
    }
}
