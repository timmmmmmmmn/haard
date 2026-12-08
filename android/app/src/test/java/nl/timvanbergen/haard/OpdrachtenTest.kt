package nl.timvanbergen.haard

import org.junit.Assert.assertEquals
import org.junit.Test

class OpdrachtenTest {

    @Test fun staatInHetNederlands() {
        assertEquals("Nee, die is uit", Opdrachten.vertaalStaat("Nee, die is off"))
        assertEquals("De lamp is niet bereikbaar", Opdrachten.vertaalStaat("De lamp is unavailable"))
    }
}
