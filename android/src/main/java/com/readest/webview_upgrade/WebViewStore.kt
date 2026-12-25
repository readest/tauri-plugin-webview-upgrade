package com.readest.webview_upgrade

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** One entry of `plugins.webview-upgrade.downloads` in the host's tauri.conf.json. */
internal data class WebViewDownload(
    val abi: String,
    val minSdk: Int,
    val version: String,
    val url: String,
    val size: Long,
    val unpackedSize: Long,
    val sha256: String,
)

internal class NoSpaceException(val missing: Long) : IOException("$missing bytes of storage missing")

internal fun majorOf(versionName: String?): Int =
    versionName?.takeWhile { it.isDigit() }?.toIntOrNull() ?: -1

internal val VERSION_ORDER = Comparator<String> { a, b ->
    val (x, y) = listOf(a, b).map { version -> version.split('.').map { it.toIntOrNull() ?: 0 } }
    (0 until maxOf(x.size, y.size)).map { x.getOrElse(it) { 0 }.compareTo(y.getOrElse(it) { 0 }) }
        .firstOrNull { it != 0 } ?: 0
}

/**
 * The WebViews downloaded for this app, each unpacked in [root]/<version>/ as
 * `base.apk` and `lib/<abi>/`. A folder with a plain version name is complete.
 */
internal class WebViewStore(private val root: File) {
    // Exists from the moment a start on the downloaded WebView begins until it
    // is known to have gone well, so finding it means the app died in between.
    private val starting = File(root, "starting")
    private val failed = File(root, "failed")
    private val rejected = File(root, "rejected")

    // [starting] is this process's own, not one left by a process that died.
    private var begun = false

    fun newest(): File? = root.listFiles { file -> file.isDirectory && !file.name.endsWith(".tmp") }
        ?.maxWithOrNull(compareBy(VERSION_ORDER) { it.name })

    fun pick(downloads: List<WebViewDownload>, abi: String, sdk: Int): WebViewDownload? {
        val bad = if (rejected.exists()) rejected.readText() else null
        return downloads.filter { it.abi == abi && it.minSdk <= sdk && it.version != bad }
            .maxWithOrNull(compareBy(VERSION_ORDER) { it.version })
    }

    fun keepOnly(dir: File?) {
        root.listFiles { file -> file.isDirectory && file != dir }?.forEach { it.deleteRecursively() }
    }

    fun clear() {
        root.deleteRecursively()
    }

    /** False once the app has died twice in a row while starting on [dir], which is then gone. */
    fun beginStart(dir: File): Boolean {
        if (!begun && starting.exists() && !failed.createNewFile()) {
            reject(dir)
            return false
        }
        begun = true
        starting.createNewFile()
        return true
    }

    /** Deletes a version that doesn't work on this device; [pick] never returns it again. */
    fun reject(dir: File) {
        startWorked()
        rejected.writeText(dir.name)
        dir.deleteRecursively()
    }

    fun endStart() {
        starting.delete()
    }

    fun startWorked() {
        starting.delete()
        failed.delete()
    }

    /**
     * Downloads, checks and unpacks [download]. Blocks. Returns false when
     * [cancelled]; what was downloaded so far is kept for the next attempt.
     */
    @Synchronized
    fun fetch(
        download: WebViewDownload,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean = { false },
    ): Boolean {
        val target = File(root, download.version)
        if (target.isDirectory) return true
        root.mkdirs()
        val zip = File(root, "${download.version}.zip")
        root.listFiles { file -> file.name.endsWith(".zip") && file != zip }?.forEach { it.delete() }
        val missing = download.size - zip.length() + download.unpackedSize - root.usableSpace
        if (missing > 0) throw NoSpaceException(missing)

        if (zip.length() < download.size && !receive(download, zip, progress, cancelled)) return false
        if (sha256(zip) != download.sha256) {
            zip.delete()
            throw IOException("${download.url} is not the expected file")
        }
        if (cancelled()) return false
        unpack(zip, target)
        zip.delete()
        return true
    }

    private fun receive(
        download: WebViewDownload,
        zip: File,
        progress: (Int) -> Unit,
        cancelled: () -> Boolean,
    ): Boolean {
        var received = zip.length()
        val connection = URL(download.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        if (received > 0) connection.setRequestProperty("Range", "bytes=$received-")
        try {
            val resumed = when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> true
                HttpURLConnection.HTTP_OK -> false
                else -> throw IOException("HTTP $code for ${download.url}")
            }
            if (!resumed) received = 0
            var shown = -1
            FileOutputStream(zip, resumed).use { out ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) return false
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        received += count
                        val percent = (received * 100 / download.size).toInt().coerceAtMost(100)
                        if (percent != shown) progress(percent)
                        shown = percent
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        return true
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun unpack(zip: File, target: File) {
        val temp = File(root, "${target.name}.tmp")
        temp.deleteRecursively()
        ZipInputStream(zip.inputStream().buffered()).use { input ->
            generateSequence { input.nextEntry }.filterNot { it.isDirectory }.forEach { entry ->
                val file = File(temp, entry.name)
                file.parentFile?.mkdirs()
                file.outputStream().use { input.copyTo(it) }
                // Android 14 refuses to load code from a writable file.
                file.setReadOnly()
            }
        }
        if (!temp.renameTo(target)) throw IOException("Could not move $temp")
    }
}
