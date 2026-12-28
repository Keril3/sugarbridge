package com.sugarbridge.app.debug

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The most characters that go to the clipboard, about a day of minute mode. Android passes at most a megabyte between apps
 * at a time and closes the one that tries more.
 */
private const val CLIPBOARD_CHARS = 200_000

/** The status and the log as text, for a bug report. */
internal fun logReport(status: List<StatusLine>, log: List<LogEntry>, maxChars: Int = Int.MAX_VALUE): String =
    status.joinToString("\n") { "${it.label}: ${it.value}" } + "\n\n" + DebugLog.format(log, maxChars = maxChars)

/** The report with the newest part of the log, on the clipboard. Android confirms it itself. */
suspend fun copyLog(context: Context, status: List<StatusLine>, log: List<LogEntry>) {
    val clip = ClipData.newPlainText("SugarBridge", withContext(Dispatchers.Default) { logReport(status, log, CLIPBOARD_CHARS) })
    // the log has glucose values in it: Android doesn't show it in its clipboard preview
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

/** The whole report as a text file for the app chosen in Android's "Share": as text it would be too large for Android. */
suspend fun shareLog(context: Context, status: List<StatusLine>, log: List<LogEntry>) {
    val send = withContext(Dispatchers.IO) { sendIntent(context, status, log) }
    context.startActivity(Intent.createChooser(send, null))
}

/** The file made for "Share", in the folder that res/xml/shared_files.xml opens; it stays until the next one or "Clear". */
internal fun sharedLog(context: Context) = File(context.cacheDir, "shared/SugarBridge-log.txt")

internal fun sendIntent(context: Context, status: List<StatusLine>, log: List<LogEntry>): Intent {
    val file = sharedLog(context)
    file.parentFile?.mkdirs()
    file.writeText(logReport(status, log))
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    return Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).apply {
        clipData = ClipData.newRawUri(null, uri)   // passes the permission to read the file on through Android's chooser
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
