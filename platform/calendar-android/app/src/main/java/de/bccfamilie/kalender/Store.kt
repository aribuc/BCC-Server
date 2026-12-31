package de.bccfamilie.kalender

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Local copy: the encrypted blobs exactly as on the server, plus the changes not sent yet (outbox). */
private class Db(c: Context) : SQLiteOpenHelper(c, Store.NAME, null, 1) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE cal (id TEXT PRIMARY KEY, owner TEXT NOT NULL, role TEXT NOT NULL, blob TEXT NOT NULL, key TEXT NOT NULL, members TEXT NOT NULL, seq INTEGER NOT NULL)")
        d.execSQL("CREATE TABLE ev (id TEXT PRIMARY KEY, calendar TEXT NOT NULL, blob TEXT NOT NULL, seq INTEGER NOT NULL, by TEXT NOT NULL, deleted INTEGER NOT NULL)")
        d.execSQL("CREATE TABLE outbox (id TEXT PRIMARY KEY, op TEXT NOT NULL, base INTEGER, ver INTEGER NOT NULL)")
        d.execSQL("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
    }

    override fun onUpgrade(d: SQLiteDatabase, old: Int, new: Int) {}
}

data class KeyChange(val user: String, val pub: String, val old: String)

data class State(
    val loaded: Boolean = false,
    val cals: List<Cal> = emptyList(),
    val events: List<Ev> = emptyList(),          // all, also the deleted ones (trash)
    val hidden: Set<String> = emptySet(),
    val colors: Map<String, Int> = emptyMap(),   // own color per calendar (only on this phone)
    val syncing: Boolean = false,
    val lastSync: Long = 0,
    val offline: String? = null,
    /** The server does not know the sign-in of this phone any more: nothing is sent or fetched until the person signs in again. */
    val signedOut: Boolean = false,
    val pending: Int = 0,
    val keyChanges: List<KeyChange> = emptyList(),
    /** What the views draw. The same object as before when only the state of the sync changed. */
    val shown: Shown = Shown(cals, events, hidden, colors),
) {
    fun cal(id: String) = cals.firstOrNull { it.id == id }
    fun colorOf(calId: String): Int = shown.colorOf(calId)
    fun colorOf(ev: Ev): Int = shown.colorOf(ev)
    fun event(id: String) = events.firstOrNull { it.id == id }
    val writable get() = cals.filter { it.writable && !it.local }
}

sealed interface Change {
    data class Put(val ev: Ev) : Change
    data class Del(val ev: Ev) : Change
}

object Store {
    const val NAME = "kalender.db"
    const val HOLIDAYS = "holidays"
    const val FAMILY = "familie-kalender"

    private lateinit var app: Context
    private var helper: Db? = null
    private val lock = Mutex()
    private val syncLock = Mutex()
    private val wrapCache = HashMap<String, ByteArray>()               // wrapped key -> calendar key
    private val evCache = HashMap<String, Pair<String, Ev>>()          // id -> (blob, decrypted)
    private val NO_KEY = ByteArray(0)                                 // always the same one: calendars are compared with it
    private var undo: List<Change>? = null

    /** Counts up when somebody signs out. What a running sync still brings back after that must not get into the emptied storage: the next
     *  person on this phone would go on from its cursor and never see their older events. */
    @Volatile private var account = 0
    private class SignedOut : Exception()
    private suspend inline fun <T> locked(mine: Int, block: () -> T): T = lock.withLock { if (mine != account) throw SignedOut(); block() }

