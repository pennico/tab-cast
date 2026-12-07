// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ytdlp

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections

/**
 * yt-dlp's update is installed only when the file has the size the release lists and the SHA-256 of its checksum list,
 * and comes from yt-dlp's own release page; else the yt-dlp in use stays as it was. A fake release site on a local port.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class YtDlpUpdateTest {
    private lateinit var server: ServerSocket
    private lateinit var dir: File
    private val files = Collections.synchronizedMap(HashMap<String, ByteArray>())
    private val asked = Collections.synchronizedList(ArrayList<String>())
    private val base get() = "http://127.0.0.1:${server.localPort}/yt-dlp/"
    private val installed get() = File(dir, "yt-dlp")
    private val newBin = ByteArray(5000) { (it * 7).toByte() }
    private val oldBin = "the yt-dlp in use".toByteArray()

    @Before fun start() {
        dir = Files.createTempDirectory("ytdlp-update").toFile()
        installed.writeBytes(oldBin)
        server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        Thread {
            while (!server.isClosed) {
                val c = try { server.accept() } catch (e: Exception) { break }
                c.use {
                    val path = it.getInputStream().bufferedReader().readLine()?.split(' ')?.getOrNull(1) ?: return@use
                    asked += path
                    val body = files[path]
                    val head = if (body == null) "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n"
                        else "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n"
                    it.getOutputStream().apply { write("${head}Connection: close\r\n\r\n".toByteArray()); body?.let { b -> write(b) }; flush() }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    @After fun stop() { server.close(); dir.deleteRecursively() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun asset(name: String, size: Int, url: String = "${base}releases/download/2026.12.01/$name") =
        """{"name":"$name","size":$size,"browser_download_url":"$url"}"""

    /** A release with the yt-dlp file [served] and a checksum list [sums]; [assets] in place of the usual two. */
    private fun release(served: ByteArray = newBin, listedSize: Int = newBin.size,
                        sums: String = "${sha(ByteArray(3))}  yt-dlp.exe\n${sha(newBin)}  yt-dlp\n${sha(ByteArray(4))}  yt-dlp_linux\n",
                        assets: List<String> = listOf(asset("yt-dlp", listedSize), asset("SHA2-256SUMS", sums.length))) {
        files["/yt-dlp/api/latest"] = """{"tag_name":"2026.12.01","name":"yt-dlp 2026.12.01","assets":[${assets.joinToString(",")}]}""".toByteArray()
        files["/yt-dlp/releases/download/2026.12.01/yt-dlp"] = served
        files["/yt-dlp/releases/download/2026.12.01/SHA2-256SUMS"] = sums.toByteArray()
    }

    private fun update(installedTag: String? = "2026.11.01") = YtDlpUpdate("${base}api/latest", dir, trusted = base).run(installedTag)

    private fun assertKeptOld(r: YtDlpUpdate.Outcome) {
        assertTrue("refused, not $r", r is YtDlpUpdate.Outcome.Refused)
        assertArrayEquals("the yt-dlp in use stays", oldBin, installed.readBytes())
        assertEquals("no half download left", listOf("yt-dlp"), dir.list()!!.toList())
    }

    @Test fun aReleaseThatChecksOutIsInstalled() {
        release()
        val r = update()
        assertTrue("installed, not $r", r is YtDlpUpdate.Outcome.Installed)
        assertEquals("2026.12.01", (r as YtDlpUpdate.Outcome.Installed).tag)
        assertArrayEquals(newBin, installed.readBytes())
        assertEquals(listOf("yt-dlp"), dir.list()!!.toList())
    }

    @Test fun aDownloadWithAnotherChecksumIsNotUsed() {
        release(served = newBin.copyOf().also { it[100] = (it[100] + 1).toByte() })
        assertKeptOld(update())
    }

    @Test fun aDownloadOfAnotherSizeIsNotUsed() {
        release(listedSize = newBin.size - 10) // the server sends more than the release lists
        assertKeptOld(update())
        release(listedSize = newBin.size + 10) // the server sends less
        assertKeptOld(update())
    }

    @Test fun noChecksumListNoUpdate() {
        release(assets = listOf(asset("yt-dlp", newBin.size)))
        assertKeptOld(update())
        assertFalse("the file isn't even fetched", asked.any { it.endsWith("/yt-dlp") })
    }

    @Test fun aChecksumListWithoutTheFileNoUpdate() {
        release(sums = "${sha(newBin)}  yt-dlp_linux\n${sha(newBin)}  yt-dlp.exe\n")
        assertKeptOld(update())
    }

    @Test fun filesFromElsewhereAreNotFetched() {
        release(assets = listOf(asset("yt-dlp", newBin.size, url = "http://127.0.0.1:${server.localPort}/other/yt-dlp"),
            asset("SHA2-256SUMS", 100)))
        files["/other/yt-dlp"] = newBin // it would check out: only where it comes from is wrong
        assertKeptOld(update())
        assertEquals("only the release list was read", listOf("/yt-dlp/api/latest"), asked.toList())
    }

    /**
     * The swap of the checked file happens only inside [YtDlpUpdate]'s whenIdle (see [YtDlpRunsTest] for the wait for
     * running yt-dlp), and when whenIdle says it couldn't, nothing is changed.
     */
    @Test fun theFileIsSwappedOnlyInsideWhenIdle() {
        release()
        var installedWhenSwapped: ByteArray? = null
        val r = YtDlpUpdate("${base}api/latest", dir, trusted = base, whenIdle = { swap ->
            assertArrayEquals("nothing swapped before", oldBin, installed.readBytes())
            swap(); installedWhenSwapped = installed.readBytes(); true
        }).run("2026.11.01")
        assertTrue("installed, not $r", r is YtDlpUpdate.Outcome.Installed)
        assertArrayEquals(newBin, installedWhenSwapped)
        val busy = YtDlpUpdate("${base}api/latest", dir.also { installed.writeBytes(oldBin) }, trusted = base,
            whenIdle = { false }).run("2026.11.01")
        assertKeptOld(busy)
        assertFalse("busy isn't the week's check: the automatic update tries again", YtDlpUpdate.checked(busy))
        assertTrue(YtDlpUpdate.checked(r))
        assertTrue(YtDlpUpdate.checked(YtDlpUpdate.Outcome.Refused("the download doesn't match the release's SHA-256")))
    }

    @Test fun sameVersionDownloadsNothing() {
        release()
        assertTrue(update(installedTag = "2026.12.01") is YtDlpUpdate.Outcome.UpToDate)
        assertArrayEquals(oldBin, installed.readBytes())
        assertEquals(listOf("/yt-dlp/api/latest"), asked.toList())
    }

    @Test fun checksumListFormats() {
        val h = "ab".repeat(32)
        assertEquals(h, YtDlpUpdate.expectedSha256("$h  yt-dlp\n"))
        assertEquals(h, YtDlpUpdate.expectedSha256("${"cd".repeat(32)}  yt-dlp.tar.gz\n$h *yt-dlp\n"))
        assertNull(YtDlpUpdate.expectedSha256("$h  yt-dlp_linux\nnot-a-hash  yt-dlp\n"))
    }
}
