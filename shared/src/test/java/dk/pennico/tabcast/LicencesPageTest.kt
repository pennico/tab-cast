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
        "AndroidX Media3" to "1.9.4", "Guava" to "-android", "failureaccess" to "1.0.3", "JSpecify annotations" to "1.0.1",
        // both
        "listenablefuture" to "1.0", "AndroidX" to "", "Kotlin standard library" to "2.0.21", "kotlinx.coroutines" to "1.9.0",
        "JetBrains annotations" to "23.0.0",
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
            "Apache Commons Codec\nCopyright", "# Jackson JSON processor", "Java Native Access (JNA) is licensed"))
            assertTrue("$t on the page", page.contains(t))
    }

    @Test fun offlineAndScriptFree() {
        for (t in listOf("<script", "<img", "<link", "<iframe", "<object", "<embed", " src=", "@import"))
            assertFalse("$t on the page", page.contains(t, ignoreCase = true))
        assertFalse("event handler attributes", Regex("""<[^>]*\son\w+\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(page))
    }
}
