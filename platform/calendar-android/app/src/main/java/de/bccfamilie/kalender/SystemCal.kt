package de.bccfamilie.kalender

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.CALLER_IS_SYNCADAPTER
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Mirrors the BCC calendars into Android's own calendar (CalendarContract), as a local account "BCC Kalender".
 * Other apps (e.g. Führerschein.live) can then write events into it; we pick those up (rows marked DIRTY),
 * encrypt them and sync them like our own. Everything we write goes in as "sync adapter", so it never looks dirty.
 * The server still only ever sees encrypted data - but on this phone, apps with calendar permission can read these events.
 */
object SystemCal {
    const val PREF = "systemCal"
    // Never rename: phones find the calendars they already have by it. With a new name every event would be there twice.
    private const val ACCOUNT = "BCC Kalender"
    private const val TYPE = "LOCAL"   // CalendarContract.ACCOUNT_TYPE_LOCAL
    private const val TAG = "SystemCal"
    private val lock = Mutex()

    fun permitted(c: Context) = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        .all { ContextCompat.checkSelfPermission(c, it) == PackageManager.PERMISSION_GRANTED }

    fun enabled(c: Context) = Store.prefs().getBoolean(PREF, false) && permitted(c)

    private fun Uri.asSync(): Uri = buildUpon().appendQueryParameter(CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, ACCOUNT).appendQueryParameter(Calendars.ACCOUNT_TYPE, TYPE).build()

    // ------------------------------------------------------------------ triggers
    /** Run soon (after our own changes), and again whenever anything changes in Android's calendar. */
    fun soon(c: Context) {
        if (!enabled(c)) return
        WorkManager.getInstance(c).enqueueUniqueWork("syscal-now", ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<SystemCalWorker>().build())
        watch(c)
    }

    fun watch(c: Context) {
        if (!enabled(c)) return
        WorkManager.getInstance(c).enqueueUniqueWork("syscal-watch", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<SystemCalWorker>().setConstraints(Constraints.Builder()
                .addContentUriTrigger(Events.CONTENT_URI, true)
                .setTriggerContentUpdateDelay(3, TimeUnit.SECONDS).setTriggerContentMaxDelay(30, TimeUnit.SECONDS).build())
                .addTag("watch").build())
    }

    /** Switch off: remove our account's calendars (and with them all mirrored events) from the phone. */
    suspend fun remove(c: Context) = withContext(Dispatchers.IO) {
        WorkManager.getInstance(c).cancelUniqueWork("syscal-watch")
        if (!permitted(c)) return@withContext
        lock.withLock {
            runCatching {
                c.contentResolver.delete(Calendars.CONTENT_URI.asSync(), "${Calendars.ACCOUNT_NAME} = ? AND ${Calendars.ACCOUNT_TYPE} = ?", arrayOf(ACCOUNT, TYPE))
            }.onFailure { Log.w(TAG, "remove", it) }
        }
    }

    // ------------------------------------------------------------------ the mirror
    suspend fun run(c: Context) = withContext(Dispatchers.IO) {
        if (!enabled(c)) return@withContext
        if (!Store.state.value.loaded) Store.load()
        if (Secure.identity(c) == null) return@withContext
        mirror(c)
    }

    /** [apply] stores what other apps wrote (a parameter only so the debug build can try it without an account). */
    internal suspend fun mirror(c: Context, apply: (suspend (List<Change>) -> Unit)? = null) {
        lock.withLock { try {
            val cr = c.contentResolver
            val cals = calendars(c, cr)
            importChanges(cr, cals, apply)
            export(cr, cals)          // also rewrites imported rows in our normal form
        } catch (e: Exception) { Log.w(TAG, "mirror", e) } }
    }

