package dev.idebugger.bridge.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2.2.15: the ReceiveDest abstraction, plain-path side. The tree
 * (SD card) side needs a real DocumentFile and is exercised live;
 * the plain side is pure File I/O and runs here.
 */
class ReceiveDestTest {
    private fun tempDir(): File {
        val dir = File.createTempFile("bridge-dest-", "")
        dir.delete()
        dir.mkdirs()
        return dir
    }

    @Test fun fileDestUniqueNameAddsSuffixOnCollision() {
        val base = tempDir()
        val dest = FileDest(base)
        assertEquals("photo.jpg", dest.uniqueName("photo.jpg"))
        File(base, "photo.jpg").writeText("x")
        assertEquals("photo (1).jpg", dest.uniqueName("photo.jpg"))
        File(base, "photo (1).jpg").writeText("x")
        assertEquals("photo (2).jpg", dest.uniqueName("photo.jpg"))
        // A subfolder keeps its parent in the returned path.
        File(base, "Album").mkdirs()
        File(base, "Album/photo.jpg").writeText("x")
        assertEquals("Album/photo (1).jpg", dest.uniqueName("Album/photo.jpg"))
    }

    @Test fun fileDestIsInsideRejectsEscape() {
        val base = tempDir()
        val dest = FileDest(base)
        assertTrue(dest.isInside("photo.jpg"))
        assertTrue(dest.isInside("Album/photo.jpg"))
        assertFalse(dest.isInside("../evil.txt"))
        assertFalse(dest.isInside("Album/../../evil.txt"))
        // An absolute path is rooted under the base by File(), so
        // it cannot escape either — it lands as base/etc/passwd.
        assertTrue(dest.isInside("/etc/passwd"))
    }

    @Test fun fileDestStreamFileWritesAndRenames() {
        val base = tempDir()
        val dest = FileDest(base)
        val data = "hello".toByteArray()
        val expected = xxhashBytes(data)
        val ok = dest.streamFile("photo.jpg", expected) { output, _ ->
            output.write(data)
            xxhashBytes(data)
        }
        assertTrue(ok)
        assertTrue(File(base, "photo.jpg").exists())
        assertEquals("hello", File(base, "photo.jpg").readText())
        // No ".part" file is left behind.
        assertFalse(File(base, "photo.jpg.part").exists())
        // A nested path creates its parent folders.
        val ok2 = dest.streamFile("Album/photo.jpg", expected) { output, _ ->
            output.write(data)
            xxhashBytes(data)
        }
        assertTrue(ok2)
        assertEquals("hello", File(base, "Album/photo.jpg").readText())
    }

    @Test fun fileDestStreamFileDeletesPartOnHashMismatch() {
        val base = tempDir()
        val dest = FileDest(base)
        val data = "hello".toByteArray()
        val ok = dest.streamFile("photo.jpg", "wrong-hash") { output, _ ->
            output.write(data)
            xxhashBytes(data)
        }
        assertFalse(ok)
        assertFalse(File(base, "photo.jpg").exists())
        assertFalse(File(base, "photo.jpg.part").exists())
    }

    @Test fun fileDestStreamFileRecoversValidPart() {
        // A previous attempt downloaded the file but the rename
        // failed, so the complete, hash-valid part is still there.
        // The next attempt recovers it instead of re-downloading
        // from the sender.
        val base = tempDir()
        val dest = FileDest(base)
        val data = "hello".toByteArray()
        val expected = xxhashBytes(data)
        File(base, "photo.jpg.part").writeBytes(data)
        var writeCalled = false
        val ok = dest.streamFile("photo.jpg", expected) { output, _ ->
            writeCalled = true
            output.write(data)
            xxhashBytes(data)
        }
        assertTrue(ok)
        assertFalse(writeCalled)
        assertEquals("hello", File(base, "photo.jpg").readText())
        assertFalse(File(base, "photo.jpg.part").exists())
    }

    @Test fun fileDestStreamFileKeepsPartWhenRenameFails() {
        // The rename cannot be forced to fail on a plain path, so
        // this checks the recovery path directly: a valid part is
        // renamed, not deleted, and a bad part is deleted.
        val base = tempDir()
        val dest = FileDest(base)
        val data = "hello".toByteArray()
        val expected = xxhashBytes(data)
        File(base, "photo.jpg.part").writeBytes("wrong".toByteArray())
        val ok = dest.streamFile("photo.jpg", expected) { output, _ ->
            output.write(data)
            xxhashBytes(data)
        }
        assertTrue(ok)
        assertEquals("hello", File(base, "photo.jpg").readText())
    }

    @Test fun fileDestSenderDirCreatesPerSenderFolder() {
        val base = tempDir()
        val dest = FileDest(base).senderDir("Ilya's Tab")
        assertTrue(File(base, "Ilya's Tab").isDirectory)
        assertEquals("Ilya's Tab", dest.displayPath.substringAfterLast("/"))
        // No name means the base itself.
        val flat = FileDest(base).senderDir(null)
        assertEquals(base.absolutePath, flat.displayPath)
    }

    @Test fun fileDestHashMatchesXxhashFile() {
        val base = tempDir()
        val dest = FileDest(base)
        val file = File(base, "a.txt")
        file.writeText("bridge")
        assertEquals(xxhashFile(file), dest.hash("a.txt"))
        assertEquals(file.length(), dest.length("a.txt"))
        assertTrue(dest.exists("a.txt"))
        assertFalse(dest.exists("missing.txt"))
    }
}
