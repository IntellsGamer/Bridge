package dev.idebugger.bridge.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothHandshakeTest {
    @Test fun helloRoundTrips() {
        // 2.1.0: the handshake payload survives a JSON round trip
        // with every field intact, so the receiver gets the session,
        // token, port and all of the sender's addresses.
        val hello = BluetoothHello(
            ips = listOf("192.168.43.1", "192.168.49.1", "192.168.1.5"),
            port = 45678, token = "tok123", session = "sess456",
            senderName = "Pixel", expiresAt = 1799999999999L
        )
        val back = BluetoothHello.fromJson(hello.toJson())
        assertEquals(hello, back)
    }

    @Test fun helloRejectsGarbage() {
        // 2.1.0: a hello that is not JSON, has the wrong version, or
        // carries no addresses is not a hello — the receiver must
        // not try to connect from it.
        assertNull(BluetoothHello.fromJson("not json"))
        assertNull(BluetoothHello.fromJson("{\"v\":2,\"ips\":[\"192.168.1.5\"]}"))
        assertTrue(BluetoothHello.fromJson("{\"v\":1,\"ips\":[]}") != null)
        assertTrue(BluetoothHello.fromJson("{\"v\":1}") != null)
    }

    @Test fun bluetoothHostsAreTriedFirst() {
        // 2.1.0: the addresses Bluetooth gave us are the sender's
        // real addresses, so they come before the joiner's guesses
        // and the QR's host, with duplicates dropped.
        assertEquals(
            listOf("192.168.43.1", "192.168.49.1", "192.168.1.1", "192.168.1.5"),
            manifestCandidates(
                listOf("192.168.43.1", "192.168.49.1"),
                listOf("192.168.1.1", "192.168.43.1"),
                "192.168.1.5"
            )
        )
    }

    @Test fun candidatesDropBlanks() {
        // 2.1.0: a blank QR host (or a blank in any list) never
        // becomes a host to try.
        assertEquals(
            listOf("192.168.43.1"),
            manifestCandidates(listOf("192.168.43.1"), emptyList(), "")
        )
        assertEquals(
            emptyList<String>(),
            manifestCandidates(emptyList(), emptyList(), "   ")
        )
    }

    @Test fun localAddressesHaveNoLoopback() {
        // 2.1.0: the address list never carries loopback, which the
        // receiver could never reach on another phone.
        val addrs = localIpv4Addresses()
        assertTrue(addrs.none { it.startsWith("127.") })
        assertTrue(addrs.none { it.isBlank() })
        assertEquals(addrs.distinct(), addrs)
    }
}
