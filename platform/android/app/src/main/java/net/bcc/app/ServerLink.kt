package net.bcc.app

import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The button "App verbinden" on the last page of the server setup opens "bccserver:<address>/<code>", the text of the QR code.
 * It fills in the sign-in page like a scan. Any website can hold such a link, so only addresses inside a home network count.
 */
object ServerLink {
    private val HOME = Regex("(10|192\\.168|172\\.(1[6-9]|2[0-9]|3[01]))(\\.[0-9]{1,3}){2,3}")
    val server = MutableStateFlow<Pair<String, String>?>(null)

    fun parse(link: String?): Pair<String, String>? = serverQr(link ?: "")?.takeIf { HOME.matches(it.first) }

    fun opened(intent: Intent) {
        parse(intent.dataString)?.let { server.value = it }
    }
}
