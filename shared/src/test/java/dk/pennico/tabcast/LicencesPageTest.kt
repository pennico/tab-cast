// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * assets/licences.html (made by tools/make-licences.py) names every library the APKs contain, with its version, and
 * holds the licence texts and notices. When a library version changes, update THIRD_PARTY.md, the script's list and
 * the list below, then run the script again.
 */
class LicencesPageTest {
    private val root = File("..").canonicalFile
    private val page = File(root, "shared/src/main/assets/licences.html").readText()

    /** What the release builds resolve (`:app:dependencies` / `:tv:dependencies`, releaseRuntimeClasspath). */
    private val libraries = listOf(
        // tablet
        "youtubedl-android" to "0.18.1", "yt-dlp" to "", "CPython" to "3.12", "QuickJS" to "",
        "Jackson core, databind, annotations" to "2.18.12", "Commons Compress" to "1.27.1", "Commons IO" to "2.18.0",
        "Commons Lang" to "3.18.0", "Commons Codec" to "1.17.1", "FCast sender SDK" to "0.4.1", "JNA" to "5.13.0",
        "Material Components for Android" to "1.12.0", "Error Prone annotations" to "2.15.0",
        // TV
        "AndroidX Media3" to "1.9.4", "Guava" to "33.8.0-android", "failureaccess" to "1.0.3", "JSpecify annotations" to "1.0.1",
        // both
        "listenablefuture" to "1.0", "AndroidX" to "", "Kotlin standard library" to "2.0.21", "kotlinx.coroutines" to "1.9.0",
        "JetBrains annotations" to "23.0.0",
        // the bundled Python build (libpython.zip.so)
        "OpenSSL" to "3.5.2", "zlib" to "1.3.1", "bzip2" to "1.0.8", "XZ Utils" to "5.8.1", "SQLite" to "3.50.4",
        "Expat" to "2.7.3", "ncurses" to "6.5", "GNU Readline" to "8.3", "GNU dbm" to "1.26", "libcrypt" to "",
        "libandroid-support" to "", "libandroid-posix-semaphore" to "", "libc++_shared" to "", "cert.pem" to "",
        "PyCryptodome" to "3.23.0", "Mutagen" to "1.47.0",
    )

    @Test fun ownLicenceAndSource() {
        assertTrue(page.contains("Tab Cast is free software, GPL-3.0-or-later. Source code: " +
            "<a href=\"https://github.com/pennico/tab-cast\">https://github.com/pennico/tab-cast</a>"))
    }

    @Test fun namesEveryRuntimeLibraryWithItsVersion() {
        val rows = Regex("<tr><td>(.*?)</td>").findAll(page).map { it.groupValues[1] }.toList()
        for ((name, version) in libraries)
            assertTrue("$name $version in a row of the page", rows.any { it.contains(name) && it.contains(version) })
    }

