package com.sugarbridge.app.debug

import android.content.Context
import androidx.core.content.edit
import com.sugarbridge.app.settings.SettingsStore
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** One line of the event log. A data class: a log read again unchanged doesn't redraw the screen. */
data class LogEntry(val at: Instant, val kind: String, val text: String)

/**
 * What happened when: every sync with its trigger and result, the minute mode starting and stopping, Doze and
 * the screen. The developer tools show it to find out where a delay comes from. It stays on the phone, for as
 * many days as the developer tools keep it (see AppSettings.logDays): minute mode writes 200 to 300 kilobytes a day.
 */
object DebugLog {
    private const val FILE = "events.log"
    private const val PREFS = "debug"
    private const val MAX_BYTES = 8_000_000L   // far more than the longest choice, two weeks: only against something gone wrong
    private const val DAY_MS = 24 * 3_600_000L
    private const val PRUNE_EVERY_MS = 3_600_000L
    private val lock = Any()
    @Volatile private var prunedAt = 0L

    fun add(context: Context, kind: String, text: String) {
        val line = "${System.currentTimeMillis()}\t$kind\t${text.replace('\n', ' ').replace('\t', ' ')}\n"
        synchronized(lock) {
            runCatching {
                val file = file(context)
                file.appendText(line)
                if (file.length() > MAX_BYTES) file.readLines().let { rewrite(file, it.takeLast(it.size / 2)) }
            }
        }
        // lines older than the days kept go, checked at most once an hour; megabytes, so not on the thread that logs
        val now = System.currentTimeMillis()
        if (now - prunedAt > PRUNE_EVERY_MS) {
            prunedAt = now
            CoroutineScope(Dispatchers.IO).launch { prune(context) }
        }
    }

    /**
     * Drops the lines older than [days], by default the days the developer tools keep. Not for a few of them: writing
     * the whole file anew every hour would wear the storage. They go once the oldest is an eighth of that time over,
     * and until then [read] leaves them out.
     */
    fun prune(context: Context, days: Int = SettingsStore(context).load().logDays) {
        synchronized(lock) {
            runCatching {
                val file = file(context)
                if (!file.exists()) return
                val cutoff = System.currentTimeMillis() - days * DAY_MS
                val oldest = file.useLines { it.firstOrNull() }?.let(::parse)?.at?.toEpochMilli()
                if (oldest != null && oldest >= cutoff - days * DAY_MS / 8) return
                rewrite(file, keepSince(file.readLines(), cutoff))
            }
        }
    }

    private fun rewrite(file: File, lines: List<String>) =
        file.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n"))

    /** The lines written at [cutoff] (epoch milliseconds) or later; a line that can't be read goes too. */
    internal fun keepSince(lines: List<String>, cutoff: Long): List<String> =
        lines.filter { line -> line.substringBefore('\t').toLongOrNull()?.let { it >= cutoff } ?: false }

    /** Where the kept period starts, for the lines read from elsewhere (Samsung Health's). */
    fun keptSince(context: Context): Instant = maxOf(daysAgo(context), clearedAt(context))

    private fun daysAgo(context: Context): Instant = Instant.now().minusMillis(SettingsStore(context).load().logDays * DAY_MS)

    /** An entry's text for reading: each part after "; " on a line of its own. */
    fun readable(text: String): String = text.split("; ").joinToString("\n")

    /** The entries of the days kept, oldest first. */
    fun read(context: Context): List<LogEntry> {
        val since = daysAgo(context)
        val lines = synchronized(lock) { runCatching { file(context).takeIf { it.exists() }?.readLines().orEmpty() }.getOrDefault(emptyList()) }
        return lines.mapNotNull(::parse).filter { !it.at.isBefore(since) }
    }

    /**
     * Empties the log, and the copy made to be shared. Samsung Health's lines aren't kept in it but read from Android's
     * usage statistics each time, so the moment of clearing is remembered and nothing older is shown again (see [clearedAt]).
     */
    fun clear(context: Context) {
        synchronized(lock) { file(context).delete() }
        sharedLog(context).delete()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putLong("cleared_at", System.currentTimeMillis()) }
    }

    /** When the log was last cleared, or the beginning of time. */
    fun clearedAt(context: Context): Instant =
        Instant.ofEpochMilli(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("cleared_at", 0))

    /** The log as plain text for copying or sending, newest first, up to [maxChars]: then the oldest entries are left out. */
    fun format(entries: List<LogEntry>, zone: ZoneId = ZoneId.systemDefault(), maxChars: Int = Int.MAX_VALUE): String = buildString {
        for (e in entries.asReversed()) {
            val line = "${e.at.atZone(zone).format(STAMP)}  ${e.kind}  ${e.text}"
            if (length + line.length >= maxChars) break
            if (isNotEmpty()) append('\n')
            append(line)
        }
    }

    internal fun parse(line: String): LogEntry? {
        val parts = line.split('\t', limit = 3)
        if (parts.size < 3) return null
        val millis = parts[0].toLongOrNull() ?: return null
        return LogEntry(Instant.ofEpochMilli(millis), parts[1], parts[2])
    }

    private fun file(context: Context) = File(context.filesDir, FILE)

    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss")
}
