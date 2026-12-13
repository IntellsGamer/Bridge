package dev.idebugger.bridge.transfer

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class ReceiveLocationTest {
    private val downloads = File("/storage/emulated/0/Download")
    private val default = File("/storage/emulated/0/Download/Bridge")

    @Test fun blankStoredMeansDefault() {
        // 1.0.30: no setting, or a blank one, keeps Downloads/Bridge.
        assertEquals(default, ReceiveLocation.resolveBaseDir(null, downloads, default))
        assertEquals(default, ReceiveLocation.resolveBaseDir("", downloads, default))
        assertEquals(default, ReceiveLocation.resolveBaseDir("   ", downloads, default))
    }

    @Test fun relativeStoredGoesUnderDownloads() {
        // 1.0.30: a folder name is under Downloads.
        assertEquals(
            File(downloads, "MyFiles"),
            ReceiveLocation.resolveBaseDir("MyFiles", downloads, default)
        )
        assertEquals(
            File(downloads, "Bridge"),
            ReceiveLocation.resolveBaseDir("Bridge", downloads, default)
        )
    }

    @Test fun absoluteStoredIsUsedAsIs() {
        // 1.0.30: a full path (e.g. a folder under Documents picked
        // with Browse) is used exactly as stored.
        val documents = File("/storage/emulated/0/Documents/Bridge")
        assertEquals(documents, ReceiveLocation.resolveBaseDir(documents.absolutePath, downloads, default))
    }

    @Test fun displayPathDropsStorageRoot() {
        // 1.0.31: the row shows "Download/Bridge", not the raw
        // "/storage/emulated/0/Download/Bridge".
        assertEquals(
            "Download/Bridge",
            ReceiveLocation.displayPath("/storage/emulated/0/Download/Bridge", "/storage/emulated/0")
        )
        assertEquals(
            "Documents/MyFolder",
            ReceiveLocation.displayPath("/storage/emulated/0/Documents/MyFolder", "/storage/emulated/0")
        )
    }

    @Test fun displayPathKeepsOutsidePaths() {
        // 1.0.31: a path outside internal storage is shown as-is.
        assertEquals(
            "/data/user/0/dev.idebugger.bridge/files/Bridge",
            ReceiveLocation.displayPath("/data/user/0/dev.idebugger.bridge/files/Bridge", "/storage/emulated/0")
        )
        assertEquals(
            "Download/Bridge",
            ReceiveLocation.displayPath("Download/Bridge", null)
        )
    }
}
