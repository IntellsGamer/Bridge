package dev.idebugger.bridge.transfer

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2.3.1: the xxHash64 output must match the official test vectors
 * (seed 0), whichever implementation the factory picks — native on
 * a device with the .so, pure Java on one without. If the output
 * ever drifts, Android and Windows stop agreeing on hashes and
 * every file fails verification. The streaming test feeds the same
 * bytes in small chunks, so a buffering bug at the 32-byte stripe
 * boundary shows up.
 */
class XxHash64Test {
    @Test fun emptyMatchesVector() {
        assertEquals("ef46db3751d8e999", xxhashBytes(ByteArray(0)))
    }

    @Test fun singleByteMatchesVector() {
        assertEquals("d24ec4f1a98c6e5b", xxhashBytes("a".toByteArray()))
    }

    @Test fun threeBytesMatchVector() {
        assertEquals("44bc2cf5ad770999", xxhashBytes("abc".toByteArray()))
    }

    @Test fun streamingMatchesOneShotAcrossStripeBoundaries() {
        for (len in listOf(1, 4, 8, 15, 16, 31, 32, 33, 63, 64, 65, 100, 1000)) {
            val data = ByteArray(len) { i -> (i * 31 + 7).toByte() }
            val streaming = xxHashFactory.newStreamingHash64(0)
            var pos = 0
            while (pos < data.size) {
                val chunk = minOf(7, data.size - pos)
                streaming.update(data, pos, chunk)
                pos += chunk
            }
            assertEquals(
                "len=$len",
                xxhashBytes(data),
                "%016x".format(streaming.value)
            )
        }
    }
}
