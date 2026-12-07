// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.ytdlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * youtubedl-android runs on newer Jackson, Commons Compress, Commons IO and Commons Lang than it asks for (the old
 * ones have published advisories), and its unpacking code still works with them. These are on the library's runtime
 * path only, so they are reached by name.
 */
class YtDlpLibrariesTest {
    /** The version in the file name of the jar [cls] is loaded from, as numbers. */
    private fun versionOf(cls: String): List<Int> {
        val jar = Class.forName(cls).protectionDomain.codeSource.location.path.substringAfterLast('/')
        val v = Regex("-(\\d+(?:\\.\\d+)+)\\.jar$").find(jar)?.groupValues?.get(1) ?: error("no version in $jar")
        return v.split('.').map { it.toInt() }
    }

    private fun atLeast(cls: String, min: String) {
        val have = versionOf(cls)
        val want = min.split('.').map { it.toInt() }
        val cmp = have.zip(want).map { (a, b) -> a.compareTo(b) }.firstOrNull { it != 0 } ?: (have.size - want.size).coerceAtMost(0)
        assertTrue("${cls.substringAfterLast('.')} ${have.joinToString(".")} is older than $min", cmp >= 0)
    }

    @Test fun newerVersionsThanTheLibraryAsksFor() {
        atLeast("com.fasterxml.jackson.databind.ObjectMapper", "2.18.12")
        atLeast("com.fasterxml.jackson.core.JsonParser", "2.18.12")
        atLeast("com.fasterxml.jackson.annotation.JsonProperty", "2.18.12")
        atLeast("org.apache.commons.compress.archivers.zip.ZipFile", "1.27.1")
        atLeast("org.apache.commons.io.FileUtils", "2.18.0")
        atLeast("org.apache.commons.lang3.StringUtils", "3.18.0")
    }

    @Test fun theLibrarysUnpackingStillWorks() {
        val tmp = Files.createTempDirectory("ytdlp-unzip").toFile()
        try {
            val zip = File(tmp, "python.zip")
            ZipOutputStream(zip.outputStream()).use { z ->
                z.putNextEntry(ZipEntry("usr/lib/")); z.closeEntry()
                z.putNextEntry(ZipEntry("usr/lib/a.txt")); z.write("one".toByteArray()); z.closeEntry()
                z.putNextEntry(ZipEntry("usr/bin/b")); z.write(ByteArray(70_000) { it.toByte() }); z.closeEntry()
            }
            val zu = Class.forName("com.yausername.youtubedl_common.utils.ZipUtils")
            val inst = zu.getField("INSTANCE").get(null)
            val out = File(tmp, "out")
            zu.getMethod("unzip", File::class.java, File::class.java).invoke(inst, zip, out)
            assertEquals("one", File(out, "usr/lib/a.txt").readText())
            assertEquals(70_000L, File(out, "usr/bin/b").length())
            // The yt-dlp file and the Python zip are copied and removed with Commons IO.
            val fu = Class.forName("org.apache.commons.io.FileUtils")
            val copy = File(tmp, "copy/yt-dlp")
            fu.getMethod("copyInputStreamToFile", java.io.InputStream::class.java, File::class.java).invoke(null, zip.inputStream(), copy)
            assertEquals(zip.length(), copy.length())
            fu.getMethod("deleteDirectory", File::class.java).invoke(null, out)
            assertTrue(!out.exists())
        } finally { tmp.deleteRecursively() }
    }
}