    /** One Android calendar per BCC calendar (not the holidays). Returns system id -> BCC calendar. */
    private fun calendars(ctx: Context, cr: ContentResolver): Map<Long, Cal> {
        val s = Store.state.value
        val wanted = s.cals.filter { !it.local }
        val have = mutableMapOf<String, Long>()
        cr.query(Calendars.CONTENT_URI.asSync(), arrayOf(Calendars._ID, Calendars.NAME),
            "${Calendars.ACCOUNT_NAME} = ? AND ${Calendars.ACCOUNT_TYPE} = ?", arrayOf(ACCOUNT, TYPE), null)?.use {
            while (it.moveToNext()) have[it.getString(1) ?: ""] = it.getLong(0)
        }
        val me = Secure.user(ctx)
        val primary = wanted.firstOrNull { it.owner == me && !it.family && it.writable }?.id
        val out = mutableMapOf<Long, Cal>()
        for (cal in wanted) {
            val v = ContentValues().apply {
                put(Calendars.CALENDAR_DISPLAY_NAME, cal.name.ifBlank { "BCC Calendar" })
                put(Calendars.CALENDAR_COLOR, s.colorOf(cal.id))
                put(Calendars.CALENDAR_ACCESS_LEVEL, if (cal.writable) Calendars.CAL_ACCESS_OWNER else Calendars.CAL_ACCESS_READ)
                put(Calendars.OWNER_ACCOUNT, ACCOUNT)
                put(Calendars.SYNC_EVENTS, 1)
                put(Calendars.IS_PRIMARY, if (cal.id == primary) 1 else 0)
                put(Calendars.CALENDAR_TIME_ZONE, ZoneId.systemDefault().id)
            }
            val id = have.remove(cal.id)
            if (id != null) {
                cr.update(Calendars.CONTENT_URI.asSync(), v, "${Calendars._ID} = ?", arrayOf(id.toString()))
                out[id] = cal
            } else {
                v.put(Calendars.ACCOUNT_NAME, ACCOUNT); v.put(Calendars.ACCOUNT_TYPE, TYPE)
                v.put(Calendars.NAME, cal.id); v.put(Calendars.VISIBLE, 1)
                cr.insert(Calendars.CONTENT_URI.asSync(), v)?.lastPathSegment?.toLongOrNull()?.let { out[it] = cal }
            }
        }
        // calendars we no longer have (deleted, or no longer shared with us) go away with their events
        for (id in have.values) cr.delete(Calendars.CONTENT_URI.asSync(), "${Calendars._ID} = ?", arrayOf(id.toString()))
        return out
    }

    private val COLS = arrayOf(
        Events._ID, Events.CALENDAR_ID, Events._SYNC_ID, Events.DELETED, Events.TITLE, Events.DESCRIPTION, Events.EVENT_LOCATION,
        Events.ALL_DAY, Events.DTSTART, Events.DTEND, Events.DURATION, Events.EVENT_TIMEZONE, Events.RRULE, Events.EXDATE,
        Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_ID, Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY, Events.STATUS,
    )

    private fun Cursor.str(col: String): String? = getColumnIndex(col).let { if (it < 0 || isNull(it)) null else getString(it) }
    private fun Cursor.lng(col: String): Long? = getColumnIndex(col).let { if (it < 0 || isNull(it)) null else getLong(it) }

    private fun row(c: Cursor) = SysRow(
        title = c.str(Events.TITLE) ?: "", desc = c.str(Events.DESCRIPTION) ?: "", loc = c.str(Events.EVENT_LOCATION) ?: "",
        allDay = c.lng(Events.ALL_DAY) == 1L, dtstart = c.lng(Events.DTSTART) ?: 0L, dtend = c.lng(Events.DTEND),
        duration = c.str(Events.DURATION), tz = c.str(Events.EVENT_TIMEZONE) ?: "", rrule = c.str(Events.RRULE), exdate = c.str(Events.EXDATE),
        origSyncId = c.str(Events.ORIGINAL_SYNC_ID), origTime = c.lng(Events.ORIGINAL_INSTANCE_TIME), origAllDay = c.lng(Events.ORIGINAL_ALL_DAY) == 1L,
        color = null, cancelled = c.lng(Events.STATUS) == Events.STATUS_CANCELED.toLong(),
    )

