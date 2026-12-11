/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.util

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.IOException
import kotlin.io.path.createTempDirectory

class ArtistArtworkFilesTest {
    @Test fun aPickWinsOverADownloadAndSurvivesACloudRestoreWithoutIt() {
        val files = createTempDirectory("artist-choice").toFile()
        try {
            val downloads = File(files, ArtistArtworkFiles.CACHE).apply { mkdirs() }
            val old = File(downloads, ArtistArtworkFiles.fileName("A/B"))
            old.writeText("older image")
            assertEquals(old, ArtistArtworkFiles.current(files, "A/B"))
            val picked = ArtistArtworkFiles.saveSelection(files, "A/B", "chosen".byteInputStream())
            assertEquals(ArtistArtworkFiles.SELECTED, picked.parentFile?.name)
            assertEquals(picked, ArtistArtworkFiles.current(files, "a/b"))
            assertEquals("older image", old.readText())
            assertTrue(old.delete())
            assertEquals("chosen", ArtistArtworkFiles.current(files, "A/B")?.readText())
            assertNull(ArtistArtworkFiles.current(files, "A:B"))
        } finally {
            files.deleteRecursively()
        }
    }

    @Test fun aFailedCopyKeepsThePreviousPictureAndLeavesNoStagingFile() {
        val files = createTempDirectory("artist-choice").toFile()
        try {
            val selected = ArtistArtworkFiles.saveSelection(files, "Artist", "chosen".byteInputStream())
            val interrupted = object : InputStream() {
                override fun read(): Int = throw IOException("picker closed")
            }
            for (input in listOf(interrupted, "".byteInputStream())) {
                assertTrue(runCatching { ArtistArtworkFiles.saveSelection(files, "Artist", input) }.isFailure)
                assertEquals("chosen", selected.readText())
                assertEquals(listOf(selected), selected.parentFile?.listFiles()?.toList())
            }
        } finally {
            files.deleteRecursively()
        }
    }

    @Test fun unicodeAndPunctuationCollisionsReceiveDifferentPrivateFiles() {
        for ((a,b) in listOf("米" to "空", "AC/DC" to "AC:DC", "Björk" to "Bjork"))
            assertNotEquals(ArtistArtworkFiles.fileName(a), ArtistArtworkFiles.fileName(b))
    }
    @Test fun caseWhitespaceAndCanonicalUnicodeAreStable() {
        assertEquals(ArtistArtworkFiles.fileName("  BJÖRK "), ArtistArtworkFiles.fileName("Björk"))
        assertEquals(ArtistArtworkFiles.fileName("ＡＢＣ"), ArtistArtworkFiles.fileName("abc"))
    }
    @Test fun ambiguousLegacyOwnersCannotBothReceiveTheSameOldImage() {
        val owners = ArtistArtworkFiles.legacyOwners(listOf("A/B", "A:B"))
        assertFalse(ArtistArtworkFiles.canMigrate("A/B", owners[ArtistArtworkFiles.legacyName("A/B")].orEmpty()))
        assertTrue(ArtistArtworkFiles.canMigrate("Annie Lennox", setOf(ArtistArtworkFiles.key("Annie Lennox"))))
        assertFalse(ArtistArtworkFiles.canMigrate("米", setOf(ArtistArtworkFiles.key("米"))))
    }
    @Test fun filenamesCannotEscapeTheArtistCacheDirectory() {
        val name = ArtistArtworkFiles.fileName("../../a/b:")
        assertFalse(name.contains('/')); assertFalse(name.contains("..")); assertTrue(name.endsWith(".jpg"))
    }
    @Test fun onlyTheOldInternalCacheFileIsSubjectToMigration() {
        val directory = File("/app/artist_images")
        assertTrue(ArtistArtworkFiles.isLegacyFile("A/B", File(directory, "A_B.jpg"), directory))
        assertFalse(ArtistArtworkFiles.isLegacyFile("A/B", File("/Music/A_B.jpg"), directory))
        assertFalse(ArtistArtworkFiles.isLegacyFile("A/B", File(directory, ArtistArtworkFiles.fileName("A/B")), directory))
    }
}
