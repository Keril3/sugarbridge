package com.sugarbridge.app.libreview

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sugarbridge.app.R
import com.sugarbridge.app.debug.DebugLog
import com.sugarbridge.app.glucose.GlucoseUnit
import com.sugarbridge.app.glucose.Reading
import com.sugarbridge.app.health.HealthConnectState
import com.sugarbridge.app.health.deleteOwnGlucose
import com.sugarbridge.app.health.forEachOwnGlucose
import com.sugarbridge.app.health.hasGlucosePermission
import com.sugarbridge.app.health.healthConnectState
import com.sugarbridge.app.health.insertReadings
import com.sugarbridge.app.health.ownMinuteKeys
import com.sugarbridge.app.settings.AppSettings
import com.sugarbridge.app.sync.SyncStore
import com.sugarbridge.app.sync.minuteKey
import com.sugarbridge.app.sync.withSyncLock
import com.sugarbridge.app.ui.Messages
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How far back a history begun by "Add new readings" reaches into SugarBridge's records in Health Connect. */
private const val AUTO_ADD_DAYS = 90L

/** The loaded history on the screen: its readings, the chosen period and days. */
data class ImportUi(
    val source: String = "",
    val readings: List<Reading> = emptyList(),
    val unit: GlucoseUnit = GlucoseUnit.MMOL,
    val skipped: Int = 0,
    val existing: Set<Long> = emptySet(),   // which of the readings' minutes are already in Health Connect
    val days: List<DaySummary> = emptyList(),
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    val selected: Set<LocalDate> = emptySet(),
    val busy: Boolean = false,
    val progress: Float? = null,
    val updatedAt: Instant? = null,         // when the history was last imported or updated
    val marksKnown: Boolean = true,         // false until Health Connect was asked which days it already has
) {
    val loaded: Boolean get() = readings.isNotEmpty()
    val visibleDays: List<DaySummary> get() = days.filter { inRange(it.date) }
    val selectedReadings: Int get() = days.filter { it.date in selected }.sumOf { it.count }

    /** The days of the period that Health Connect doesn't have, or not in full: what there is to write. */
    val missingDays: Set<LocalDate> get() = visibleDays.filterNot { it.complete }.map { it.date }.toSet()

    fun inRange(date: LocalDate) = (from == null || date >= from) && (to == null || date <= to)
}

/** A new export read while a history is loaded: it waits for the choice how to merge it. */
class PendingMerge(
    val readings: List<Reading>,
    val unit: GlucoseUnit,
    val skipped: Int,
    val source: String,
    val plan: MergePlan,
)

/**
 * The history behind the History tab. It comes back at every start, takes in new exports the way the person chooses,
 * grows with the syncs, and its days are written to Health Connect or deleted from it. Every pass over a history of
 * years is done away from the main thread, or the screen would stop for it.
 */
