package de.bcc.fotos.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Photo colours of old photos (without `x.col`), computed on the device from the preview. Stays only here (filesDir),
 * nothing goes to the server. Lines "id rrggbb"; above [max] those remembered first drop out.
 * Reading has no lock (the main thread reads per tile), storing holds nobody up.
 */
class ColorCache(private val file: File, private val max: Int = 200_000) {
    private val map = ConcurrentHashMap<String, Int>()
    private val order = ConcurrentLinkedQueue<String>()
    @Volatile private var dirty = false
    private val _version = MutableStateFlow(0)
    /** Goes up with every new colour – header and view are drawn again with it. */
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

    /** Signing out: nothing of the library stays. */
    fun clear() {
        map.clear(); order.clear(); dirty = false
        file.delete(); File(file.path + ".tmp").delete()
        _version.value = _version.value + 1
    }
}
