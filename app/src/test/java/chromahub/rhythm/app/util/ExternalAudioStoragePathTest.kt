package chromahub.rhythm.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalAudioStoragePathTest {
    @Test fun sharedDescriptorKeepsTheWholePathAndUser() {
        val relative = "Download/827168 Digital Sexy - Til Death (Nightcore Mix)/audio.mp3"
        assertEquals("/storage/emulated/0/$relative", externalAudioStoragePath("/mnt/user/0/emulated/0/$relative"))
        assertEquals("/storage/emulated/10/$relative", externalAudioStoragePath("/mnt/pass_through/10/emulated/10/$relative"))
        assertEquals("/storage/ABCD-1234/$relative", externalAudioStoragePath("/mnt/media_rw/ABCD-1234/$relative"))
        assertEquals("/storage/emulated/0/$relative", externalAudioStoragePath("/storage/emulated/0/$relative"))
    }

    @Test fun privatePipesDeletedAndMismatchedUserPathsCannotSelectAnotherTrack() {
        listOf("pipe:[42]", "/data/user/0/provider/audio.mp3", "/storage/emulated/0/../audio.mp3",
            "/mnt/user/0/emulated/10/audio.mp3", "/storage/emulated/0/audio.mp3 (deleted)").forEach {
            assertNull(externalAudioStoragePath(it))
        }
    }
}
