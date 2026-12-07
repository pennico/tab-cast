// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ytdlp

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * yt-dlp's update, checked before it is used. youtubedl-android's own updater installs whatever file the GitHub release
 * names, trusting TLS alone, and the downloaded Python code then runs in this app with a copy of the page cookies.
 * Here the new file must come from yt-dlp's own GitHub releases, have the size the release lists and the SHA-256 the
 * release's SHA2-256SUMS gives for it. Anything else leaves the yt-dlp in use as it is.
 *
 * The checksum list comes from the same release, so this catches a broken or swapped download, not a release that
 * was itself replaced (that would need yt-dlp's signature on the list, SHA2-256SUMS.sig, checked against its key).
 *
 * [dir] is where youtubedl-android looks for the yt-dlp file (the folder its own updater wrote to). The new file is
 * written next to it and renamed over it only when it checks out. A run going on does NOT keep its old file: Python
 * reads the yt-dlp zip again by its name for every module it imports, so the swap would break it half-way. [whenIdle]
 * does the swap only while no yt-dlp runs (false: it couldn't wait that long; nothing is changed then).
 * [trusted]: the start every release file's address must have (tests point it at a local server).
 */
internal class YtDlpUpdate(private val apiUrl: String, private val dir: File, private val trusted: String = TRUSTED,
                           private val whenIdle: (swap: () -> Unit) -> Boolean = { it(); true }) {
    sealed class Outcome {
        data class UpToDate(val tag: String) : Outcome()
        data class Installed(val tag: String, val name: String) : Outcome()
        /** The release didn't check out; [why] in plain words. Nothing was changed. */
        data class Refused(val why: String) : Outcome()
    }

    private class TooBig(msg: String) : IOException(msg)

    /** Network trouble throws (nothing changed then either); a release that doesn't check out is [Outcome.Refused]. */
    fun run(installedTag: String?): Outcome {
        val part = File(dir, "$BIN.download")
        part.delete() // left by an update that didn't finish
        try {
            val rel = JSONObject(String(fetch(apiUrl, MAX_JSON), Charsets.UTF_8))
            val tag = rel.optString("tag_name").ifEmpty { return Outcome.Refused("the release has no version") }
            if (tag == installedTag) return Outcome.UpToDate(tag)
            val name = rel.optString("name").ifEmpty { tag }
            val assets = rel.optJSONArray("assets") ?: return Outcome.Refused("the release lists no files")
            var bin: JSONObject? = null
            var sums: JSONObject? = null
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                when (a.optString("name")) { BIN -> bin = a; SUMS -> sums = a }
            }
            if (bin == null) return Outcome.Refused("the release has no yt-dlp file")
            if (sums == null) return Outcome.Refused("the release has no checksum list")
            val binUrl = bin.optString("browser_download_url")
            val sumsUrl = sums.optString("browser_download_url")
            if (!binUrl.startsWith(trusted) || !sumsUrl.startsWith(trusted))
                return Outcome.Refused("the release's files are not on yt-dlp's GitHub page")
            val size = bin.optLong("size", -1)
            if (size <= 0 || size > MAX_BIN) return Outcome.Refused("the yt-dlp file has an unexpected size ($size bytes)")
            val want = expectedSha256(String(fetch(sumsUrl, MAX_SUMS), Charsets.UTF_8))
                ?: return Outcome.Refused("the checksum list has no line for the yt-dlp file")

            dir.mkdirs()
            val got = part.outputStream().use { out -> download(binUrl, out, size) }
            if (part.length() != size) return Outcome.Refused("the download has ${part.length()} bytes, the release says $size")
            if (!got.equals(want, ignoreCase = true)) return Outcome.Refused("the download doesn't match the release's SHA-256")
            var renamed = false
            if (!whenIdle { renamed = part.renameTo(File(dir, BIN)) })
                return Outcome.Refused(BUSY)
            if (!renamed) throw IOException("can't put the new yt-dlp in place")
            return Outcome.Installed(tag, name)
        } catch (e: TooBig) {
            return Outcome.Refused(e.message ?: "a download is too big")
        } finally {
            part.delete()
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 30_000; useCaches = false
            setRequestProperty("User-Agent", "TabCast-ytdlp-update") // GitHub's API refuses requests without one
            if (responseCode != 200) { disconnect(); throw IOException("HTTP $responseCode for ${url.substringAfterLast('/')}") }
        }

    private fun fetch(url: String, max: Long): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        download(url, bytes, max)
        return bytes.toByteArray()
    }

    /** GET [url] into [out], at most [max] bytes; returns the SHA-256 (hex) of what was read. */
    private fun download(url: String, out: OutputStream, max: Long): String {
        val c = open(url)
        try {
            if (c.contentLengthLong > max) throw TooBig("${url.substringAfterLast('/')} is bigger than expected")
            return c.inputStream.use { copy(it, out, max, url.substringAfterLast('/')) }
        } finally { c.disconnect() }
    }

    private fun copy(inp: InputStream, out: OutputStream, max: Long, what: String): String {
        val d = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        var n = 0L
        while (true) {
            val r = inp.read(buf); if (r < 0) break
            n += r
            if (n > max) throw TooBig("$what is bigger than expected")
            out.write(buf, 0, r); d.update(buf, 0, r)
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val TRUSTED = "https://github.com/yt-dlp/"
        const val BIN = "yt-dlp"            // the zip of Python code youtubedl-android runs (not yt-dlp_linux etc.)
        const val SUMS = "SHA2-256SUMS"
        /** [Outcome.Refused]'s reason when runs of yt-dlp went on for the whole wait (nothing is wrong with the release). */
        const val BUSY = "yt-dlp was busy finding a video for a minute; try the update again"

        /** [o] counts as the week's update check: all but [BUSY] (the automatic update then tries at the next start). */
        fun checked(o: Outcome) = !(o is Outcome.Refused && o.why == BUSY)
        private const val MAX_JSON = 2L shl 20
        private const val MAX_SUMS = 64L shl 10
        private const val MAX_BIN = 64L shl 20 // about 3 MB today

        /** The SHA-256 a sha256sum-style list ("<hex>  <name>", "*<name>" in binary mode) gives for [BIN], or null. */
        fun expectedSha256(list: String): String? = list.lineSequence().map { it.trim().split(Regex("\\s+"), limit = 2) }
            .firstOrNull { it.size == 2 && it[1].removePrefix("*") == BIN && it[0].matches(Regex("[0-9a-fA-F]{64}")) }
            ?.get(0)
    }
}