    /** What other apps wrote or changed into our calendars (DIRTY rows) -> BCC. Returns whether anything came in. */
    private suspend fun importChanges(cr: ContentResolver, cals: Map<Long, Cal>, apply: (suspend (List<Change>) -> Unit)?): Boolean {
        if (cals.isEmpty()) return false
        val idList = cals.keys.joinToString(",")
        data class D(val id: Long, val cal: Cal, val syncId: String?, val deleted: Boolean, val origId: Long?, val r: SysRow)
        val dirty = mutableListOf<D>()
        cr.query(Events.CONTENT_URI.asSync(), COLS, "${Events.CALENDAR_ID} IN ($idList) AND ${Events.DIRTY} = 1", null, null)?.use { c ->
            while (c.moveToNext()) dirty += D(c.lng(Events._ID)!!, cals[c.lng(Events.CALENDAR_ID)] ?: continue, c.str(Events._SYNC_ID),
                c.lng(Events.DELETED) == 1L, c.lng(Events.ORIGINAL_ID), row(c))
        }
        if (dirty.isEmpty()) return false
        // an override written by another app may only name its series by the local row id
        val syncIdOf = mutableMapOf<Long, String?>()
        fun parentSync(d: D): String? = d.r.origSyncId ?: d.origId?.let { oid ->
            syncIdOf.getOrPut(oid) {
                cr.query(Events.CONTENT_URI.asSync(), arrayOf(Events._SYNC_ID), "${Events._ID} = ?", arrayOf(oid.toString()), null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }
        }
        val changes = mutableListOf<Change>()
        val done = mutableListOf<ContentProviderOperation>()
        val s = Store.state.value
        // series first, so overrides of new series find their parent
        for (d in dirty.sortedBy { if (it.r.origSyncId != null || it.origId != null) 1 else 0 }) {
            val rowUri = android.content.ContentUris.withAppendedId(Events.CONTENT_URI, d.id).asSync()
            val base = d.syncId?.let { s.event(it) }
            if (!d.cal.writable) {
                // read-only calendar: undo the change - delete the row, export puts our version back
                done += ContentProviderOperation.newDelete(rowUri).build()
                continue
            }
            if (d.deleted) {
                base?.takeIf { !it.deleted }?.let { changes += Change.Del(it) }
                done += ContentProviderOperation.newDelete(rowUri).build()
                continue
            }
            val pSync = parentSync(d)
            val parent = pSync?.let { s.event(it) ?: changes.filterIsInstance<Change.Put>().firstOrNull { p -> p.ev.id == it }?.ev }
            if (pSync != null && parent == null) continue   // series not known (yet) - try again next time
            val r = d.r.copy(origSyncId = pSync)
            if (r.cancelled && parent != null && r.origTime != null) {
                // one date of a series removed: becomes an exception date of the series
                val day = if (parent.allDay) Math.floorDiv(r.origTime, 86_400_000L) else r.origTime
                changes += Change.Put(parent.copy(exdates = (parent.exdates + day).distinct()))
                base?.takeIf { !it.deleted }?.let { changes += Change.Del(it) }
                done += ContentProviderOperation.newDelete(rowUri).build()
                continue
            }
            val ev = SysMap.fromSys(r, d.cal.id, base, Ev.newId(), parent?.allDay, Reminder::defaults)
            changes += Change.Put(ev)
            done += ContentProviderOperation.newUpdate(rowUri).withValues(ContentValues().apply {
                put(Events._SYNC_ID, ev.id); put(Events.DIRTY, 0); put(Events.SYNC_DATA1, null as String?)
            }).build()
        }
        if (changes.isNotEmpty()) { if (apply != null) apply(changes) else Store.apply(changes, undoable = false) }
        done.chunked(100).forEach { cr.applyBatch(android.provider.CalendarContract.AUTHORITY, ArrayList(it)) }
        Log.i(TAG, "imported ${changes.size} change(s) from other apps")
        return changes.isNotEmpty()
    }

    /** BCC -> Android: insert, update (only what changed) and delete rows. */
    private fun export(cr: ContentResolver, cals: Map<Long, Cal>) {
        if (cals.isEmpty()) return
        val sysOf = cals.entries.associate { it.value.id to it.key }
        val s = Store.state.value
        val want = s.events.filter { !it.deleted && it.calendar in sysOf }
            .filter { it.parent == null || s.event(it.parent)?.let { p -> !p.deleted } == true }
            .associateBy { it.id }
        data class Have(val id: Long, val cal: Long, val hash: String?)
        val have = mutableMapOf<String, Have>()
        val ops = ArrayList<ContentProviderOperation>()
        cr.query(Events.CONTENT_URI.asSync(), arrayOf(Events._ID, Events.CALENDAR_ID, Events._SYNC_ID, Events.SYNC_DATA1, Events.DIRTY),
            "${Events.CALENDAR_ID} IN (${cals.keys.joinToString(",")})", null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getInt(4) == 1) continue                     // another app's unfinished change: next run
                val sid = c.getString(2) ?: continue
                if (sid in have) {                                 // a duplicate - keep one
                    ops += ContentProviderOperation.newDelete(android.content.ContentUris.withAppendedId(Events.CONTENT_URI, c.getLong(0)).asSync()).build()
                    continue
                }
                have[sid] = Have(c.getLong(0), c.getLong(1), c.getString(3))
            }
        }
        // gone in BCC -> gone in Android
        for ((sid, h) in have) if (sid !in want)
            ops += ContentProviderOperation.newDelete(android.content.ContentUris.withAppendedId(Events.CONTENT_URI, h.id).asSync()).build()
        // series before their overrides
        for (ev in want.values.sortedBy { if (it.parent != null) 1 else 0 }) {
            val calId = sysOf[ev.calendar] ?: continue
            val r = SysMap.toSys(ev)
            val hash = r.hash(ev.calendar)
            val h = have[ev.id]
            if (h != null && h.hash == hash && h.cal == calId) continue
            val v = ContentValues().apply {
                put(Events.CALENDAR_ID, calId); put(Events._SYNC_ID, ev.id); put(Events.SYNC_DATA1, hash); put(Events.DIRTY, 0)
                put(Events.TITLE, r.title); put(Events.DESCRIPTION, r.desc); put(Events.EVENT_LOCATION, r.loc)
                put(Events.ALL_DAY, if (r.allDay) 1 else 0); put(Events.DTSTART, r.dtstart)
                put(Events.DTEND, r.dtend); put(Events.DURATION, r.duration); put(Events.EVENT_TIMEZONE, r.tz)
                put(Events.RRULE, r.rrule); put(Events.EXDATE, r.exdate)
                put(Events.ORIGINAL_SYNC_ID, r.origSyncId); put(Events.ORIGINAL_INSTANCE_TIME, r.origTime)
                put(Events.ORIGINAL_ALL_DAY, if (r.origAllDay) 1 else 0)
                put(Events.HAS_ALARM, 0)                           // reminders come from the BCC app itself
                put(Events.EVENT_COLOR, null as Int?)
                if (ev.color != null) put(Events.EVENT_COLOR, ev.color)
                put(Events.STATUS, Events.STATUS_CONFIRMED)
            }
            ops += if (h == null) ContentProviderOperation.newInsert(Events.CONTENT_URI.asSync()).withValues(v).build()
                else ContentProviderOperation.newUpdate(android.content.ContentUris.withAppendedId(Events.CONTENT_URI, h.id).asSync()).withValues(v).build()
        }
        if (ops.isEmpty()) return
        ops.chunked(200).forEach { cr.applyBatch(android.provider.CalendarContract.AUTHORITY, ArrayList(it)) }
        Log.i(TAG, "exported ${ops.size} change(s)")
    }
}

class SystemCalWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        Store.init(applicationContext)
        SystemCal.run(applicationContext)
        // a content trigger fires only once: watch again
        if (tags.contains("watch")) {
            WorkManager.getInstance(applicationContext).enqueueUniqueWork("syscal-watch", ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<SystemCalWorker>().setConstraints(Constraints.Builder()
                    .addContentUriTrigger(Events.CONTENT_URI, true)
                    .setTriggerContentUpdateDelay(3, TimeUnit.SECONDS).setTriggerContentMaxDelay(30, TimeUnit.SECONDS).build())
                    .addTag("watch").build())
        }
        return Result.success()
    }
}
