package de.bcc.fotos.e2e

import java.io.IOException

// Types that the shared core (taken over from the BCC app) expects.

/** Error of the key/store API; `code` = HTTP status (0 = noticed on the device). The message is German and can be shown. */
class E2eException(val code: Int, message: String) : IOException(message)

data class Item(val name: String, val dir: Boolean, val size: Long, val mtime: Long, val mime: String?, val path: String?, val by: String?)

data class TrashItem(val id: String, val name: String, val from: String, val deletedAt: Long, val dir: Boolean, val size: Long, val purgeAt: Long)
