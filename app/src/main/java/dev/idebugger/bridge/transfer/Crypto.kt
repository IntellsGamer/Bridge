package dev.idebugger.bridge.transfer

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 2.3.43: protocol v2 session crypto. The QR (or the confirmed
 * Bluetooth hello) carries a random 32-byte session key that
 * never travels over the network. Requests prove knowledge of
 * it with an HMAC header (nonce + timestamp, replay-windowed),
 * the manifest and file bytes travel AES-GCM encrypted, and
 * the subnet sweep identifies the sender by an HMAC proof
 * instead of spraying the token at every host. A passive
 * observer on the Wi-Fi sees ciphertext and one-time proofs;
 * a spoofed sender without the key cannot produce a manifest
 * or file frame the receiver will accept.
 */
object BridgeCrypto {
    const val AUTH_HEADER = "X-Bridge-Auth"
    private const val FRAME_PLAIN = 256 * 1024
    private const val MAX_FRAME = FRAME_PLAIN + 12 + 16 + 1024

    fun newKey(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun keyBytes(keyB64: String): ByteArray? = try {
        Base64.getUrlDecoder().decode(keyB64).takeIf { it.size == 32 }
    } catch (_: Exception) {
        null
    }

    /** 2.3.47: HKDF-style subkeys so auth, probe and encryption
     * never share key material (probe was an HMAC oracle for
     * the auth key). */
    fun subkey(key: ByteArray, label: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal("bridge-v2:$label".toByteArray(Charsets.UTF_8))
    }

    fun hmacHex(key: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** Auth header value: nonce.timestamp.hmac(path:nonce:timestamp). */
    fun authHeader(key: ByteArray, path: String): String {
        val nonceBytes = ByteArray(12)
        SecureRandom().nextBytes(nonceBytes)
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes)
        val ts = System.currentTimeMillis() / 1000
        return "$nonce.$ts.${hmacHex(subkey(key, "auth"), "$path:$nonce:$ts")}"
    }

    /** Verify an auth header. [seenNonces] is the server's replay
     * cache; a nonce is accepted once inside a 120s window. */
    fun verifyAuth(
        key: ByteArray,
        path: String,
        header: String?,
        seenNonces: MutableSet<String>
    ): Boolean {
        if (header == null) return false
        val parts = header.split(".")
        if (parts.size != 3) return false
        val (nonce, tsRaw, mac) = parts
        val ts = tsRaw.toLongOrNull() ?: return false
        val now = System.currentTimeMillis() / 1000
        if (kotlin.math.abs(now - ts) > 120) return false
        val expected = hmacHex(subkey(key, "auth"), "$path:$nonce:$ts")
        if (!MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                mac.toByteArray(Charsets.UTF_8)
            )
        ) return false
        synchronized(seenNonces) {
            // 2.3.94: entries carry their timestamp; evict expired
            // first, then oldest. Clearing all let a captured
            // request replay after a nonce flood.
            val entry = "$nonce:$ts"
            if (seenNonces.any { it.substringBefore(':') == nonce }) return false
            seenNonces.add(entry)
            seenNonces.removeAll {
                val t = it.substringAfterLast(':').toLongOrNull() ?: 0
                now - t > 120
            }
            while (seenNonces.size > 4096) {
                val oldest = seenNonces.minByOrNull {
                    it.substringAfterLast(':').toLongOrNull() ?: 0
                } ?: break
                seenNonces.remove(oldest)
            }
        }
        return true
    }

    fun encrypt(key: ByteArray, plain: ByteArray, aad: String = ""): ByteArray {
        val nonce = ByteArray(12)
        SecureRandom().nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE, SecretKeySpec(subkey(key, "enc"), "AES"),
            GCMParameterSpec(128, nonce)
        )
        if (aad.isNotEmpty()) cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return nonce + cipher.doFinal(plain)
    }

    fun decrypt(key: ByteArray, data: ByteArray, aad: String = ""): ByteArray {
        require(data.size >= 12 + 16) { "ciphertext too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, SecretKeySpec(subkey(key, "enc"), "AES"),
            GCMParameterSpec(128, data.copyOfRange(0, 12))
        )
        if (aad.isNotEmpty()) cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(data.copyOfRange(12, data.size))
    }

    /** Write [plain] as length-prefixed AES-GCM frames. Returns
     * bytes of plaintext written by the caller loop helper. */
    fun writeFrame(out: OutputStream, key: ByteArray, plain: ByteArray, length: Int, aad: String = "") {
        // Split oversized writes so a frame never exceeds the
        // reader's cap.
        if (length == 0) {
            writeOneFrame(out, key, ByteArray(0), aad)
            return
        }
        var done = 0
        while (done < length) {
            val n = minOf(FRAME_PLAIN, length - done)
            writeOneFrame(out, key, plain.copyOfRange(done, done + n), aad)
            done += n
        }
    }

    private fun writeOneFrame(out: OutputStream, key: ByteArray, plain: ByteArray, aad: String) {
        val sealed = encrypt(key, plain, aad)
        out.write(
            byteArrayOf(
                (sealed.size ushr 24).toByte(), (sealed.size ushr 16).toByte(),
                (sealed.size ushr 8).toByte(), sealed.size.toByte()
            )
        )
        out.write(sealed)
    }

    /** Read one frame; null at clean end of stream. Throws on a
     * truncated or oversized frame, or a GCM tag mismatch. */
    fun readFrame(input: InputStream, key: ByteArray, aad: String = ""): ByteArray? {
        val header = ByteArray(4)
        var read = 0
        while (read < 4) {
            val n = input.read(header, read, 4 - read)
            if (n == -1) {
                if (read == 0) return null
                throw java.io.IOException("Truncated frame header")
            }
            read += n
        }
        val size = ((header[0].toInt() and 0xff) shl 24) or
            ((header[1].toInt() and 0xff) shl 16) or
            ((header[2].toInt() and 0xff) shl 8) or
            (header[3].toInt() and 0xff)
        if (size < 28 || size > MAX_FRAME) throw java.io.IOException("Bad frame size")
        val sealed = ByteArray(size)
        read = 0
        while (read < size) {
            val n = input.read(sealed, read, size - read)
            if (n == -1) throw java.io.IOException("Truncated frame")
            read += n
        }
        return decrypt(key, sealed, aad)
    }
}