    /** The versions the Gradle files pin are the ones on the page (a bump without running the script fails here). */
    @Test fun versionsMatchTheGradleFiles() {
        val gradle = listOf("app", "tv", "shared").joinToString("\n") { File(root, "$it/build.gradle.kts").readText() }
        val pinned = Regex("""(?m)^\s*(?:implementation|api)\("([\w.-]+):([\w.-]+):([\w.-]+)(?:@aar)?"\)""").findAll(gradle)
            .filter { !it.groupValues[1].startsWith("androidx.") } // one AndroidX row, without versions
            .map { it.groupValues[3] }.toMutableList()
        pinned += Regex("""require\("([\w.-]+)"\)""").findAll(gradle).map { it.groupValues[1] }
        pinned += Regex("""(?:strictly|prefer)\("([\w.-]+)"\)""").findAll(gradle).map { it.groupValues[1] }
        pinned += Regex("""val media3 = "([\w.-]+)"""").findAll(gradle).map { it.groupValues[1] }
        assertTrue(pinned.size > 10)
        val table = page.substringBefore("<h2 id=\"notices\">")
        for (v in pinned) assertTrue("version $v from the Gradle files on the page", table.contains(v))
    }

    @Test fun everyThirdPartyRowIsOnThePage() {
        val md = File(root, "THIRD_PARTY.md").readText().substringBefore("## Test data")
        val firstCells = Regex("""(?m)^\| ([^|]+?) \|""").findAll(md).map { it.groupValues[1] }
            .filter { it != "Component" && it != "List" && !it.startsWith("---") }.toList()
        assertTrue(firstCells.size > 15)
        val text = page.replace(Regex("<[^>]+>"), "").replace("&quot;", "\"").replace("&#x27;", "'").replace("&amp;", "&")
        for (c in firstCells) assertTrue("THIRD_PARTY.md row \"$c\" on the page", text.contains(c.replace("`", "")))
    }

    @Test fun licenceTextsAndNotices() {
        for (t in listOf("GNU GENERAL PUBLIC LICENSE", "Version 3, 29 June 2007", "Apache License", "Version 2.0, January 2004",
            "PYTHON SOFTWARE FOUNDATION LICENSE VERSION 2", "This is free and unencumbered software released into the public domain",
            "Copyright (c) 2023 FUTO", "Fabrice Bellard", "Anthony Green", "Werner Randelshofer", "Raffaello Giulietti",
            "Boost Software License", "The EasyList authors", "creativecommons.org/licenses/by-sa/3.0",
            "Apache Commons Compress\nCopyright", "Apache Commons IO\nCopyright", "Apache Commons Lang\nCopyright",
            "Apache Commons Codec\nCopyright", "# Jackson JSON processor", "Java Native Access (JNA) is licensed",
            "Mozilla Public License Version 2.0", "Julian R Seward", "Thai Open Source Software Center", "Thomas E. Dickey",
            "Jean-loup Gailly", "Rich Felker", "The Android Open Source Project", "PyCryptodome is partially in the public domain",
            "Brian Smith", "Isis Agora Lovecruft", "Tokio Contributors", "Carl Lerche", "UNICODE LICENSE V3",
            "Luka Zakraj"))
            assertTrue("$t on the page", page.contains(t))
    }

    /** Every crate of the FCast SDK's table is on the page, and each one not used under Apache-2.0 has its notice. */
    @Test fun rustCratesAndTheirNotices() {
        val md = File(root, "THIRD_PARTY.md").readText().substringAfter("### Rust crates in the FCast sender SDK")
            .substringBefore("\n## ")
        val crates = Regex("""(?m)^\| ([\w-]+) \| ([0-9][\w.+-]*) \| (.+?) \|$""").findAll(md)
            .map { Triple(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }.toList()
        assertTrue(crates.size > 50)
        val rows = Regex("<tr>(.*?)</tr>").findAll(page).map { it.groupValues[1] }.toList()
        val headings = Regex("<h3>(.*?)</h3>").findAll(page.substringAfter("<h2 id=\"notices\">")).map { it.groupValues[1] }.toList()
        for ((name, version, licence) in crates) {
            assertTrue("crate $name $version in a row", rows.any { it.contains("<td>$name</td><td>$version</td>") })
            val apache = licence.split(" OR ").any { it.trim() == "Apache-2.0" || it.trim().startsWith("Apache-2.0 WITH") }
            if (apache || "Unlicense" in licence || "MPL-2.0" in licence) continue
            val noticed = headings.any { h -> h.contains(Regex("""(^|[ ,])${Regex.escape(name)}([ ,]|$)""")) ||
                (name.startsWith("icu_") && h.contains("icu_*")) }
            assertTrue("notice of crate $name ($licence) on the page", noticed)
        }
        for (t in listOf("<td>ring</td><td>0.17.14</td>", "<td>rustls-webpki</td><td>0.103.8</td>", "<td>untrusted</td><td>0.9.0</td>",
            "<td>tokio</td><td>1.48.0</td>", "<td>icu_normalizer</td><td>2.1.1</td>", "<td>uniffi_core</td><td>0.29.5</td>"))
            assertTrue("$t on the page", page.contains(t))
    }

    @Test fun offlineAndScriptFree() {
        for (t in listOf("<script", "<img", "<link", "<iframe", "<object", "<embed", " src=", "@import"))
            assertFalse("$t on the page", page.contains(t, ignoreCase = true))
        assertFalse("event handler attributes", Regex("""<[^>]*\son\w+\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(page))
    }
}
