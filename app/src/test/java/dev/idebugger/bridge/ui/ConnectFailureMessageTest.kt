package dev.idebugger.bridge.ui

import dev.idebugger.bridge.model.connectFailureMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.0.32: the connect-failure message. A lost network that could not be
 * rejoined says so plainly instead of blaming the sender. */
class ConnectFailureMessageTest {

    @Test
    fun lostAndCouldNotRejoinSaysSoPlainly() {
        val msg = connectFailureMessage(
            triedHosts = listOf("192.168.43.1"),
            sweptNetwork = false,
            ownAddress = "192.168.43.5",
            lostAndCouldNotRejoin = true
        )
        assertEquals(
            "The tablet left the sender network and could not rejoin it. Move closer and try again.",
            msg
        )
    }

    @Test
    fun normalFailureListsTriedHostsAndOwnAddress() {
        val msg = connectFailureMessage(
            triedHosts = listOf("192.168.43.1", "10.29.31.111"),
            sweptNetwork = true,
            ownAddress = "192.168.43.5",
            lostAndCouldNotRejoin = false
        )
        assertTrue(msg.startsWith("Could not connect to the sender. Tried: 192.168.43.1, 10.29.31.111."))
        assertTrue(msg.contains("Searched the whole network and found no sender."))
        assertTrue(msg.contains("This phone is 192.168.43.5 on the sender network."))
    }

    @Test
    fun normalFailureWithoutSweepOrAddress() {
        val msg = connectFailureMessage(
            triedHosts = listOf("192.168.43.1"),
            sweptNetwork = false,
            ownAddress = null,
            lostAndCouldNotRejoin = false
        )
        assertEquals("Could not connect to the sender. Tried: 192.168.43.1.", msg)
    }

    @Test
    fun bluetoothTriedSaysTheWifiLinkMayBeDown() {
        val msg = connectFailureMessage(
            triedHosts = listOf("192.168.43.1", "10.29.31.111"),
            sweptNetwork = false,
            ownAddress = "192.168.43.5",
            lostAndCouldNotRejoin = false,
            bluetoothTried = true
        )
        assertTrue(msg.contains("Bluetooth found the sender's addresses but none of them answered"))
        assertTrue(msg.contains("the Wi-Fi link itself may be down"))
        assertTrue(msg.contains("let both sit for a minute and try again"))
    }
}
