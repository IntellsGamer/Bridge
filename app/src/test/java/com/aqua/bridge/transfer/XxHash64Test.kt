package com.aqua.bridge.transfer

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2.3.1: the pure-Kotlin xxHash64. The vectors are the official
 * xxHash test vectors (seed 0); the streaming test feeds the same
 * bytes in 7-byte chunks, so a buffering bug at the 32-byte stripe
 * boundary shows up. If this implementation ever drifts from the
 * spec, Android and Windows stop agreeing on hashes and every
 * file fails verification.
 */
class XxHash64Test {
    @Test fun emptyMatchesVector() {
        assertEquals("ef46db3751d8e999", XxHash64.hash(ByteArray(0)).toXxHashHex())
    }

    @Test fun singleByteMatchesVector() {
        assertEquals("d24ec4f1a98c6e5b", XxHash64.hash("a".toByteArray()).toXxHashHex())
    }

    @Test fun threeBytesMatchVector() {
        assertEquals("44bc2cf5ad770999", XxHash64.hash("abc".toByteArray()).toXxHashHex())
    }

    @Test fun streamingMatchesOneShotAcrossStripeBoundaries() {
        for (len in listOf(1, 4, 8, 15, 16, 31, 32, 33, 63, 64, 65, 100, 1000)) {
            val data = ByteArray(len) { i -> (i * 31 + 7).toByte() }
            val streaming = XxHash64.Streaming()
            var pos = 0
            while (pos < data.size) {
                val chunk = minOf(7, data.size - pos)
                streaming.update(data, pos, chunk)
                pos += chunk
            }
            assertEquals(
                "len=$len",
                XxHash64.hash(data).toXxHashHex(),
                streaming.value.toXxHashHex()
            )
        }
    }
}
