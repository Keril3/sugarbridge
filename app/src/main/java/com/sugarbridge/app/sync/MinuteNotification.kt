package com.sugarbridge.app.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import com.sugarbridge.app.MainActivity
import com.sugarbridge.app.R
import com.sugarbridge.app.glucose.GlucoseLevel
import com.sugarbridge.app.glucose.Reading
import com.sugarbridge.app.glucose.formatGlucose
import com.sugarbridge.app.glucose.isStale
import com.sugarbridge.app.glucose.levelOf
import com.sugarbridge.app.glucose.text
import com.sugarbridge.app.glucose.trendAngle
import com.sugarbridge.app.settings.AppSettings
import com.sugarbridge.app.settings.ThemeMode
import com.sugarbridge.app.ui.clockFormat
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * What minute mode's notification looks like: the glucose with its number in the status bar, what went wrong, or the
 * quiet "keeping an eye on it". [LiveSyncService] decides when it is posted.
 */
internal class MinuteNotification(private val service: Context) {

    /**
     * The notification's time, fixed while the service runs. Android sorts ongoing notifications by it; a new
     * time on every update moved SugarBridge first each minute and back again when another app (a VPN, say)
     * updated its own. With a fixed time only the number and the arrow change.
     */
    private val shownSince = System.currentTimeMillis()

    /** One look of the notification. The [key] tells whether it changed; it is drawn only when [build] is called. */
    class Look(val key: String, val build: () -> Notification)

    fun look(s: AppSettings, latest: Reading?, problem: Problem?, now: Instant = Instant.now()): Look {
        val channel = if (s.liveShowValue) LiveSyncService.CHANNEL_LIVE else LiveSyncService.CHANNEL_QUIET
        if (problem != null) {   // failures are reported in the quiet mode too
            val (title, text) = describe(problem, latest, s)
            return Look("problem|$channel|$title|$text|${s.theme}") { builder(s, channel, title, text).build() }
        }
        if (s.liveShowValue && latest != null) {
            // between two asks every value grows old: with one every 10 minutes that alone is no reason to take it away
            val whenAsked = now.minus(Duration.ofMinutes(s.liveMinutes.toLong()))
            return if (latest.isStale(whenAsked)) stale(latest, s) else glucose(latest, s)
        }
        val every = if (s.liveMinutes == 1) string(R.string.notif_every_minute) else string(R.string.notif_every, s.liveMinutes)
        return Look("quiet|$channel|$every|${s.theme}") { builder(s, channel, string(R.string.notif_watching), every).build() }
    }

    /** A message that stays when the service stops, such as "sign in again". */
    fun message(s: AppSettings, text: String): Notification =
        builder(s, LiveSyncService.CHANNEL_LIVE, text, null).setOngoing(false).build()

    private fun glucose(r: Reading, s: AppSettings): Look {
        val value = formatGlucose(r.mgDl, s.unit)
        val trend = if (s.liveArrow) r.trend else 0
        val title = r.copy(trend = trend).text(string(s.unit.label), s.unit)
        val level = when (levelOf(r.mgDl, s.lowMgDl, s.highMgDl)) {
            GlucoseLevel.LOW -> R.string.level_low
            GlucoseLevel.IN_RANGE -> R.string.level_in_range
            GlucoseLevel.HIGH -> R.string.level_high
        }
        val text = string(R.string.notif_value_text, clock(r), string(level))
        val number = s.liveStatusValue
        val arrow = s.liveArrow && trendAngle(trend) != null
        val parts = "$number|$arrow|${s.statusArrowAbove}|${s.statusNumberSize}|${s.statusArrowSize}|${s.theme}"
        return Look("value|$title|$text|$parts") {
            // the status bar icon: the number and the arrow as chosen, either alone; Tenshi-chan only without both
            val icon = when {
                number && arrow && s.statusArrowAbove -> StatusIcon.above(value, trend, s.statusNumberSize, s.statusArrowSize)
                number && arrow -> StatusIcon.beside(value, trend, s.statusNumberSize, s.statusArrowSize)
                number -> StatusIcon.number(value, s.statusNumberSize)
                arrow -> StatusIcon.arrow(trend, s.statusArrowSize)
                else -> null
            }?.let { Icon.createWithBitmap(it) }
            builder(s, LiveSyncService.CHANNEL_LIVE, title, text, icon).build()
        }
    }

    /**
     * No new reading for a while: the sensor ended, or LibreLink doesn't upload. The number and the arrow leave the
     * status bar, where nothing would tell that they are old, and the notification says when the last value was read.
     */
    private fun stale(r: Reading, s: AppSettings): Look {
        val title = lastValue(r, s)
        val text = string(R.string.home_stale)
        return Look("stale|$title|$text|${s.theme}") {
            builder(s, LiveSyncService.CHANNEL_LIVE, title, text).setStyle(Notification.BigTextStyle().bigText(text)).build()
        }
    }

