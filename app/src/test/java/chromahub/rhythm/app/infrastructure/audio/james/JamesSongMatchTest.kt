package chromahub.rhythm.app.infrastructure.audio.james

import org.junit.Assert.*
import org.junit.Test

class JamesSongMatchTest {
    private val base = "03 Kicks - Daily [kicks-daily] / james.dsp.bluetooth"
    private val recording = "03 Kicks - Sia Power and Chandelier [kicks-sia]"
    private val artist = "03 Kicks - Sia Power Ultra [kicks-ultra]"
    private val genre = "03 Kicks - Latin Percussion [kicks-latin]"
    @Test fun songOutranksArtistAndGenre() {
        val names = listOf(genre, artist, recording, "02 QCY H3 - Sia Chandelier")
        assertEquals(recording, JamesSongMatch.choose(base, names, JamesSong("Chandelier","Sía","Latin")))
        assertNull(JamesSongMatch.choose(base, names, JamesSong("Other","Sia","Latin")))
        assertEquals(genre, JamesSongMatch.choose(base,names,JamesSong("Other","Someone","Latin")))
    }
    @Test fun requireSameFamilyAncAndWholeWords() {
        val name = "02 QCY H3 - Sia Power [ANC ON] [qcy-sia-anc-on]"
        val source = "02 QCY H3 - Daily [ANC ON] [qcy-daily] / james.dsp.bluetooth"
        val song = JamesSong("Alive","Sia","")
        assertEquals(name,JamesSongMatch.choose(source,listOf(name, name.replace("ANC ON","ANC OFF")),song))
        assertNull(JamesSongMatch.choose(base,listOf(name),song))
        assertNull(JamesSongMatch.choose(base,listOf("03 Kicks - Asia Pop"),song))
        assertNull(JamesSongMatch.choose("My unlabelled preset",listOf(artist),song))
    }
    @Test fun manualChoiceAndUnknownMetadataKeepFallback() {
        assertNull(JamesSongMatch.choose(artist+" / james.dsp.bluetooth",listOf(artist),JamesSong("Alive","Sia","")))
        assertNull(JamesSongMatch.choose(base,listOf(artist),JamesSong("","","unknown")))
    }
}
