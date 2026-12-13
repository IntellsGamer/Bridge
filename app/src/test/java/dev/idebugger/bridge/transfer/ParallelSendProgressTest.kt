package dev.idebugger.bridge.transfer

import dev.idebugger.bridge.model.SelectedFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Repro of the sender 1-card bug: the receiver downloads 3 small
 * files in parallel (sliding window), but the sender's transfer
 * screen only ever shows 1 file's progress. The screen reads
 * sentByIndexFlow, so these tests watch the flow while 3 files
 * stream at once and assert all 3 indices are in flight together.
 */
class ParallelSendProgressTest {

    private fun threeFiles(dirName: String, size: Int): Triple<File, List<SelectedFile>, TransferServer> {
        val sizeLong = size.toLong()
        val dir = createTempDir(dirName)
        val files = (0 until 3).map { i ->
            val f = File(dir, "file$i.bin")
            f.writeBytes(ByteArray(size) { (it % 251).toByte() })
            SelectedFile(
                key = "k$i",
                name = "file$i.bin",
                relativePath = "file$i.bin",
                size = sizeLong,
                filePath = f.absolutePath
            )
        }
        val server = TransferServer(
            files = files,
            openFile = { FileInputStream(File(it.filePath!!)) },
            sessionId = "s1",
            token = "tok",
            expiresAtMs = System.currentTimeMillis() + 10 * 60 * 1000,
            fileCount = 3,
            totalBytes = sizeLong * 3
        )
        server.start()
        return Triple(dir, files, server)
    }

    @Test fun threeParallelFilesAreAllInFlight() {
        val size = 2 * 1024 * 1024
        val (dir, _, server) = threeFiles("bridge-parallel-test", size)
        try {
            val maxKeys = AtomicInteger(0)
            val stopSampling = CountDownLatch(1)
            val sampler = thread {
                while (stopSampling.count != 0L) {
                    val n = server.sentByIndexFlow.value.keys.size
                    maxKeys.accumulateAndGet(n) { a, b -> maxOf(a, b) }
                    Thread.sleep(2)
                }
            }
            // 3 readers in parallel, throttled to ~8 MB/s each, so
            // the streams overlap for ~250ms like a real transfer.
            val done = CountDownLatch(3)
            for (i in 0 until 3) {
                thread {
                    try {
                        Socket("127.0.0.1", server.port).use { sock ->
                            val out = sock.getOutputStream()
                            out.write(
                                "GET /file?token=tok&i=$i HTTP/1.1\r\nHost: localhost\r\n\r\n"
                                    .toByteArray(Charsets.UTF_8)
                            )
                            out.flush()
                            val input = sock.getInputStream()
                            // Read the header.
                            val header = StringBuilder()
                            var c: Int
                            var prev = -1
                            while (input.read().also { c = it } != -1) {
                                header.append(c.toChar())
                                if (prev == '\r'.code && c == '\n'.code &&
                                    header.endsWith("\r\n\r\n")
                                ) break
                                prev = c
                            }
                            var remaining = size
                            val buf = ByteArray(64 * 1024)
                            while (remaining > 0) {
                                val n = input.read(buf, 0, minOf(buf.size, remaining))
                                if (n == -1) break
                                remaining -= n
                                Thread.sleep(8)
                            }
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            done.await()
            stopSampling.countDown()
            sampler.join()
            assertEquals(
                "all 3 files should be in flight at once",
                3, maxKeys.get()
            )
            // 2.3.10: the streams are closed, but the cards stay
            // until the acks land — the receiver only acks after
            // its hash check and rename, so all 3 indices must
            // still be in flight, and the overall count is full.
            assertEquals(3, server.sentByIndexFlow.value.keys.size)
            assertEquals((size * 3).toLong(), server.sentBytes.value)
            // Ack all 3; the cards go away and the bytes stay
            // counted, now in the completed count.
            for (i in 0 until 3) {
                Socket("127.0.0.1", server.port).use { sock ->
                    val out = sock.getOutputStream()
                    out.write(
                        "GET /ack?token=tok&i=$i HTTP/1.1\r\nHost: localhost\r\n\r\n"
                            .toByteArray(Charsets.UTF_8)
                    )
                    out.flush()
                    // Read the response header, then close.
                    val input = sock.getInputStream()
                    val header = StringBuilder()
                    var c: Int
                    var prev = -1
                    while (input.read().also { c = it } != -1) {
                        header.append(c.toChar())
                        if (prev == '\r'.code && c == '\n'.code &&
                            header.endsWith("\r\n\r\n")
                        ) break
                        prev = c
                    }
                }
            }
            Thread.sleep(300)
            assertEquals(emptyMap<Int, Long>(), server.sentByIndexFlow.value)
            assertEquals((size * 3).toLong(), server.sentBytes.value)
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }

    // The real client path: 3 parallel downloads through
    // TransferClient (HttpURLConnection), the way the receiver
    // actually fetches. The sender must see all 3 streams at
    // once — if it only ever sees 1, the receiver's 3
    // connections are not reaching the server together.
    @Test fun threeParallelDownloadsViaRealClientAreAllInFlight() {
        val size = 2 * 1024 * 1024
        val (dir, _, server) = threeFiles("bridge-parallel-client-test", size)
        try {
            val descriptor = TransferDescriptor(
                session = "s1",
                host = "127.0.0.1",
                port = server.port,
                token = "tok",
                expiresAt = System.currentTimeMillis() + 10 * 60 * 1000,
                fileCount = 3,
                totalBytes = (size * 3).toLong()
            )
            val maxKeys = AtomicInteger(0)
            val stopSampling = CountDownLatch(1)
            val sampler = thread {
                while (stopSampling.count != 0L) {
                    val n = server.sentByIndexFlow.value.keys.size
                    maxKeys.accumulateAndGet(n) { a, b -> maxOf(a, b) }
                    Thread.sleep(1)
                }
            }
            val done = CountDownLatch(3)
            for (i in 0 until 3) {
                thread {
                    try {
                        val out = ByteArrayOutputStream()
                        TransferClient.downloadFileToStream(
                            descriptor, i, out, network = null
                        )
                    } finally {
                        done.countDown()
                    }
                }
            }
            done.await()
            stopSampling.countDown()
            sampler.join()
            assertEquals(
                "all 3 real-client downloads should be in flight at once",
                3, maxKeys.get()
            )
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
    }
}
