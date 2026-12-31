package de.bcc.fotos.e2e

import java.io.IOException

// Typen, die der gemeinsame Kern (aus der BCC-App übernommen) erwartet.

/** Fehler der Schlüssel-/Store-API; `code` = HTTP-Status (0 = auf dem Gerät erkannt). Die Nachricht ist deutsch und anzeigbar. */
class E2eException(val code: Int, message: String) : IOException(message)

data class Item(val name: String, val dir: Boolean, val size: Long, val mtime: Long, val mime: String?, val path: String?, val by: String?)

data class TrashItem(val id: String, val name: String, val from: String, val deletedAt: Long, val dir: Boolean, val size: Long, val purgeAt: Long)
