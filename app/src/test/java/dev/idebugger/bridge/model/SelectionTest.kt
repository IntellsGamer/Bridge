package dev.idebugger.bridge.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionTest {
    private fun file(name: String, size: Long) =
        SelectedFile(key = name, name = name, relativePath = name, size = size)

    @Test fun dedupByKey() {
        val a = file("a.txt", 10)
        val result = addWithDedup(listOf(a), listOf(a, file("b.txt", 20)))
        assertEquals(1, result.added.size)
        assertEquals(1, result.duplicatesSkipped)
    }

    @Test fun dedupByNameAndSize() {
        val a = SelectedFile(key = "path/a.txt", name = "a.txt", relativePath = "a.txt", size = 10, filePath = "/sd/a.txt")
        val b = SelectedFile(key = "content://x/a.txt", name = "a.txt", relativePath = "a.txt", size = 10, uriString = "content://x/a.txt")
        val result = addWithDedup(listOf(a), listOf(b))
        assertEquals(0, result.added.size)
        assertEquals(1, result.duplicatesSkipped)
    }

    @Test fun addMoreAgainKeepsOld() {
        val result = addWithDedup(listOf(file("a.txt", 10)), listOf(file("b.txt", 20), file("c.txt", 30)))
        assertEquals(2, result.added.size)
        assertEquals(0, result.duplicatesSkipped)
    }

    @Test fun formatSize() {
        assertEquals("512 B", formatSize(512))
        assertEquals("1.0 KB", formatSize(1024))
        assertTrue(formatSize(2_500_000).contains("MB"))
    }

    @Test fun truncateMiddleShortUnchanged() {
        // 1.0.28: a short name comes back as-is.
        assertEquals("GitHub.apk", truncateMiddle("GitHub.apk"))
        assertEquals("like.pdf", truncateMiddle("like.pdf"))
    }

    @Test fun truncateMiddleKeepsStartAndEnd() {
        // 1.0.28: a long name is cut in the middle, never at the
        // end, so the extension and the tail stay visible.
        val name = "ajhdskjahdskjahdskjahdskjahdskjahdskjahds.pdf"
        val cut = truncateMiddle(name)
        assertEquals(42, cut.length)
        assertTrue(cut.contains("..."))
        assertTrue(cut.startsWith("ajhdskjahdskjahdskja"))
        assertTrue(cut.endsWith(".pdf"))
    }

    @Test fun truncateMiddlePathKeepsFilename() {
        // 1.0.28: a long path keeps its start and its filename,
        // with "..." in the middle, like Transfer/Bruh/.../To/like.pdf.
        val path = "Transfer/Bruh/Photos/Vacation/Summer/To/like.pdf"
        val cut = truncateMiddle(path)
        assertEquals(42, cut.length)
        assertTrue(cut.contains("..."))
        assertTrue(cut.startsWith("Transfer/Bruh"))
        assertTrue(cut.endsWith("like.pdf"))
    }

    @Test fun truncatePathShortUnchanged() {
        // 1.0.31: a short path comes back as-is.
        assertEquals("Download/Bridge", truncatePath("Download/Bridge"))
        assertEquals("Documents/MyFolder", truncatePath("Documents/MyFolder"))
    }

    @Test fun truncatePathKeepsEndVisible() {
        // 1.0.31: a long path is cut from the front, never at the
        // end, so the folder the files land in stays visible.
        val path = "Android/data/dev.idebugger.bridge/files/Received/Bridge"
        val cut = truncatePath(path)
        assertEquals(42, cut.length)
        assertTrue(cut.startsWith("..."))
        assertTrue(cut.endsWith("Bridge"))
    }
}
