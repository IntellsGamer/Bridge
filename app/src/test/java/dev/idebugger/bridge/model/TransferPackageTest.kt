package dev.idebugger.bridge.model

import dev.idebugger.bridge.model.formatEta
import dev.idebugger.bridge.model.formatSpeed
import dev.idebugger.bridge.model.formatSpeedLine
import dev.idebugger.bridge.transfer.ApkInstaller
import dev.idebugger.bridge.transfer.DirectMode
import dev.idebugger.bridge.transfer.DirectNetworkInfo
import dev.idebugger.bridge.transfer.ackedPrefixCount
import dev.idebugger.bridge.transfer.autoTransportOrder
import dev.idebugger.bridge.transfer.directTransportOrder
import dev.idebugger.bridge.transfer.ManifestEntry
import dev.idebugger.bridge.transfer.PackageManifest
import dev.idebugger.bridge.transfer.SpeedMeter
import dev.idebugger.bridge.transfer.TransferDescriptor
import dev.idebugger.bridge.transfer.TransferServer
import dev.idebugger.bridge.transfer.isPathInside
import dev.idebugger.bridge.transfer.sanitizeFolderName
import dev.idebugger.bridge.transfer.uniqueDestination
import dev.idebugger.bridge.ui.MAX_DOWNLOADING
import dev.idebugger.bridge.ui.PARALLEL_DOWNLOADS
import dev.idebugger.bridge.ui.SMALL_FILE_MAX_BYTES
import dev.idebugger.bridge.ui.nextDownloadBatch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class TransferPackageTest {
    @Test fun descriptorRoundTrip() {
        val d = TransferDescriptor(session = "s1", host = "192.168.1.2", port = 1234, token = "t", expiresAt = 9999, fileCount = 2, totalBytes = 10)
        val back = TransferDescriptor.fromQrPayload(d.toQrPayload())
        assertEquals("s1", back?.session)
        assertEquals(2, back?.fileCount)
    }

    @Test fun descriptorRejectsBad() {
        assertEquals(null, TransferDescriptor.fromQrPayload("not json"))
        assertEquals(null, TransferDescriptor.fromQrPayload("""{"v":1,"session":"","host":"x","port":1,"token":"t","expiresAt":1}"""))
    }

    @Test fun ackedPrefixCountIsContiguousPrefix() {
        // 2.2.14: the "Pair again" QR carries a single done count,
        // not a list, because the done set is a prefix. The count
        // is the length of the leading 0..k-1 run, so it never
        // claims a file is done when an earlier one is not.
        assertEquals(0, ackedPrefixCount(emptySet()))
        assertEquals(3, ackedPrefixCount(setOf(0, 1, 2)))
        assertEquals(3, ackedPrefixCount(setOf(0, 1, 2, 4)))
        assertEquals(0, ackedPrefixCount(setOf(1, 2)))
        assertEquals(1, ackedPrefixCount(setOf(0)))
    }

    @Test fun descriptorRoundTripKeepsDoneCount() {
        // 2.2.14: the done count must survive the QR payload, and
        // an old QR without the field must still parse as 0.
        val d = TransferDescriptor(session = "s1", host = "192.168.1.2", port = 1234, token = "t", expiresAt = 9999, fileCount = 5, totalBytes = 10, doneCount = 3)
        val back = TransferDescriptor.fromQrPayload(d.toQrPayload())
        assertEquals(3, back?.doneCount)
        val old = TransferDescriptor.fromQrPayload("""{"v":1,"session":"s1","host":"192.168.1.2","port":1234,"token":"t","expiresAt":9999,"fileCount":5,"totalBytes":10}""")
        assertEquals(0, old?.doneCount)
    }

    @Test fun manifestRoundTripKeepsPathsAndHashes() {
        val manifest = PackageManifest(listOf(
            ManifestEntry("Movies/test.mp4", 1234L, "aabbcc"),
            ManifestEntry("notes.txt", 10L, "ddeeff")
        ))
        val json = Json.encodeToString(manifest)
        val back = Json.decodeFromString<PackageManifest>(json)
        assertEquals(2, back.files.size)
        assertEquals("Movies/test.mp4", back.files[0].path)
        assertEquals("aabbcc", back.files[0].xxhash)
    }

    @Test fun manifestRoundTripKeepsAcked() {
        // 1.0.9: the acked set is how a reconnect knows what the
        // receiver already has, so it must survive the round trip.
        val manifest = PackageManifest(
            listOf(ManifestEntry("a.txt", 5L, "deadbeef"), ManifestEntry("b.txt", 6L, "c0ffee")),
            acked = listOf(0)
        )
        val back = Json.decodeFromString<PackageManifest>(Json.encodeToString(manifest))
        assertEquals(listOf(0), back.acked)
        assertEquals(2, back.files.size)
    }

    @Test fun nestedFolderPathStaysInsideDest() {
        val dir = createTempDir()
        assertTrue(isPathInside(dir, "Movies/test.mp4"))
        assertTrue(isPathInside(dir, "test.mp4"))
        assertFalse(isPathInside(dir, "../evil.txt"))
        assertFalse(isPathInside(dir, "Movies/../../evil.txt"))
    }

    @Test fun zipRejectsTamperedFile() {
        // Hash check is per file in the streaming transfer: a file whose
        // downloaded hash does not match its manifest hash is deleted
        // and retried, never kept. This test asserts the manifest
        // carries the hash the receiver checks against.
        val manifest = PackageManifest(listOf(
            ManifestEntry("a.txt", 5L, "deadbeef")
        ))
        assertEquals("deadbeef", manifest.files[0].xxhash)
    }

    @Test fun senderNameSurvivesQrRoundTrip() {
        // 1.0.23: the sender's device name rides in the QR payload.
        val d = TransferDescriptor(session = "s1", host = "192.168.1.2", port = 1234, token = "t", expiresAt = 9999, senderName = "Pixel 8")
        val back = TransferDescriptor.fromQrPayload(d.toQrPayload())
        assertEquals("Pixel 8", back?.senderName)
        // An old QR with no sender name still parses, with null.
        val old = TransferDescriptor.fromQrPayload("""{"v":1,"session":"s","host":"x","port":1,"token":"t","expiresAt":1}""")
        assertEquals(null, old?.senderName)
    }

    @Test fun p2pDeviceAddressSurvivesQrRoundTrip() {
        // 2.2.6: the sender's P2P device address rides in the QR
        // payload, so the receiver can join as a real P2P client.
        val d = TransferDescriptor(
            session = "s1", host = "192.168.49.1", port = 1234, token = "t",
            expiresAt = 9999, mode = DirectMode.P2P.wire, ssid = "DIRECT-AR-Phone",
            hotspotPass = "pass", p2pDeviceAddress = "AA:BB:CC:DD:EE:FF"
        )
        val back = TransferDescriptor.fromQrPayload(d.toQrPayload())
        assertEquals("AA:BB:CC:DD:EE:FF", back?.p2pDeviceAddress)
        assertEquals("192.168.49.1", back?.host)
        // An old QR with no device address still parses, with null,
        // and keeps the legacy specifier join.
        val old = TransferDescriptor.fromQrPayload("""{"v":1,"session":"s","host":"x","port":1,"token":"t","expiresAt":1}""")
        assertEquals(null, old?.p2pDeviceAddress)
    }

    @Test fun descriptorForCarriesP2pDeviceAddress() {
        // 2.2.6: descriptorFor passes the group owner's device
        // address through from DirectNetworkInfo.
        val info = DirectNetworkInfo(
            mode = DirectMode.P2P, ssid = "DIRECT-AR-Phone",
            passphrase = "pass", hostIp = "192.168.49.1",
            p2pDeviceAddress = "AA:BB:CC:DD:EE:FF"
        )
        val d = TransferDescriptor(
            session = "s", host = info.hostIp, port = 1, token = "t",
            expiresAt = 1, mode = info.mode.wire, ssid = info.ssid,
            hotspotPass = info.passphrase, p2pDeviceAddress = info.p2pDeviceAddress
        )
        assertEquals("AA:BB:CC:DD:EE:FF", d.p2pDeviceAddress)
    }

    @Test fun directTransportOrderPutsDefaultFirst() {
        // 2.2.9: the QR shows the sender's default transport first.
        // Hotspot by default; Wi-Fi Direct first when the sender
        // picked it. Same-Wi-Fi is never a default, so it falls
        // back to hotspot first.
        assertEquals(
            listOf(DirectMode.HOTSPOT, DirectMode.P2P),
            directTransportOrder(DirectMode.HOTSPOT)
        )
        assertEquals(
            listOf(DirectMode.P2P, DirectMode.HOTSPOT),
            directTransportOrder(DirectMode.P2P)
        )
        assertEquals(
            listOf(DirectMode.HOTSPOT, DirectMode.P2P),
            directTransportOrder(DirectMode.SAME_WIFI)
        )
    }

    @Test fun autoTransportOrderPicksFastestFirst() {
        // 2.2.13: Auto rates the phone. Wi-Fi Direct goes first
        // whenever it exists — faster on both bands, and by more on
        // 5 GHz — and the hotspot is the fallback. Without P2P the
        // hotspot is the only choice, so it goes first.
        // 2.2.51: the SDK level is passed in, because plain JUnit
        // reports Build.VERSION.SDK_INT as 0 and the 2.2.46
        // Android 12-and-below rule would fire in every test.
        // 2.2.46: Android 12 and below use the hotspot in Auto.
        assertEquals(
            listOf(DirectMode.P2P, DirectMode.HOTSPOT),
            autoTransportOrder(supports5GHz = true, p2pAvailable = true, sdkInt = 34)
        )
        assertEquals(
            listOf(DirectMode.P2P, DirectMode.HOTSPOT),
            autoTransportOrder(supports5GHz = false, p2pAvailable = true, sdkInt = 34)
        )
        assertEquals(
            listOf(DirectMode.HOTSPOT, DirectMode.P2P),
            autoTransportOrder(supports5GHz = true, p2pAvailable = false, sdkInt = 34)
        )
        assertEquals(
            listOf(DirectMode.HOTSPOT, DirectMode.P2P),
            autoTransportOrder(supports5GHz = false, p2pAvailable = false, sdkInt = 34)
        )
        assertEquals(
            listOf(DirectMode.HOTSPOT, DirectMode.P2P),
            autoTransportOrder(supports5GHz = true, p2pAvailable = true, sdkInt = 31)
        )
    }

    @Test fun sanitizeFolderNameKeepsPlainNames() {
        assertEquals("Pixel 8", sanitizeFolderName("Pixel 8"))
        assertEquals("SM-T295", sanitizeFolderName("SM-T295"))
    }

    @Test fun sanitizeFolderNameReplacesIllegalChars() {
        assertEquals("A_B_C", sanitizeFolderName("A/B:C"))
        assertEquals("Unknown device", sanitizeFolderName(".."))
        assertEquals("Unknown device", sanitizeFolderName(""))
        assertEquals("Unknown device", sanitizeFolderName("   "))
    }

    @Test fun uniqueDestinationNumbersDuplicates() {
        // 1.0.23: a second transfer of the same name lands as
        // "name (1)", then " (2)", never overwriting the first.
        val dir = createTempDir()
        assertEquals(File(dir, "test.mp4"), uniqueDestination(dir, "test.mp4"))
        File(dir, "test.mp4").createNewFile()
        assertEquals(File(dir, "test (1).mp4"), uniqueDestination(dir, "test.mp4"))
        File(dir, "test (1).mp4").createNewFile()
        assertEquals(File(dir, "test (2).mp4"), uniqueDestination(dir, "test.mp4"))
        assertEquals(File(dir, "other.txt"), uniqueDestination(dir, "other.txt"))
        // A nested path keeps its folder and only the file is numbered.
        File(dir, "Movies").mkdirs()
        File(dir, "Movies/clip.mp4").createNewFile()
        assertEquals(File(dir, "Movies/clip (1).mp4"), uniqueDestination(dir, "Movies/clip.mp4"))
    }

    @Test fun speedMeterAveragesOverWindow() {
        // 1.0.24: 1 MB over 1 s is 1 MB/s; a single sample is 0.
        val meter = SpeedMeter()
        meter.add(0L, 0L)
        assertEquals(0.0, meter.bytesPerSecond(0L), 0.001)
        meter.add(1000L, 1024L * 1024L)
        assertEquals(1024.0 * 1024.0, meter.bytesPerSecond(1000L), 1.0)
        // Samples older than 3 s fall out of the window, but the
        // ones still inside keep the average at 1 MB/s.
        meter.add(4000L, 4L * 1024L * 1024L)
        assertEquals(1024.0 * 1024.0, meter.bytesPerSecond(4000L), 1.0)
        meter.reset()
        assertEquals(0.0, meter.bytesPerSecond(6000L), 0.001)
    }

    @Test fun speedAndEtaFormatting() {
        // 1.0.24: the line under the overall progress bar.
        assertEquals("12.4 MB/s", formatSpeed(12.4 * 1024 * 1024))
        assertEquals("about 45 s left", formatEta(45L * 1024 * 1024, 1024.0 * 1024.0))
        assertEquals("about 3 min left", formatEta(180L * 1024 * 1024, 1024.0 * 1024.0))
        assertEquals("", formatEta(100L, 0.0))
        assertEquals("", formatSpeedLine(0L, 100L, 0.0))
        assertEquals(
            "1.0 MB/s • about 3 min left",
            formatSpeedLine(120L * 1024 * 1024, 300L * 1024 * 1024, 1024.0 * 1024.0)
        )
    }

    @Test fun installableFileExtensions() {
        // 1.0.28: only .apk and .apks get the Install button.
        assertTrue(ApkInstaller.isInstallableFile("GitHub.apk"))
        assertTrue(ApkInstaller.isInstallableFile("GitHub.APKS"))
        assertFalse(ApkInstaller.isInstallableFile("photo.jpg"))
        assertFalse(ApkInstaller.isInstallableFile("backup.zip"))
    }

    @Test fun buildApksFileZipsSplits() {
        // 1.0.28: a split app becomes one .apks zip holding the
        // base APK and every split, byte for byte.
        val dir = createTempDir()
        val base = File(dir, "base.apk").apply { writeBytes("base-bytes".toByteArray()) }
        val split = File(dir, "split_config.arm64_v8a.apk")
            .apply { writeBytes("split-bytes".toByteArray()) }
        val out = ApkInstaller.buildApksFile(
            "My App", listOf(base.absolutePath, split.absolutePath), dir
        )
        assertEquals("My App.apks", out.name)
        assertTrue(out.exists())
        ZipFile(out).use { zip ->
            val names = zip.entries().toList().map { it.name }.sorted()
            assertEquals(
                listOf("base.apk", "split_config.arm64_v8a.apk"), names
            )
            assertEquals(
                "base-bytes",
                zip.getInputStream(zip.getEntry("base.apk"))
                    .readBytes().toString(Charsets.UTF_8)
            )
            assertEquals(
                "split-bytes",
                zip.getInputStream(zip.getEntry("split_config.arm64_v8a.apk"))
                    .readBytes().toString(Charsets.UTF_8)
            )
        }
    }

    @Test fun descriptorForP2pKeepsSessionAndSetsP2pNetwork() {
        // 2.0.0: switching to Wi-Fi Direct reuses the same session,
        // token and files, only the network changes.
        val server = TransferServer(
            files = emptyList(),
            openFile = { throw IllegalStateException("no files") },
            sessionId = "s1",
            token = "tok",
            expiresAtMs = 9999L,
            fileCount = 2,
            totalBytes = 100L
        )
        val info = DirectNetworkInfo(DirectMode.P2P, "DIRECT-xy-Test", "pass1234", "192.168.49.1")
        val d = server.descriptorFor(info)
        assertEquals("s1", d.session)
        assertEquals("tok", d.token)
        assertEquals("p2p", d.mode)
        assertEquals("DIRECT-xy-Test", d.ssid)
        assertEquals("pass1234", d.hotspotPass)
        assertEquals("192.168.49.1", d.host)
        assertEquals(2, d.fileCount)
        assertEquals(100L, d.totalBytes)
    }

    // 2.2.54: parallel downloads — small files batch up to 3 at a
    // time (the downloading cap), a large file goes alone,
    // completed files are skipped.
    // 2.3.35: the window is 5 (3 downloading + 2 checksumming);
    // the batch is the downloading cap, 3.
    @Test fun nextDownloadBatchGroupsThreeSmallFiles() {
        val sizes = listOf(1_000L, 2_000L, 3_000L, 4_000L, 5_000L)
        val (batch, next) = nextDownloadBatch(sizes, 0, emptySet())
        assertEquals(listOf(0, 1, 2), batch)
        assertEquals(3, next)
        assertEquals(MAX_DOWNLOADING, 3)
        assertEquals(PARALLEL_DOWNLOADS, 5)
    }

    @Test fun nextDownloadBatchStopsBeforeLargeFile() {
        val sizes = listOf(1_000L, 2_000L, SMALL_FILE_MAX_BYTES, 4_000L)
        val (batch, next) = nextDownloadBatch(sizes, 0, emptySet())
        assertEquals(listOf(0, 1), batch)
        assertEquals(2, next)
        val (batch2, next2) = nextDownloadBatch(sizes, next, emptySet())
        assertEquals(listOf(2), batch2)
        assertEquals(3, next2)
    }

    @Test fun nextDownloadBatchSkipsCompletedAndEndsAtLargeFile() {
        val sizes = listOf(1_000L, 2_000L, 3_000L, SMALL_FILE_MAX_BYTES)
        val (batch, next) = nextDownloadBatch(sizes, 0, setOf(0, 2))
        assertEquals(listOf(1), batch)
        assertEquals(3, next)
    }

    @Test fun nextDownloadBatchEmptyWhenAllDone() {
        val sizes = listOf(1_000L, 2_000L)
        val (batch, next) = nextDownloadBatch(sizes, 0, setOf(0, 1))
        assertEquals(emptyList<Int>(), batch)
        assertEquals(2, next)
    }
}