    val state = MutableStateFlow(State())
    /** Short messages for the snackbar (conflicts, errors). */
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 16)

    fun init(c: Context) { app = c.applicationContext }
    private fun db(): SQLiteDatabase = (helper ?: Db(app).also { helper = it }).writableDatabase
    val canUndo get() = undo != null

    // ---------------------------------------------------------------- reading
    suspend fun load() = withContext(Dispatchers.IO) { lock.withLock { publish() } }

    private fun kv(k: String): String? = db().rawQuery("SELECT v FROM kv WHERE k = ?", arrayOf(k)).use { if (it.moveToFirst()) it.getString(0) else null }
    private fun setKv(k: String, v: String) {
        db().insertWithOnConflict("kv", null, ContentValues().apply { put("k", k); put("v", v) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun members(s: String): List<Member> = JSONArray(s).let { a ->
        (0 until a.length()).map { a.getJSONObject(it).let { m -> Member(m.getString("user"), m.getString("role")) } }
    }

    /** Decrypt everything into [state] (call with the lock held). */
    private fun publish() {
        val id = Secure.identity(app)
        if (id == null) { state.update { State(loaded = true) }; return }
        val d = db()
        val me = Secure.user(app)
        val cals = mutableListOf<Cal>()
        d.rawQuery("SELECT id, owner, role, blob, key, members FROM cal", null).use { c ->
            while (c.moveToNext()) {
                val cid = c.getString(0)
                runCatching {
                    val wrapped = c.getString(4)
                    val k = wrapCache.getOrPut(wrapped) { Crypto.unwrap(id.priv, wrapped, "ck:$cid") }
                    val meta = JSONObject(String(Crypto.open(k, c.getString(3), "cal:$cid")))
                    cals += Cal(cid, c.getString(1), c.getString(2), meta.optString("name", "Kalender"),
                        meta.optInt("color", PALETTE[6].second), meta.optBoolean("family"), members(c.getString(5)), k)
                }
            }
        }
        val holidays = prefs().getString("holidays", "") ?: ""
        if (holidays != "off") cals += Cal(HOLIDAYS, "", "reader", "Feiertage", PALETTE[5].second, false, emptyList(), NO_KEY, local = true)
        cals.sortWith(compareBy({ !it.family }, { it.local }, { it.owner != me }, { it.name.lowercase() }))
        val keyOf = cals.associate { it.id to it.key }
        val events = mutableListOf<Ev>()
        val seen = HashSet<String>()
        d.rawQuery("SELECT id, calendar, blob, seq, by, deleted FROM ev", null).use { c ->
            while (c.moveToNext()) {
                val eid = c.getString(0)
                val cal = c.getString(1)
                val blob = c.getString(2)
                val k = keyOf[cal] ?: continue
                seen += eid
                val cached = evCache[eid]
                val base = if (cached != null && cached.first == blob) cached.second
                else runCatching { Ev.fromJson(eid, cal, String(Crypto.open(k, blob, "ev:$cal:$eid"))) }.getOrNull()?.also { evCache[eid] = blob to it }
                    ?: continue
                events += base.copy(calendar = cal, seq = c.getLong(3), by = c.getString(4), deleted = c.getInt(5) == 1)
            }
        }
        evCache.keys.retainAll(seen)
        val pending = d.rawQuery("SELECT COUNT(*) FROM outbox", null).use { it.moveToFirst(); it.getInt(0) }
        val p = prefs()
        // the usual case after a sync: nothing new. Then the views keep what they have, and nothing is worked out or drawn again
        val before = state.value.shown
        val shown = before.unlessSame(Shown(cals, events, p.getStringSet("hidden", emptySet())!!.toSet(),
            cals.mapNotNull { c -> p.getInt("color:${c.id}", 0).takeIf { v -> v != 0 }?.let { v -> c.id to v } }.toMap(), holidays))
        if (shown !== before) shown.prepare(before)     // here in the background, not while drawing
        val lastSync = kv("lastSync")?.toLongOrNull() ?: 0
        state.update {
            it.copy(loaded = true, cals = shown.cals, events = shown.events, hidden = shown.hidden, colors = shown.colors, shown = shown,
                pending = pending, lastSync = lastSync)
        }
    }

    fun prefs() = Secure.prefs(app)

    // ---------------------------------------------------------------- local settings
    suspend fun setHidden(calId: String, hidden: Boolean) = withContext(Dispatchers.IO) {
        val cur = prefs().getStringSet("hidden", emptySet())!!.toMutableSet()
        if (hidden) cur += calId else cur -= calId
        prefs().edit().putStringSet("hidden", cur).apply()
        lock.withLock { publish() }
        Reminders.schedule(app)
    }

    suspend fun setLocalColor(calId: String, color: Int) = withContext(Dispatchers.IO) {
        prefs().edit().putInt("color:$calId", color).apply()
        lock.withLock { publish() }
    }

    suspend fun setHolidays(state: String) = withContext(Dispatchers.IO) {
        prefs().edit().putString("holidays", state).apply()
        lock.withLock { publish() }
    }

    // ---------------------------------------------------------------- local changes (work offline)
    private fun calKey(calId: String): ByteArray =
        state.value.cal(calId)?.takeIf { !it.local }?.key ?: throw IllegalStateException("Kalender nicht gefunden.")

    private fun seal(ev: Ev): String = Crypto.seal(calKey(ev.calendar), ev.toJson().toByteArray(), "ev:${ev.calendar}:${ev.id}")

    private fun queue(d: SQLiteDatabase, id: String, op: String, base: Long?) {
        val exists = d.rawQuery("SELECT 1 FROM outbox WHERE id = ?", arrayOf(id)).use { it.moveToFirst() }
        if (exists) d.execSQL("UPDATE outbox SET op = ?, ver = ver + 1 WHERE id = ?", arrayOf(op, id))
        else d.insert("outbox", null, ContentValues().apply {
            put("id", id); put("op", op); if (base != null && base > 0) put("base", base) else putNull("base"); put("ver", 1)
        })
    }

    /** Apply changes locally, queue them for the server, remember the opposite for "Rückgängig". */
    suspend fun apply(changes: List<Change>, undoable: Boolean = true) {
        if (changes.isEmpty()) return
        withContext(Dispatchers.IO) {
            lock.withLock {
                val me = Secure.user(app) ?: ""
                val now = System.currentTimeMillis()
                val before = state.value.events.associateBy { it.id }
                val inverse = mutableListOf<Change>()
                val d = db()
                d.beginTransaction()
                try {
                    for (ch in changes) when (ch) {
                        is Change.Put -> {
                            val old = before[ch.ev.id]
                            val ev = ch.ev.copy(created = if (ch.ev.created == 0L) now else ch.ev.created, updated = now, deleted = false)
                            if (old != null && old.calendar != ev.calendar) evCache.remove(ev.id)
                            d.insertWithOnConflict("ev", null, ContentValues().apply {
                                put("id", ev.id); put("calendar", ev.calendar); put("blob", seal(ev)); put("seq", old?.seq ?: 0L)
                                put("by", me); put("deleted", 0)
                            }, SQLiteDatabase.CONFLICT_REPLACE)
                            queue(d, ev.id, "put", old?.seq)
                            inverse += if (old == null || old.deleted) Change.Del(ev) else Change.Put(old)
                        }
                        is Change.Del -> {
                            val old = before[ch.ev.id] ?: continue
                            if (old.deleted) continue
                            d.execSQL("UPDATE ev SET deleted = 1, by = ? WHERE id = ?", arrayOf(me, old.id))
                            queue(d, old.id, "del", old.seq)
                            inverse += Change.Put(old)
                        }
                    }
                    d.setTransactionSuccessful()
                } finally { d.endTransaction() }
                if (undoable) undo = inverse.reversed()
                publish()
            }
        }
        SyncWorker.soon(app)
        SystemCal.soon(app)
        Reminders.schedule(app)
    }

    suspend fun put(ev: Ev) = apply(listOf(Change.Put(ev)))
    suspend fun delete(ev: Ev) = apply(listOf(Change.Del(ev)))

    suspend fun undo(): Boolean {
        val u = undo ?: return false
        undo = null
        apply(u, undoable = false)
        return true
    }

    // ---------------------------------------------------------------- sync
    private data class Out(val id: String, val op: String, val base: Long?, val ver: Int, val calendar: String?, val blob: String?)

    /** Send the outbox. 409: the server's version wins (someone else changed it in the meantime). */
    private suspend fun flush(mine: Int) {
        while (true) {
            val rows = locked(mine) {
                db().rawQuery("SELECT o.id, o.op, o.base, o.ver, e.calendar, e.blob FROM outbox o LEFT JOIN ev e ON e.id = o.id LIMIT 50", null).use { c ->
                    buildList { while (c.moveToNext()) add(Out(c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getLong(2), c.getInt(3), c.getString(4), c.getString(5))) }
                }
            }
            if (rows.isEmpty()) return
            for (r in rows) {
                try {
                    val seq = when {
                        r.op == "del" -> Api.deleteEvent(app, r.id).optLong("seq")
                        r.calendar == null || r.blob == null -> null
                        else -> Api.putEvent(app, r.id, r.calendar, r.blob, r.base).getLong("seq")
                    }
                    locked(mine) {
                        val d = db()
                        if (seq != null) d.execSQL("UPDATE ev SET seq = ? WHERE id = ?", arrayOf<Any>(seq, r.id))
                        val ver = d.rawQuery("SELECT ver FROM outbox WHERE id = ?", arrayOf(r.id)).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        if (ver == r.ver || seq == null) d.delete("outbox", "id = ?", arrayOf(r.id))
                        else d.execSQL("UPDATE outbox SET base = ? WHERE id = ?", arrayOf<Any>(seq, r.id))
                    }
                } catch (e: ApiError) {
                    when (e.code) {
                        409 -> locked(mine) {
                            val o = e.body?.optJSONObject("event")
                            val d = db()
                            d.delete("outbox", "id = ?", arrayOf(r.id))
                            if (o != null) d.insertWithOnConflict("ev", null, ContentValues().apply {
                                put("id", r.id); put("calendar", o.getString("calendar")); put("blob", o.getString("blob")); put("seq", o.getLong("seq"))
                                put("by", o.getString("by")); put("deleted", if (o.getBoolean("deleted")) 1 else 0)
                            }, SQLiteDatabase.CONFLICT_REPLACE)
                            messages.tryEmit(e.message ?: "Termin wurde inzwischen geändert.")
                        }
                        400, 403, 404, 413 -> locked(mine) {
                            // can't be saved (calendar gone, no rights, too big): drop it and fetch the server's state again
                            val d = db()
                            d.delete("outbox", "id = ?", arrayOf(r.id))
                            if (r.op == "put") { d.delete("ev", "id = ?", arrayOf(r.id)); setKv("cursor", "0") }
                            if (!(r.op == "del" && e.code == 404)) messages.tryEmit(e.message ?: "Änderung nicht gespeichert.")
                        }
                        else -> throw e
                    }
                }
            }
        }
    }

    private data class Note(val id: String, val by: String, val kind: String)

    private suspend fun pull(mine: Int): List<Note> {
        var since = locked(mine) { kv("cursor")?.toLongOrNull() ?: 0 }
        var r = Api.sync(app, since)
        if (r.optBoolean("reset")) {
            since = 0
            r = Api.sync(app, 0)
            locked(mine) { db().execSQL("DELETE FROM ev WHERE id NOT IN (SELECT id FROM outbox)") }
        }
        val me = Secure.user(app)
        val notes = mutableListOf<Note>()
        locked(mine) {
            val d = db()
            d.beginTransaction()
            try {
                d.delete("cal", null, null)
                val cals = r.getJSONArray("calendars")
                val ids = mutableListOf<String>()
                for (i in 0 until cals.length()) {
                    val c = cals.getJSONObject(i)
                    ids += c.getString("id")
                    d.insert("cal", null, ContentValues().apply {
                        put("id", c.getString("id")); put("owner", c.getString("owner")); put("role", c.getString("role"))
                        put("blob", c.getString("blob")); put("key", c.getString("key")); put("members", c.getJSONArray("members").toString())
                        put("seq", c.getLong("seq"))
                    })
                }
                // calendars that are gone (deleted, left, unshared): their events and pending changes go too
                if (ids.isEmpty()) d.delete("ev", null, null)
                else d.execSQL("DELETE FROM ev WHERE calendar NOT IN (${ids.joinToString(",") { "?" }})", ids.toTypedArray())
                d.execSQL("DELETE FROM outbox WHERE id NOT IN (SELECT id FROM ev)")
                val evs = r.getJSONArray("events")
                for (i in 0 until evs.length()) {
                    val e = evs.getJSONObject(i)
                    val eid = e.getString("id")
                    val pending = d.rawQuery("SELECT 1 FROM outbox WHERE id = ?", arrayOf(eid)).use { it.moveToFirst() }
                    if (pending) continue
                    val existed = d.rawQuery("SELECT deleted FROM ev WHERE id = ?", arrayOf(eid)).use { if (it.moveToFirst()) it.getInt(0) == 0 else null }
                    val deleted = e.getBoolean("deleted")
                    d.insertWithOnConflict("ev", null, ContentValues().apply {
                        put("id", eid); put("calendar", e.getString("calendar")); put("blob", e.getString("blob")); put("seq", e.getLong("seq"))
                        put("by", e.getString("by")); put("deleted", if (deleted) 1 else 0)
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                    if (since > 0 && e.getString("by") != me) {
                        val kind = when {
                            deleted -> if (existed == true) "gelöscht" else null
                            existed == true -> "geändert"
                            else -> "neu"
                        }
                        kind?.let { notes += Note(eid, e.getString("by"), it) }
                    }
                }
                setKv("cursor", r.getLong("cursor").toString())
                setKv("lastSync", System.currentTimeMillis().toString())
                d.setTransactionSuccessful()
            } finally { d.endTransaction() }
            publish()
        }
        return notes
    }

    /** Send the outbox, fetch what's new, keep the family calendar shared with everyone. Safe to call often. */
    suspend fun sync(): Boolean = withContext(Dispatchers.IO) {
        if (Secure.identity(app) == null) return@withContext false
        if (Secure.token(app) == null) { state.update { it.copy(signedOut = true) }; return@withContext false }
        syncLock.withLock {
            val mine = account
            state.update { it.copy(syncing = true) }
            try {
                flush(mine)
                val notes = pull(mine)
                family(mine)
                state.update { it.copy(offline = null, signedOut = false) }
                if (notes.isNotEmpty() && prefs().getBoolean("notifyChanges", true)) {
                    val s = state.value
                    Notify.changes(app, notes.mapNotNull { n ->
                        val ev = s.event(n.id) ?: return@mapNotNull null
                        if (s.cal(ev.calendar)?.id in s.hidden) null else "${n.by.replaceFirstChar { it.uppercase() }}: ${ev.title.ifBlank { "(Ohne Titel)" }} – ${n.kind}"
                    })
                }
                true
            } catch (e: SignedOut) {
                false
            } catch (e: Offline) {
                if (mine == account) state.update { it.copy(offline = e.message) }
                false
            } catch (e: ApiError) {
                if (mine != account) Unit
                else if (e.code == 401) state.update { it.copy(signedOut = true) } else messages.tryEmit(e.message ?: "Fehler beim Abgleich.")
                false
            } finally {
                state.update { it.copy(syncing = false) }
            }
        }.also { Reminders.schedule(app); SystemCal.soon(app) }
    }

    // ---------------------------------------------------------------- calendars (need the server)
    private suspend fun createCalendarRaw(id: String, name: String, color: Int, family: Boolean) {
        val me = Secure.identity(app) ?: throw IllegalStateException("Kalender ist gesperrt.")
        val key = Crypto.newKey()
        val meta = JSONObject().put("v", 1).put("name", name).put("color", color).put("family", family).toString()
        Api.createCalendar(app, id, Crypto.seal(key, meta.toByteArray(), "cal:$id"), Crypto.wrapFor(me.pub, key, "ck:$id"))
    }

    suspend fun createCalendar(name: String, color: Int): String {
        val id = Ev.newId()
        createCalendarRaw(id, name.trim().ifBlank { "Kalender" }, color, false)
        sync()
        return id
    }

    suspend fun renameCalendar(cal: Cal, name: String, color: Int) {
        val meta = JSONObject().put("v", 1).put("name", name.trim().ifBlank { cal.name }).put("color", color).put("family", cal.family).toString()
        Api.updateCalendar(app, cal.id, Crypto.seal(cal.key, meta.toByteArray(), "cal:${cal.id}"))
        sync()
    }

    /** Owner: deletes the calendar for everyone. Others: leave it. */
    suspend fun deleteCalendar(cal: Cal) {
        Api.deleteCalendar(app, cal.id)
        sync()
    }

    data class Person(val name: String, val pub: String?, val me: Boolean)

    suspend fun people(): List<Person> {
        val a = Api.people(app).getJSONArray("people")
        return (0 until a.length()).map { a.getJSONObject(it) }.map { Person(it.getString("name"), it.optString("pub").ifBlank { null }, it.optBoolean("me")) }
    }

    /** Trust on first use: remembers each person's key; a different key later is shown and must be accepted. */
    private fun pinOk(user: String, pub: String): Boolean {
        val pinned = prefs().getString("pin:$user", null)
        if (pinned == null) { prefs().edit().putString("pin:$user", pub).apply(); return true }
        return pinned == pub
    }

    fun pinned(user: String): String? = prefs().getString("pin:$user", null)

    suspend fun acceptKey(user: String, pub: String) {
        prefs().edit().putString("pin:$user", pub).apply()
        state.update { s -> s.copy(keyChanges = s.keyChanges.filter { it.user != user }) }
        sync()
    }

    /** Share with someone (owner only). Returns null or the reason it didn't happen. */
    suspend fun share(cal: Cal, user: String, role: String): String? {
        val p = people().firstOrNull { it.name == user } ?: return "Diese Person gibt es nicht."
        val pub = p.pub ?: return "${user.replaceFirstChar { it.uppercase() }} hat den Kalender noch nicht eingerichtet."
        if (!pinOk(user, pub)) {
            state.update { s -> s.copy(keyChanges = (s.keyChanges.filter { it.user != user } + KeyChange(user, pub, pinned(user) ?: ""))) }
            return "Der Schlüssel von ${user.replaceFirstChar { it.uppercase() }} hat sich geändert – bitte erst prüfen."
        }
        Api.share(app, cal.id, user, role, Crypto.wrapFor(Crypto.publicFromRaw(Crypto.unb64(pub)), cal.key, "ck:${cal.id}"))
        sync()
        return null
    }

    suspend fun unshare(cal: Cal, user: String) {
        Api.unshare(app, cal.id, user)
        sync()
    }

    /** One "Familie" calendar for everybody: the first person creates it, its owner's app shares it with each new person. */
    private suspend fun family(mine: Int) {
        val me = Secure.user(app) ?: return
        var fam = state.value.cals.firstOrNull { it.family && !it.local }
        if (fam == null && !state.value.cals.any { it.id == FAMILY }) {
            try {
                createCalendarRaw(FAMILY, "Familie", PALETTE[4].second, true)
                pull(mine)
            } catch (e: ApiError) {
                if (e.code != 409) throw e     // someone else owns it: they will share it with us
            }
            fam = state.value.cals.firstOrNull { it.family && !it.local }
        }
        if (fam == null || fam.owner != me) return
        val changes = mutableListOf<KeyChange>()
        var shared = false
        for (p in people()) {
            if (p.me || p.pub == null || fam.members.any { it.user == p.name }) continue
            if (!pinOk(p.name, p.pub)) { changes += KeyChange(p.name, p.pub, pinned(p.name) ?: ""); continue }
            runCatching {
                Api.share(app, fam.id, p.name, "editor", Crypto.wrapFor(Crypto.publicFromRaw(Crypto.unb64(p.pub)), fam.key, "ck:${fam.id}"))
                shared = true
            }
        }
        state.update { it.copy(keyChanges = changes) }
        if (shared) pull(mine)
    }

    // ---------------------------------------------------------------- import / export
    private fun stableId(vararg parts: String): String =
        MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    /**
     * Import an .ics into a calendar. The same file imported twice gives the same ids (nothing doubled).
     * Returns the number of events.
     */
    suspend fun importIcs(text: String, calId: String): Int {
        val parsed = withContext(Dispatchers.Default) { Ics.parse(text) }
        val series = parsed.items.filter { it.recurrenceId == null }.associateBy { it.uid }
        val exdates = HashMap<String, MutableList<Long>>()
        val out = mutableListOf<Ev>()
        for (it in parsed.items.filter { it.recurrenceId != null }) {
            val parent = series[it.uid]
            if (parent == null) {
                if (!it.ev.deleted) out += it.ev.copy(id = stableId(calId, it.uid, it.recurrenceId.toString()), calendar = calId)
                continue
            }
            val pid = stableId(calId, it.uid)
            if (it.ev.deleted) exdates.getOrPut(pid) { mutableListOf() } += it.recurrenceId!!
            else out += it.ev.copy(id = stableId(calId, it.uid, it.recurrenceId.toString()), calendar = calId, parent = pid, orig = it.recurrenceId)
        }
        for (s in series.values) {
            val id = stableId(calId, s.uid)
            out += s.ev.copy(id = id, calendar = calId, exdates = (s.ev.exdates + (exdates[id] ?: emptyList())).distinct())
        }
        out.chunked(500).forEach { chunk -> apply(chunk.map { Change.Put(it) }, undoable = false) }
        return out.size
    }

    fun exportIcs(cal: Cal): String = Ics.export(cal.name, state.value.events.filter { it.calendar == cal.id && !it.deleted })

    // ---------------------------------------------------------------- account
    /** A new recovery code of the BCC-Schlüssel (the old one stops working, also in the BCC app). Returns it formatted. */
    suspend fun newRecoveryCode(): String {
        val id = Secure.identity(app) ?: throw IllegalStateException("Kalender ist gesperrt.")
        val b = Secure.bundle(app)!!
        val (code, nb) = withContext(Dispatchers.Default) {
            BccKey(Api.keyApi(app), Secure.deviceId(app), Secure.deviceName()).newRecoveryCode(b, id)
        }
        Secure.saveBundle(app, nb)
        return Crypto.formatCode(code)
    }

    /** The sign-in ran out (changed PIN, device removed in the Verwaltung): the same person signs in again, everything on the phone stays. */
    suspend fun signInAgain(pin: String) {
        val me = Secure.user(app) ?: throw IllegalStateException("Bitte melde dich ab und neu an.")
        val r = Api.login(app, me, pin)
        Secure.saveLogin(app, r.getString("user"), r.getString("token"))
        sync()
    }

    /** Log out on this phone. */
    suspend fun logout() = withContext(Dispatchers.IO) {
        runCatching { Api.logout(app) }
        SystemCal.remove(app)
        lock.withLock {
            account++
            helper?.close(); helper = null
            wrapCache.clear(); evCache.clear(); undo = null
            Reminders.cancel(app)
            androidx.core.app.NotificationManagerCompat.from(app).cancelAll()       // titles of events must not stay behind
            Secure.wipe(app)
            state.value = State(loaded = true)
        }
    }

    /** After unlocking: fresh local state. */
    suspend fun unlocked() {
        load()
        sync()
    }
}