class HistoryModel(
    private val context: Context,
    private val scope: CoroutineScope,
    private val messages: Messages,
    private val settings: () -> AppSettings,
    private val changeSettings: ((AppSettings) -> AppSettings) -> Unit,
    private val openTab: () -> Unit,
    private val recordsChanged: () -> Unit,   // SugarBridge's records of past days in Health Connect changed
) {
    var shown by mutableStateOf(ImportUi())
        private set
    var open by mutableStateOf(false)   // the loaded history is shown, not the History start page
    var readingFile by mutableStateOf(false)   // a file is being read
        private set
    var pendingMerge by mutableStateOf<PendingMerge?>(null)
        private set

    private val zone: ZoneId get() = ZoneId.systemDefault()
    private var lastChange = 0    // counts the changes of the history; one still running when a newer one began is dropped
    private var fileChangedAt = 0L   // the kept history's file when it was last shown
    private var marksJob: Job? = null

    /** The kept history comes back on every start, until it is deleted. */
    private val restoring: Job = scope.launch {
        val change = ++lastChange
        readingFile = true
        val saved = withContext(Dispatchers.IO) { runCatching { HistoryStore.load(context, zone) }.getOrNull() }
        if (change == lastChange) readingFile = false
        if (saved != null) show(change, saved, skipped = 0, save = false, open = false, askHealthConnect = false)
    }

    // ---------- reading an export ----------

    /**
     * A file from the picker or from another app. Only through a content: address, by which another app gives what
     * is its own: a file: address could point at SugarBridge's own files. Its size and name are another app's word,
     * so they are checked, and it is read away from the main thread, since that app may take its time.
     */
    fun importUri(uri: Uri) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            messages.say(R.string.msg_file_unreadable)
            return
        }
        scope.launch {
            val (bytes, name) = withContext(Dispatchers.IO) {
                val read = try {
                    context.contentResolver.openInputStream(uri)?.use { LibreViewCsv.readAtMost(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                read to if (read != null) LibreViewCsv.cleanName(displayName(uri)) else null
            }
            if (bytes == null) messages.say(R.string.msg_file_unreadable) else importBytes(bytes, name ?: "CSV")
        }
    }

    /** The file caught by the LibreView window. */
    fun importFile(path: String) {
        scope.launch {
            val file = File(path)
            val bytes = withContext(Dispatchers.IO) { runCatching { file.readBytes() }.getOrNull().also { file.delete() } }
            if (bytes == null) messages.say(R.string.msg_file_lost) else importBytes(bytes, "LibreView")
        }
    }

    /**
     * Reads an export. Without a loaded history it becomes the history and opens; with one, the two are
     * compared and the choice how to merge them waits in [pendingMerge].
     */
    private suspend fun importBytes(bytes: ByteArray, source: String) {
        openTab()
        // When opening the file is what started the app, the kept history is still on its way: without waiting for it
        // the export was taken for the first one and replaced years of readings without a question
        restoring.join()
        val change = ++lastChange
        readingFile = true
        try {
            val parsed = withContext(Dispatchers.Default) { LibreViewCsv.parse(LibreViewCsv.decode(bytes), zone) }
            if (change != lastChange) return
            when {
                parsed.readings.isEmpty() -> messages.say(R.string.msg_no_glucose)
                shown.loaded -> {
                    val plan = withContext(Dispatchers.Default) { planMerge(shown.readings, parsed.readings) }
                    if (change == lastChange) pendingMerge = PendingMerge(parsed.readings, parsed.unit, parsed.skippedRows, source, plan)
                }
                else -> show(change, SavedHistory(parsed.readings, parsed.unit, source, Instant.now()), parsed.skippedRows, save = true, open = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (change == lastChange) messages.sayError(R.string.msg_parse_failed, e)
        } catch (e: OutOfMemoryError) {   // not an export: nothing a real one would come to
            if (change == lastChange) messages.say(R.string.msg_file_unreadable)
        } finally {
            if (change == lastChange) readingFile = false
        }
    }

    /** The choice for a new export: add it, add it over the differing readings, or let it replace the history. */
    fun applyMerge(mode: MergeMode) {
        val p = pendingMerge ?: return
        pendingMerge = null
        val change = ++lastChange
        val old = shown.readings
        scope.launch {
            val merged = withContext(Dispatchers.Default) { merge(old, p.readings, mode) }
            show(change, SavedHistory(merged, p.unit, p.source, Instant.now()), p.skipped, save = true, open = true)
        }
    }

    fun cancelMerge() {
        pendingMerge = null
    }

    private fun displayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    // ---------- the history itself ----------

    /** Shows a history in the History tab, marks what Health Connect already has and keeps it for the next start. */
    private suspend fun show(change: Int, saved: SavedHistory, skipped: Int, save: Boolean, open: Boolean, askHealthConnect: Boolean = true) {
        val existing = if (askHealthConnect) existingKeys(saved.readings) else emptySet()
        val days = summarize(saved.readings, existing)
        if (change != lastChange) return
        val loaded = ImportUi(
            source = saved.source,
            readings = saved.readings,
            unit = saved.unit,
            skipped = skipped,
            existing = existing,
            days = days,
            from = days.first().date,
            to = days.last().date,
            busy = shown.busy,   // days of the history before may still be being written
            progress = shown.progress,
            updatedAt = saved.updatedAt,
            marksKnown = askHealthConnect,
        )
        shown = if (askHealthConnect) loaded.copy(selected = loaded.missingDays) else loaded
        if (open) this.open = true
        if (save) withContext(Dispatchers.IO) {
            runCatching { HistoryStore.save(context, saved) }.onFailure { DebugLog.add(context, "error", "the history couldn't be kept: ${it.message}") }
        }
        fileChangedAt = HistoryStore.changedAt(context)
    }

    /**
     * "Add new readings": each sync adds its readings to the kept history (see HistoryStore.append). Turned on, it
     * also fills the gap from the end of the history with SugarBridge's own records in Health Connect, or, without
     * a history, begins one with the last [AUTO_ADD_DAYS] days of them. Without the permission to read them the
     * syncs alone add what comes next.
     */
    fun setAutoAdd(on: Boolean) {
        changeSettings { it.copy(historyAutoAdd = on) }
        if (!on) return
        val change = ++lastChange
        val unit = settings().unit
        scope.launch {
            readingFile = true
            try {
                val own = writtenSinceTheHistory()
                if (change != lastChange) return@launch   // deleted meanwhile: it must not begin anew with these
                val saved = withContext(Dispatchers.IO) {
                    HistoryStore.append(context, own, unit, "Health Connect")
                    HistoryStore.load(context, zone)
                }
                if (saved != null) show(change, saved, skipped = 0, save = false, open = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (change == lastChange) messages.sayError(R.string.msg_parse_failed, e)
            } finally {
                if (change == lastChange) readingFile = false
            }
        }
    }

    /** SugarBridge's own records in Health Connect after the end of the kept history, or of the last [AUTO_ADD_DAYS] days. */
    private suspend fun writtenSinceTheHistory(): List<Reading> = withContext(Dispatchers.IO) {
        val now = Instant.now()
        val end = HistoryStore.load(context, zone)?.readings?.lastOrNull()?.time
        val own = mutableListOf<Reading>()
        try {
            forEachOwnGlucose(context, end?.plusSeconds(1) ?: now.minus(Duration.ofDays(AUTO_ADD_DAYS)), now) { time, mgDl ->
                own += Reading(time, mgDl, 0)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Health Connect unavailable or not allowed to read: nothing to fill in
        }
        own
    }

    /**
     * A sync added readings to the kept history, or began it: they are shown, and the chosen period and days
     * stay; a period that reached the last day reaches the new last day.
     */
    fun showAdded() {
        if (!settings().historyAutoAdd || shown.busy || readingFile || pendingMerge != null) return
        val changedAt = HistoryStore.changedAt(context)
        if (changedAt == fileChangedAt) return
        fileChangedAt = changedAt
        val change = lastChange
        val before = shown
        scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { HistoryStore.load(context, zone) }.getOrNull() } ?: return@launch
            if (change != lastChange) return@launch
            if (!before.loaded) {
                show(change, saved, skipped = 0, save = false, open = false)
                return@launch
            }
            val end = before.readings.last().time
            val added = saved.readings.filter { it.time.isAfter(end) }
            if (added.isEmpty()) return@launch
            // the syncs wrote them, so Health Connect is asked only about these
            val existing = before.existing + existingKeys(added)
            val days = summarize(saved.readings, existing)
            val now = shown
            if (change != lastChange || now.readings !== before.readings || now.busy) return@launch
            shown = now.copy(
                readings = saved.readings,
                existing = existing,
                days = days,
                to = if (now.to == now.days.lastOrNull()?.date) days.last().date else now.to,
                updatedAt = saved.updatedAt,
            )
        }
    }

    /** Deletes the loaded history from SugarBridge; what is in Health Connect stays. */
    fun delete() {
        lastChange++   // an import still running must not bring the history back, nor will it say that it is done
        readingFile = false
        shown = ImportUi()
        open = false
        pendingMerge = null
        // nor may the next sync begin a new one
        if (settings().historyAutoAdd) changeSettings { it.copy(historyAutoAdd = false) }
        // right away, not in the background: a new import saved a moment later must not be deleted with it
        HistoryStore.clear(context)
    }

    // ---------- the period and the days ----------

    fun setRange(from: LocalDate, to: LocalDate) {
        val h = shown.copy(from = minOf(from, to), to = maxOf(from, to))
        // in a new period, the days not yet in Health Connect are selected by default
        shown = h.copy(selected = h.missingDays)
    }

    /** The last N days of the history (null = all of it). */
    fun quickRange(days: Long?) {
        val all = shown.days
        if (all.isEmpty()) return
        val last = all.last().date
        setRange(if (days == null) all.first().date else maxOf(all.first().date, last.minusDays(days - 1)), last)
    }

    fun toggleDay(date: LocalDate) {
        val s = shown.selected
        shown = shown.copy(selected = if (date in s) s - date else s + date)
    }

    fun selectAll() {
        shown = shown.copy(selected = shown.visibleDays.map { it.date }.toSet())
    }

    fun selectNone() {
        shown = shown.copy(selected = emptySet())
    }

    fun selectMissing() {
        shown = shown.copy(selected = shown.missingDays)
    }

    /** The target range changed: every day's share in range follows it. */
    fun recount() {
        val h = shown
        if (!h.loaded) return
        scope.launch {
            val days = summarize(h.readings, h.existing)
            // changed meanwhile: counted anew, or the marks of what is in Health Connect would go back
            if (shown.readings === h.readings && shown.existing === h.existing) shown = shown.copy(days = days) else recount()
        }
    }

    // ---------- Health Connect ----------

    /**
     * Which days Health Connect already has, for a history restored at start. Asked only when the History tab
     * opens: it means reading all of SugarBridge's records for the whole history, and most starts never go there.
     */
    fun markDays() {
        val h = shown
        if (!h.loaded || h.marksKnown || h.busy || marksJob?.isActive == true) return
        val change = lastChange
        marksJob = scope.launch {
            val existing = existingKeys(h.readings)
            val days = summarize(h.readings, existing)
            val now = shown
            if (change != lastChange || now.readings !== h.readings || now.busy) return@launch
            val marked = now.copy(existing = existing, days = days, marksKnown = true)
            // the days not yet in Health Connect are selected, unless the person already picked some meanwhile
            shown = if (now.selected.isEmpty()) marked.copy(selected = marked.missingDays) else marked
        }
    }

    fun writeSelected() = withSelected(R.string.msg_write_failed, progress = 0f) { h ->
        val chosen = withContext(Dispatchers.Default) { readingsOnDays(h.readings, h.selected, zone) }
        if (chosen.isEmpty()) return@withSelected
        if (healthConnectState(context) != HealthConnectState.AVAILABLE || !hasGlucosePermission(context)) {
            messages.say(R.string.msg_allow_hc_first)
            return@withSelected
        }
        val existing = existingKeys(chosen)
        val now = Instant.now()
        // Health Connect won't take a time in the future; usually the file comes from another time zone
        val (future, toWrite) = withContext(Dispatchers.Default) {
            chosen.count { it.time.isAfter(now) } to chosen.filter { minuteKey(it.time) !in existing && !it.time.isAfter(now) }
        }
        withContext(Dispatchers.IO) {
            insertReadings(context, toWrite) { done ->
                scope.launch { if (shown.busy) shown = shown.copy(progress = done.toFloat() / toWrite.size) }
            }
        }
        markAnew()
        val already = chosen.size - toWrite.size - future
        messages.say { res ->
            listOfNotNull(
                res.getString(R.string.msg_written, toWrite.size),
                if (already > 0) res.getString(R.string.msg_already_there, already) else null,
                if (future > 0) res.getString(R.string.msg_future_skipped, future) else null,
            ).joinToString(" · ")
        }
    }

    /** Deletes all SugarBridge records for the selected days from Health Connect (both from LibreLinkUp and from the history). */
    fun deleteSelected() = withSelected(R.string.msg_delete_failed, progress = null) { h ->
        for (range in contiguousRanges(h.selected)) {
            val from = dayBounds(range.start, zone).first
            val to = dayBounds(range.endInclusive, zone).second
            // not in the middle of a sync: it would note the deleted minutes as written, and they would never come back
            withSyncLock {
                try {
                    withContext(Dispatchers.IO) { deleteOwnGlucose(context, from, to) }
                } finally {
                    SyncStore(context).forget(from, to)   // LibreLinkUp may write these minutes again
                }
            }
        }
        markAnew()
        messages.say(R.string.msg_deleted, h.selected.size)
    }

    /** Work on Health Connect's records of the selected days, one at a time. */
    private fun withSelected(failed: Int, progress: Float?, work: suspend (ImportUi) -> Unit) {
        val h = shown
        if (h.selected.isEmpty() || h.busy) return
        shown = h.copy(busy = true, progress = progress)
        scope.launch {
            try {
                work(h)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.sayError(failed, e)
            } finally {
                shown = shown.copy(busy = false, progress = null)
            }
        }
    }

    /** The records of past days changed: which days Health Connect has now, of the history as it is by then. */
    private suspend fun markAnew() {
        do {
            val readings = shown.readings
            val existing = existingKeys(readings)
            val days = summarize(readings, existing)
            val same = shown.readings === readings   // or an export came in meanwhile: its days are other ones
            if (same) shown = shown.copy(existing = existing, days = days, selected = emptySet(), marksKnown = true)
        } while (!same)
        recordsChanged()
    }

    private suspend fun summarize(readings: List<Reading>, existing: Set<Long>): List<DaySummary> {
        val s = settings()
        return withContext(Dispatchers.Default) { summarizeDays(readings, zone, s.lowMgDl, s.highMgDl, existing) }
    }

    /** Which of the readings' minutes are already in Health Connect. If Health Connect is unavailable, assume none. */
    private suspend fun existingKeys(readings: List<Reading>): Set<Long> {
        if (readings.isEmpty() || healthConnectState(context) != HealthConnectState.AVAILABLE) return emptySet()
        return try {
            withContext(Dispatchers.IO) {
                val minutes = readings.mapTo(HashSet(readings.size * 2)) { minuteKey(it.time) }
                ownMinuteKeys(context, readings.first().time, readings.last().time.plusSeconds(60), among = minutes)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptySet()
        }
    }
}
