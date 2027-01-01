package de.bcc.fotos.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Back up photos" and "Delete after the backup" are only switched off when somebody else signs in. */
class OtherPersonTest {
    @Test fun andererName() = assertTrue(otherPerson("anna", "ben"))

    @Test fun gleicherName() {
        assertFalse(otherPerson("anna", "anna"))
        assertFalse(otherPerson("Anna", "anna"))
    }

    @Test fun ersteAnmeldung() = assertFalse(otherPerson("", "anna"))
}
