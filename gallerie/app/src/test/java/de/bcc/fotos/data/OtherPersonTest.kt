package de.bcc.fotos.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Nur wenn sich jemand anderes anmeldet, gehen „Fotos sichern“ und „Nach dem Sichern löschen“ aus. */
class OtherPersonTest {
    @Test fun andererName() = assertTrue(otherPerson("anna", "ben"))

    @Test fun gleicherName() {
        assertFalse(otherPerson("anna", "anna"))
        assertFalse(otherPerson("Anna", "anna"))
    }

    @Test fun ersteAnmeldung() = assertFalse(otherPerson("", "anna"))
}
