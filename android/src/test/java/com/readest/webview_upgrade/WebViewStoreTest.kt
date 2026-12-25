package com.readest.webview_upgrade

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebViewStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val zip = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out ->
            for ((name, text) in listOf("base.apk" to "apk", "lib/arm64-v8a/libwebviewchromium.so" to "so")) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
            }
        }
    }.toByteArray()

    private val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
    private val ranges = mutableListOf<String?>()
    private var honorsRange = true

    private val root get() = File(folder.root, "webview")
    private val store get() = WebViewStore(root)

    @Before
    fun serve() {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { return@thread }
                socket.use {
                    val head = it.getInputStream().bufferedReader().lineSequence().takeWhile(String::isNotEmpty).toList()
                    val range = head.firstOrNull { line -> line.startsWith("Range: ") }?.removePrefix("Range: ")
                    ranges += range
                    val from = if (honorsRange) range?.removeSurrounding("bytes=", "-")?.toInt() ?: 0 else 0
                    val status = if (from > 0) "206 Partial Content" else "200 OK"
                    val headers = "HTTP/1.1 $status\r\nContent-Length: ${zip.size - from}\r\nConnection: close\r\n\r\n"
                    it.getOutputStream().write(headers.toByteArray() + zip.drop(from))
                }
            }
        }
    }

    @After
    fun stop() = server.close()

    private fun download(version: String = "159.0.8154.80", sha256: String = sha(zip)) = WebViewDownload(
        abi = "arm64-v8a",
        minSdk = 29,
        version = version,
        url = "http://127.0.0.1:${server.localPort}/wv.zip",
        size = zip.size.toLong(),
        unpackedSize = 5,
        sha256 = sha256,
    )

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun fetchLeavesAnUnpackedReadOnlyVersionAndNoZip() {
        val progress = mutableListOf<Int>()
        assertTrue(store.fetch(download(), progress::add))

        val dir = store.newest()!!
        assertEquals("159.0.8154.80", dir.name)
        assertEquals("apk", File(dir, "base.apk").readText())
        assertEquals("so", File(dir, "lib/arm64-v8a/libwebviewchromium.so").readText())
        assertFalse(File(dir, "base.apk").canWrite())
        assertEquals(listOf("159.0.8154.80"), root.list()!!.toList())
        assertEquals(100, progress.last())
        assertEquals(progress.distinct(), progress)
    }

    @Test
    fun aFileWithAnotherHashIsNeverUnpacked() {
        assertThrows(IOException::class.java) { store.fetch(download(sha256 = "00"), {}) }

        assertNull(store.newest())
        assertEquals(0, root.list()!!.size)
    }

    @Test
    fun resumesAnInterruptedDownload() {
        root.mkdirs()
        File(root, "159.0.8154.80.zip").writeBytes(zip.copyOf(40))

        assertTrue(store.fetch(download(), {}))
        assertEquals(listOf<String?>("bytes=40-"), ranges)
        assertEquals("159.0.8154.80", store.newest()!!.name)
    }

    @Test
    fun startsOverWhenTheServerIgnoresTheRange() {
        honorsRange = false
        root.mkdirs()
        File(root, "159.0.8154.80.zip").writeBytes(zip.copyOf(40))

        assertTrue(store.fetch(download(), {}))
        assertEquals("159.0.8154.80", store.newest()!!.name)
    }

    @Test
    fun doesNotDownloadACompleteFileAgain() {
        root.mkdirs()
        File(root, "159.0.8154.80.zip").writeBytes(zip)

        assertTrue(store.fetch(download(), {}))
        assertTrue(ranges.isEmpty())
    }

    @Test
    fun aCancelledDownloadKeepsWhatItHas() {
        assertFalse(store.fetch(download(), {}, cancelled = { true }))

        assertNull(store.newest())
        assertTrue(File(root, "159.0.8154.80.zip").exists())
    }

    @Test
    fun cancellingWhileTheFileIsCheckedUnpacksNothing() {
        root.mkdirs()
        File(root, "159.0.8154.80.zip").writeBytes(zip)
        assertFalse(store.fetch(download(), {}, cancelled = { true }))

        assertNull(store.newest())
        assertTrue(File(root, "159.0.8154.80.zip").exists())
    }

    @Test
    fun fetchesAtTheSameTimeDownloadOnce() {
        val shared = store
        val results = java.util.Collections.synchronizedList(mutableListOf<Any>())
        List(3) {
            thread { results += runCatching { shared.fetch(download(), {}) }.getOrElse { it } }
        }.forEach { it.join() }

        assertEquals(listOf<Any>(true, true, true), results)
        assertEquals(1, ranges.size)
        assertEquals("apk", File(store.newest()!!, "base.apk").readText())
    }

    @Test
    fun dropsAnUnfinishedDownloadOfAnotherVersion() {
        root.mkdirs()
        File(root, "158.0.8127.92.zip").writeBytes(zip.copyOf(40))

        assertTrue(store.fetch(download(), {}))
        assertEquals(listOf("159.0.8154.80"), root.list()!!.toList())
    }

    @Test
    fun clearLeavesNothing() {
        assertTrue(store.fetch(download(), {}))
        File(root, "160.0.1.1.zip").writeText("x")
        store.clear()
        assertFalse(root.exists())
    }

    @Test
    fun tellsHowMuchSpaceIsMissing() {
        val error = assertThrows(NoSpaceException::class.java) {
            store.fetch(download().copy(unpackedSize = Long.MAX_VALUE / 2), {})
        }
        assertTrue(error.missing > 0)
        assertTrue(ranges.isEmpty())
    }

    @Test
    fun newestComparesNumbersAndIgnoresHalfUnpackedOnes() {
        for (name in listOf("99.0.1.1", "159.0.8154.80", "159.0.8154.9", "160.0.1.1.tmp")) File(root, name).mkdirs()
        assertEquals("159.0.8154.80", store.newest()!!.name)
    }

    @Test
    fun keepOnlyDeletesOtherVersionsAndLeftovers() {
        for (name in listOf("138.0.7204.63", "159.0.8154.80", "160.0.1.1.tmp")) {
            File(root, name).mkdirs()
            File(root, "$name/base.apk").apply { writeText("x") }.setReadOnly()
        }
        store.keepOnly(File(root, "159.0.8154.80"))
        assertEquals(listOf("159.0.8154.80"), root.list()!!.toList())

        store.keepOnly(null)
        assertEquals(0, root.list()!!.size)
    }

    @Test
    fun picksTheNewestForThisDevice() {
        val old = download("138.0.7204.63").copy(minSdk = 26)
        val new = download()
        val arm = download().copy(abi = "armeabi-v7a")
        val all = listOf(old, new, arm)

        assertEquals(new, store.pick(all, "arm64-v8a", 30))
        assertEquals(old, store.pick(all, "arm64-v8a", 28))
        assertNull(store.pick(all, "arm64-v8a", 25))
        assertNull(store.pick(all, "x86_64", 30))
    }

    @Test
    fun aSecondFailedStartInARowRejectsThatVersionOnly() {
        assertTrue(store.fetch(download(), {}))
        val dir = store.newest()!!

        assertTrue(store.beginStart(dir)) // dies
        assertTrue(store.beginStart(dir)) // dies again
        assertFalse(store.beginStart(dir))

        assertNull(store.newest())
        assertNull(store.pick(listOf(download()), "arm64-v8a", 30))
        val next = download("160.0.1.1")
        assertEquals(next, store.pick(listOf(download(), next), "arm64-v8a", 30))
        assertTrue(store.fetch(next, {}))
        assertTrue(store.beginStart(store.newest()!!))
    }

    @Test
    fun aStartIsOneStartHoweverOftenItIsBegun() {
        assertTrue(store.fetch(download(), {}))
        val dir = store.newest()!!
        val process = store
        repeat(3) { assertTrue(process.beginStart(dir)) } // dies

        assertTrue(store.beginStart(dir)) // dies again
        assertFalse(store.beginStart(dir))
    }

    @Test
    fun leavingTheAppWhileItStartsIsNotAFailure() {
        assertTrue(store.fetch(download(), {}))
        val dir = store.newest()!!
        repeat(5) {
            assertTrue(store.beginStart(dir))
            store.endStart()
        }
        assertArrayEquals(arrayOf("159.0.8154.80"), root.list())
    }

    @Test
    fun aStartThatWorksClearsAnEarlierFailure() {
        assertTrue(store.fetch(download(), {}))
        val dir = store.newest()!!
        repeat(3) {
            assertTrue(store.beginStart(dir)) // dies
            assertTrue(store.beginStart(dir))
            store.startWorked()
        }
    }
}
