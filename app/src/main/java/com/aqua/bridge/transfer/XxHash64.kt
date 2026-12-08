package com.aqua.bridge.transfer

/**
 * 2.3.1: xxHash64 in pure Kotlin, no library, no native code.
 *
 * 2.3.0 used lz4-java, which crashed on the first hash: its
 * fastestInstance loads the native implementation by reflection,
 * and the APK only carries macOS .dylib files for it, no Android
 * .so — so the native load fails on the phone. A pure Kotlin
 * implementation has no native library, no reflection, nothing
 * for R8 to strip, and it runs on any CPU. It is still far faster
 * than SHA-256, which is what matters here.
 *
 * The algorithm is the xxHash64 spec (seed 0). The output is the
 * 64-bit hash as 16 lowercase hex chars, matching the .NET
 * System.IO.Hashing XxHash64 on the Windows side exactly, so
 * Android and Windows keep verifying each other's files.
 */
object XxHash64 {
    private const val P1 = -7046029288634856825L // 0x9E3779B185EBCA87
    private const val P2 = -4417276706812531889L // 0xC2B2AE3D27D4EB4F
    private const val P3 = 1609587929392839161L // 0x165667B19E3779F9
    private const val P4 = -8796714831421723037L // 0x85EBCA77C2B2AE63
    private const val P5 = 2870177450012600261L // 0x27D4EB2F165667C5

    private fun round(acc: Long, input: Long): Long {
        var a = acc + input * P2
        a = java.lang.Long.rotateLeft(a, 31)
        return a * P1
    }

    private fun mergeRound(acc: Long, value: Long): Long {
        var v = round(0L, value)
        var a = acc xor v
        a = a * P1 + P4
        return a
    }

    private fun avalanche(hash: Long): Long {
        var h = hash
        h = h xor (h ushr 33)
        h *= P2
        h = h xor (h ushr 29)
        h *= P3
        h = h xor (h ushr 32)
        return h
    }

    private fun readLong(data: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = v or ((data[off + i].toLong() and 0xFF) shl (i * 8))
        }
        return v
    }

    private fun readInt(data: ByteArray, off: Int): Int {
        var v = 0
        for (i in 0 until 4) {
            v = v or ((data[off + i].toInt() and 0xFF) shl (i * 8))
        }
        return v
    }

    /** One-shot hash of the whole array. */
    fun hash(data: ByteArray, seed: Long = 0L): Long {
        val len = data.size
        var h: Long
        var pos = 0
        if (len >= 32) {
            var v1 = seed + P1 + P2
            var v2 = seed + P2
            var v3 = seed
            var v4 = seed - P1
            while (pos + 32 <= len) {
                v1 = round(v1, readLong(data, pos))
                v2 = round(v2, readLong(data, pos + 8))
                v3 = round(v3, readLong(data, pos + 16))
                v4 = round(v4, readLong(data, pos + 24))
                pos += 32
            }
            h = java.lang.Long.rotateLeft(v1, 1) +
                java.lang.Long.rotateLeft(v2, 7) +
                java.lang.Long.rotateLeft(v3, 12) +
                java.lang.Long.rotateLeft(v4, 18)
            h = mergeRound(h, v1)
            h = mergeRound(h, v2)
            h = mergeRound(h, v3)
            h = mergeRound(h, v4)
        } else {
            h = seed + P5
        }
        h += len.toLong()
        h = finishTail(h, data, pos, len)
        return avalanche(h)
    }

    /** The tail after the 32-byte stripes: remaining 8-byte lanes,
     * then a 4-byte lane, then single bytes. Shared by the one-shot
     * and streaming paths so they can never drift apart. */
    private fun finishTail(hIn: Long, data: ByteArray, posIn: Int, len: Int): Long {
        var h = hIn
        var pos = posIn
        while (pos + 8 <= len) {
            var k = round(0L, readLong(data, pos))
            h = h xor k
            h = java.lang.Long.rotateLeft(h, 27) * P1 + P4
            pos += 8
        }
        if (pos + 4 <= len) {
            h = h xor (readInt(data, pos).toLong() and 0xFFFFFFFFL) * P1
            h = java.lang.Long.rotateLeft(h, 23) * P2 + P3
            pos += 4
        }
        while (pos < len) {
            h = h xor (data[pos].toLong() and 0xFF) * P5
            h = java.lang.Long.rotateLeft(h, 11) * P1
            pos++
        }
        return h
    }

    /** Streaming hasher: feed it chunks in any size, read [value]
     * when done. Buffers only the sub-32-byte remainder between
     * updates, so memory stays flat on big files. */
    class Streaming(private val seed: Long = 0L) {
        private var v1 = seed + P1 + P2
        private var v2 = seed + P2
        private var v3 = seed
        private var v4 = seed - P1
        private val buf = ByteArray(32)
        private var bufLen = 0
        private var totalLen = 0L

        fun update(data: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            totalLen += len
            var pos = off
            var remaining = len
            // Fill the buffered stripe first, if one is open.
            if (bufLen > 0) {
                val take = minOf(32 - bufLen, remaining)
                data.copyInto(buf, bufLen, pos, pos + take)
                bufLen += take
                pos += take
                remaining -= take
                if (bufLen == 32) {
                    v1 = round(v1, readLong(buf, 0))
                    v2 = round(v2, readLong(buf, 8))
                    v3 = round(v3, readLong(buf, 16))
                    v4 = round(v4, readLong(buf, 24))
                    bufLen = 0
                }
            }
            // Whole stripes straight from the input.
            while (remaining >= 32) {
                v1 = round(v1, readLong(data, pos))
                v2 = round(v2, readLong(data, pos + 8))
                v3 = round(v3, readLong(data, pos + 16))
                v4 = round(v4, readLong(data, pos + 24))
                pos += 32
                remaining -= 32
            }
            // Keep the tail (< 32 bytes) for the next update.
            if (remaining > 0) {
                data.copyInto(buf, 0, pos, pos + remaining)
                bufLen = remaining
            }
        }

        val value: Long
            get() {
                var h: Long
                if (totalLen >= 32) {
                    h = java.lang.Long.rotateLeft(v1, 1) +
                        java.lang.Long.rotateLeft(v2, 7) +
                        java.lang.Long.rotateLeft(v3, 12) +
                        java.lang.Long.rotateLeft(v4, 18)
                    h = mergeRound(h, v1)
                    h = mergeRound(h, v2)
                    h = mergeRound(h, v3)
                    h = mergeRound(h, v4)
                } else {
                    h = seed + P5
                }
                h += totalLen
                h = finishTail(h, buf, 0, bufLen)
                return avalanche(h)
            }
    }
}

/** The 64-bit hash as 16 lowercase hex chars. */
fun Long.toXxHashHex(): String = "%016x".format(this)
