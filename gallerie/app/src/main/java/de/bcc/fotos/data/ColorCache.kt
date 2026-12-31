package de.bcc.fotos.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Fotofarben alter Fotos (ohne `x.col`), auf dem Gerät aus der Vorschau gerechnet. Bleibt nur hier (filesDir),
 * nichts geht an den Server. Zeilen „id rrggbb“; über [max] fallen die zuerst gemerkten heraus.
 * Lesen ist ohne Sperre (der Bildschirm-Thread liest pro Kachel), Speichern hält niemanden auf.
 */
class ColorCache(private val file: File, private val max: Int = 200_000) {
    private val map = ConcurrentHashMap<String, Int>()
    private val order = ConcurrentLinkedQueue<String>()
    @Volatile private var dirty = false
    private val _version = MutableStateFlow(0)
    /** Steigt bei jeder neuen Farbe – Kopf und Ansicht zeichnen sich damit neu. */
    val version: StateFlow<Int> = _version

    fun get(key: String): Int? = map[key]

    fun put(key: String, rgb: Int) {
        val v = rgb and 0xFFFFFF
        val old = map.put(key, v)
        if (old == v) return
        if (old == null) {
            order.add(key)
            while (map.size > max) order.poll()?.let { map.remove(it) } ?: break
        }
        dirty = true
        _version.value = _version.value + 1
    }

    suspend fun load() = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext
        runCatching {
            file.forEachLine { line ->
                val sp = line.indexOf(' ')
                if (sp > 0) line.substring(sp + 1).toIntOrNull(16)?.let { v ->
                    val k = line.substring(0, sp)
                    if (map.putIfAbsent(k, v) == null) order.add(k)
                }
            }
        }
        while (map.size > max) order.poll()?.let { map.remove(it) } ?: break
        _version.value = _version.value + 1
    }

    suspend fun save() = withContext(Dispatchers.IO) {
        dirty = false
        val tmp = File(file.path + ".tmp")
        tmp.bufferedWriter().use { w ->
            for (k in order) {
                val v = map[k] ?: continue
                w.write(k); w.write(" "); w.write(Integer.toHexString(v)); w.write("\n")
            }
        }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    suspend fun saveIfDirty() { if (dirty) save() }

    /** Abmelden: nichts von der Bibliothek bleibt. */
    fun clear() {
        map.clear(); order.clear(); dirty = false
        file.delete(); File(file.path + ".tmp").delete()
        _version.value = _version.value + 1
    }
}
