package dev.idebugger.bridge.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class BridgeCryptoTest {
    @Test fun aesGcmRoundTrip() {
        val key = BridgeCrypto.keyBytes(BridgeCrypto.newKey())!!
        val plain = "hello bridge crypto".toByteArray()
        assertEquals("hello bridge crypto",
            BridgeCrypto.decrypt(key, BridgeCrypto.encrypt(key, plain)).toString(Charsets.UTF_8))
    }
    @Test fun frameRoundTrip() {
        val key = BridgeCrypto.keyBytes(BridgeCrypto.newKey())!!
        val plain = ByteArray(300_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        BridgeCrypto.writeFrame(out, key, plain, plain.size)
        val input = ByteArrayInputStream(out.toByteArray())
        val joined = BridgeCrypto.readFrame(input, key)!! + BridgeCrypto.readFrame(input, key)!!
        assertTrue(plain.contentEquals(joined))
    }
    @Test fun authVerifiesAndReplayRejected() {
        val key = BridgeCrypto.keyBytes(BridgeCrypto.newKey())!!
        val seen = mutableSetOf<String>()
        val header = BridgeCrypto.authHeader(key, "/manifest")
        assertTrue(BridgeCrypto.verifyAuth(key, "/manifest", header, seen))
        assertFalse(BridgeCrypto.verifyAuth(key, "/manifest", header, seen))
        assertFalse(BridgeCrypto.verifyAuth(key, "/file", BridgeCrypto.authHeader(key, "/manifest"), seen))
        // Query tampering breaks the MAC.
        assertFalse(BridgeCrypto.verifyAuth(key, "/ack?i=99",
            BridgeCrypto.authHeader(key, "/ack?i=1"), seen))
    }
    @Test fun tamperedCiphertextRejected() {
        val key = BridgeCrypto.keyBytes(BridgeCrypto.newKey())!!
        val sealed = BridgeCrypto.encrypt(key, "secret".toByteArray(), "aad")
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        try {
            BridgeCrypto.decrypt(key, sealed, "aad")
            org.junit.Assert.fail("tamper accepted")
        } catch (_: Exception) { }
    }
    @Test fun wrongAadRejected() {
        val key = BridgeCrypto.keyBytes(BridgeCrypto.newKey())!!
        val sealed = BridgeCrypto.encrypt(key, "secret".toByteArray(), "f:s:0:0:0")
        try {
            BridgeCrypto.decrypt(key, sealed, "f:s:1:0:0")
            org.junit.Assert.fail("wrong AAD accepted")
        } catch (_: Exception) { }
    }
    @Test fun expiredAuthRejected() {
        val key = BridgeCrypto.keyBytes(BridgeCrypto.newKey())!!
        val header = BridgeCrypto.authHeader(key, "/manifest", offsetSec = -1000)
        assertFalse(BridgeCrypto.verifyAuth(key, "/manifest", header, mutableSetOf()))
    }
    @Test fun replayCacheFullRejects() {
        val key = BridgeCrypto.keyBytes(BridgeCrypto.newKey())!!
        val seen = (0 until 4096).map { "n$it:${System.currentTimeMillis() / 1000}" }
            .toMutableSet()
        assertFalse(BridgeCrypto.verifyAuth(key, "/manifest",
            BridgeCrypto.authHeader(key, "/manifest"), seen))
    }
    @Test fun wrongKeyRejected() {
        val key = BridgeCrypto.keyBytes(BridgeCrypto.newKey())!!
        val other = BridgeCrypto.keyBytes(BridgeCrypto.newKey())!!
        assertFalse(BridgeCrypto.verifyAuth(other, "/manifest",
            BridgeCrypto.authHeader(key, "/manifest"), mutableSetOf()))
    }
}