    /**
     * Title and text of the notification about a failure, in the current language. Without the internet or
     * LibreLinkUp it also tells the last value and its time, and that SugarBridge tries again by itself.
     */
    private fun describe(p: Problem, latest: Reading?, s: AppSettings): Pair<String, String?> {
        val lastAndRetry = listOfNotNull(latest?.let { lastValue(it, s) }, string(R.string.notif_retry)).joinToString(" · ")
        val reason = p.text(service.resources)
        return when (p.code) {
            Problem.Code.NO_HEALTH_CONNECT, Problem.Code.NO_PERMISSION, Problem.Code.SIGNED_OUT -> string(R.string.notif_problem, reason) to null
            Problem.Code.RATE_LIMITED -> string(R.string.notif_wait) to reason
            Problem.Code.OFFLINE -> string(R.string.notif_no_internet) to lastAndRetry
            Problem.Code.NETWORK, Problem.Code.SERVER -> string(R.string.notif_offline) to lastAndRetry
            else -> string(R.string.notif_failed) to reason
        }
    }

    /** "Last value 6.4 mmol/L at 18:05". */
    private fun lastValue(r: Reading, s: AppSettings) =
        string(R.string.notif_last, r.copy(trend = 0).text(string(s.unit.label), s.unit), clock(r))

    private fun clock(r: Reading): String = r.time.atZone(ZoneId.systemDefault()).format(clockFormat(service))

    private fun string(id: Int, vararg args: Any): String = service.getString(id, *args)

    private fun builder(s: AppSettings, channel: String, title: String, text: String?, icon: Icon? = null): Notification.Builder {
        val openApp = Intent(service, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)   // don't stack copies of the screen
        val open = PendingIntent.getActivity(service, 0, openApp, PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(service, 1, LiveSyncService.intent(service, LiveSyncService.ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val dismissed = PendingIntent.getService(service, 2, LiveSyncService.intent(service, LiveSyncService.ACTION_DISMISSED), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(service, channel)
            .setSmallIcon(icon ?: Icon.createWithResource(service, R.drawable.ic_stat_tenshi))
            .setContentTitle(title)
            .apply { if (text != null) setContentText(text) }
            .setContentIntent(open)
            .setDeleteIntent(dismissed)
            .setOngoing(true)
            .setWhen(shownSince)      // the same time on every update: the notification keeps its place
            .setShowWhen(false)
            .setOnlyAlertOnce(true)   // update silently, without sound or vibration
            .apply { background(s.theme) }
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, string(R.string.notif_stop), stop).build())
    }

    /**
     * The notification's background follows the app's theme: the phone's own, or light or dark as chosen in
     * Settings. Android colours the background of a foreground service's notification on request and picks
     * text that reads on it; with the phone's theme only the icon and the app's name get the accent.
     */
    private fun Notification.Builder.background(theme: ThemeMode) {
        when (theme) {
            ThemeMode.SYSTEM, ThemeMode.NEUTRAL -> setColor(NOTIFICATION_ACCENT)   // the neutral theme is light or dark as the phone is
            ThemeMode.LIGHT -> setColorized(true).setColor(LIGHT_BACKGROUND)
            ThemeMode.DARK -> setColorized(true).setColor(DARK_BACKGROUND)
        }
    }

    private companion object {
        const val LIGHT_BACKGROUND = 0xFFFFFFFF.toInt()
        const val DARK_BACKGROUND = 0xFF10183E.toInt()   // the night windows of the app
    }
}

/** Tenshi-chan's pink: the accent of every notification of the app. */
internal const val NOTIFICATION_ACCENT = 0xFFF06FA4.toInt()

/**
 * Notification channels of minute mode. Also created when the app starts: a channel's settings can't be opened
 * before it exists. Creating them again renames them to the current language.
 */
fun createNotificationChannels(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.deleteNotificationChannel(LiveSyncService.LEGACY_CHANNEL)
    manager.cancel(LiveSyncService.LEGACY_ARROW_ID)
    // default importance, or Android won't show the number in the status bar; sound and vibration are off
    manager.createNotificationChannel(
        NotificationChannel(LiveSyncService.CHANNEL_LIVE, context.getString(R.string.channel_live), NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = context.getString(R.string.channel_live_description)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
    )
    manager.createNotificationChannel(
        NotificationChannel(LiveSyncService.CHANNEL_QUIET, context.getString(R.string.channel_quiet), NotificationManager.IMPORTANCE_MIN).apply {
            description = context.getString(R.string.channel_quiet_description)
            setShowBadge(false)
        }
    )
}
