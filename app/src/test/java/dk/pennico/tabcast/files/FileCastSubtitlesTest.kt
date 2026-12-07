// SPDX-License-Identifier: GPL-3.0-or-later
package dk.pennico.tabcast.files

import dk.pennico.tabcast.link.Subtitles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/** A subtitle file next to a film is only read when it can be one: a huge file with a subtitle name is skipped unread. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileCastSubtitlesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(name: String, size: Long): File =
        File(tmp.root, name).also { RandomAccessFile(it, "rw").use { f -> f.setLength(size) } }

    @Test fun aSameNameSubtitleFileIsFound() {
        val film = file("Film.mkv", 1000)
        file("Film.srt", 2000)
        assertEquals("Film.srt", FileCast.findSubtitles(film.path)?.name)
    }

    @Test fun aHugeFileWithASubtitleNameIsSkipped() {
        val film = file("Film.mkv", 1000)
        file("Film.srt", Subtitles.MAX_BYTES + 1L)
        assertNull(FileCast.findSubtitles(film.path))
        file("Film.en.srt", Subtitles.MAX_BYTES + 1L)
        file("Film.da.srt", 3000)
        assertEquals("the small one in the folder", "Film.da.srt", FileCast.findSubtitles(film.path)?.name)
    }
}
