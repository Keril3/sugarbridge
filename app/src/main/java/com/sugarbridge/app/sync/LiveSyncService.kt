package com.sugarbridge.app.sync

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.sugarbridge.app.R
import com.sugarbridge.app.debug.DebugLog
import com.sugarbridge.app.glucose.Reading
import com.sugarbridge.app.libre.Libre
import com.sugarbridge.app.libre.LoginFailed
import com.sugarbridge.app.libre.RateLimited
import com.sugarbridge.app.settings.AppSettings
import com.sugarbridge.app.settings.SettingsStore
import com.sugarbridge.app.settings.minuteModeOff
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Minute mode: a foreground service that syncs every N minutes and shows glucose in a notification.
 * Without such a service Android doesn't allow background work more often than every 15 minutes, and the
 * service must have a notification. It can be made quiet (no glucose) or turned off in the channel settings.
 */
class LiveSyncService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private var keepAwake: PowerManager.WakeLock? = null   // only when an alarm can't be used, see wakesByAlarm
    private val pollLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SugarBridge:poll")
            .apply { setReferenceCounted(false) }
    }
    private val alarms by lazy { getSystemService(AlarmManager::class.java) }
    private val tickIntent by lazy {
        PendingIntent.getBroadcast(this, 3, Intent(ACTION_TICK).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
    private val tick = Channel<Unit>(Channel.CONFLATED)     // time for the next poll
    @Volatile private var failures = 0              // connection failures in a row
    @Volatile private var connectionBackAt = 0L     // SystemClock.elapsedRealtime() when the connection last came back after failing
    @Volatile private var asksSlowly = false        // without a connection or a new reading: every 5 minutes
    @Volatile private var lastSyncAt = 0L           // SystemClock.elapsedRealtime() of the last request
    @Volatile private var dueAt = 0L                // … and when the next one is due
    @Volatile private var latest: Reading? = null
    @Volatile private var problem: Problem? = null  // the last failure, until a sync succeeds

    private val notification by lazy { MinuteNotification(this) }

    // what is on the screen: read and changed only under this object's lock, by the loop and by the main thread
    private var hidden = false              // it was swiped away: don't bring it back until settings change
    private var ended = false               // the service is ending: nothing is posted any more
    private var leavesMessage = false       // it ended by itself, and its last message stays
    private var lastPosted: String? = null  // the look posted last

    /** When to ask: just after LibreLinkUp should have the next reading. It keeps learning while the service runs. */
    private val clock by lazy { AskClock(SyncStore(this).quickestDeliverySeconds() ?: AskClock.DEFAULT_OFFSET_S) }

    /**
     * The app syncs outside this service too: when it is opened, with "Sync now" and in the background job.
     * Every saved sync redraws the notification at once, so it never lags behind the app.
     */
    private val syncListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SyncStore.KEY_OK_AT) {
            latest = newerOf(SyncStore(this).snapshot().recent.lastOrNull(), latest)
            problem = null
            safePost(SettingsStore(this).load())
        }
    }

    /** Doze and the screen go to the event log: they explain gaps between polls. */
    private val phoneListener = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val text = when (intent.action) {
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED ->
                    if (getSystemService(PowerManager::class.java).isDeviceIdleMode) "Doze on" else "Doze off"
                Intent.ACTION_SCREEN_ON -> {
                    askIfLate()
                    safePost(SettingsStore(context).load())   // the value may have grown old while the phone slept
                    "screen on"
                }
                Intent.ACTION_SCREEN_OFF -> "screen off"
                else -> return
            }
            DebugLog.add(context, "phone", text)
        }
    }

    /** The alarm woke the phone: stay awake for the poll, Android lets go as soon as this returns. */
    private val tickListener = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = askNow()
    }

    /**
     * The connection is back after failing: ask at once instead of at the next round. Both when a network appears and
     * when Android has checked that it reaches the internet, which may be seconds later: until then the ask can fail.
     */
    private val networkListener = object : ConnectivityManager.NetworkCallback() {
        private var works = false

        override fun onAvailable(network: Network) {
            works = false
            connectionBack()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val checked = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (checked && !works) connectionBack()
            works = checked
        }
    }

    private fun connectionBack() {
        if (failures == 0) return
        connectionBackAt = SystemClock.elapsedRealtime()
        askNow()
    }

    /** Ends the wait for the next poll. */
    private fun askNow() {
        holdForPoll()
        tick.trySend(Unit)
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        registerReceiver(tickListener, IntentFilter(ACTION_TICK), RECEIVER_NOT_EXPORTED)
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkListener)
        getSharedPreferences(SyncStore.NAME, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(syncListener)
        val events = IntentFilter().apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        registerReceiver(phoneListener, events, RECEIVER_NOT_EXPORTED)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {   // the "Stop" button in the notification
                SettingsStore(this).update { it.minuteModeOff() }
                scheduleSync(this)   // the background sync minute mode switched off is back
                return end()
            }
            ACTION_DISMISSED -> {   // the notification was swiped away (Android 14+ allows it); the service keeps working
                // or it stopped before and this is the notification it left behind: then there is nothing to keep running
                if (loop?.isActive != true) return end()
                val settings = SettingsStore(this).load()
                // pinned: put it straight back, so it can't be lost by an accidental swipe
                if (settings.livePinned) postAgain(settings) else synchronized(this) { hidden = true }
                return START_STICKY
            }
            ACTION_RELOAD -> {   // settings changed: apply them right away
                loop?.cancel()
                loop = null
            }
        }
        val settings = SettingsStore(this).load()
        createNotificationChannels(this)
        if (latest == null) latest = SyncStore(this).snapshot().recent.lastOrNull()   // show the last known value at once
        // first of all, whatever comes next: Android closes an app that asked for such a service and got none
        if (!goForeground(settings)) return end()
        // e.g. the system restarted the service, but the mode has been turned off
        if (!settings.liveEnabled) return end()
        if (loop?.isActive != true) {
            Log.i(SyncWorker.TAG, "minute mode: every ${settings.liveMinutes} min, glucose in the notification: ${settings.liveShowValue}")
            DebugLog.add(this, "service", "minute mode on: every ${settings.liveMinutes} min, keep awake ${settings.liveKeepAwake}")
            loop = scope.launch { runLoop() }
        }
        return START_STICKY
    }

    /** Shows the notification, which makes the service a foreground one. Android may refuse it from the background. */
    @Synchronized
    private fun goForeground(settings: AppSettings): Boolean = try {
        val look = notification.look(settings, latest, problem)
        startForeground(NOTIFICATION_ID, look.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        lastPosted = look.key
        hidden = false   // this brings back one that was swiped away: from here on it must follow the glucose, not stand still
        true
    } catch (e: Exception) {
        Log.e(SyncWorker.TAG, "startForeground failed", e)
        DebugLog.add(this, "error", "minute mode couldn't start: ${e.message ?: e.javaClass.simpleName}")   // MinuteWatchWorker tries again
        false
    }

    /** The service ends, and so does its notification, also one left behind when it ended before (see onDestroy). */
    private fun end(): Int {
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
    }

    /** The app language changed: rename the channels and redraw the notification in it. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        createNotificationChannels(this)
        postAgain(SettingsStore(this).load())
    }

    override fun onDestroy() {
        running = false
        DebugLog.add(this, "service", "minute mode off")
        synchronized(this) {
            // a sync ending just now may have posted once more: an old value must not stay in the status bar for good
            ended = true
            if (!leavesMessage) getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        }
        runCatching { unregisterReceiver(phoneListener) }
        runCatching { unregisterReceiver(tickListener) }
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkListener) }
        alarms.cancel(tickIntent)
        getSharedPreferences(SyncStore.NAME, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(syncListener)
        scope.cancel()
        keepAwake?.let { if (it.isHeld) it.release() }
        releasePollLock()
        super.onDestroy()
    }

    private suspend fun runLoop() {
        clock.reset()   // the interval may have changed
        // After the loop restarts, don't poll LibreLinkUp more often than once a minute. A wait like any other, with its
        // alarm: after a change in Settings the phone is often locked at once, and would sleep through a plain delay
        val tooSoon = lastSyncAt + MIN_GAP_MS - SystemClock.elapsedRealtime()
        if (lastSyncAt > 0 && tooSoon > 0) {
            val changed = SettingsStore(this).load()
            holdWakeLock(changed)
            waitForNextPoll(tooSoon, changed)
        }
        while (currentCoroutineContext().isActive) {
            holdForPoll()   // awake for this round, until the next wake-up is set
            var settings = SettingsStore(this).load()
            holdWakeLock(settings)
            var pause = settings.liveMinutes * 60_000L
            val now = SystemClock.elapsedRealtime()
            // a gap much longer than planned means Android held the service back (Doze, battery limits)
            val trigger = when {
                lastSyncAt == 0L -> "minute, first"
                clock.secondTry -> "minute, ${(now - lastSyncAt) / 1000} s after the previous, which came before the reading was there"
                else -> "minute, ${(now - lastSyncAt) / 1000} s after the previous"
            }
            lastSyncAt = now
            lastTick = System.currentTimeMillis()
            val askedAt = Instant.now()
            var cloudNewest: Instant? = null
            var answered = false
            var unreachable = false
            try {
                val result = syncAndRecord(this, trigger)
                // a reading an app on the phone brought may be newer than LibreLinkUp's: the notification keeps it
                latest = newerOf(result.latest, latest)
                cloudNewest = result.latest?.time
                answered = true
                problem = null
                failures = 0
                Log.i(SyncWorker.TAG, "minute mode: written ${result.written}")
            } catch (e: CancellationException) {
                throw e   // the service was stopped: leave the loop
            } catch (e: LoginFailed) {
                Libre.signOut(this)   // a wrong password is not retried, or the account could get locked
                finish(getString(R.string.notif_sign_in_again))
                return
            } catch (e: SyncBlocked) {
                if (e.code == Problem.Code.SIGNED_OUT) {   // nobody is signed in: nothing to poll
                    finish(getString(R.string.notif_sign_in))
                    return
                }
                problem = Problem.of(e)
            } catch (e: RateLimited) {
                pause = maxOf(pause, e.retryAfter * 1000L)   // wait as long as asked
                failures = 0   // LibreLinkUp answers: another network is no reason to ask it sooner
                problem = Problem.of(e)
            } catch (e: Exception) {
                val failure = Problem.of(e, this)
                unreachable = failure.isConnection
                if (unreachable) failures++
                // with the glucose coming from an app on the phone, the cloud out of reach changes nothing on screen
                problem = failure.takeUnless { it.isConnection && SyncStore(this).localRecent() }
            }
            problem?.let { Log.w(SyncWorker.TAG, "minute mode: ${it.code} ${it.detail.orEmpty()}") }
            settings = SettingsStore(this).load()   // settings may have changed during the request
            safePost(settings)
            val age = latest?.let { Duration.between(it.time, Instant.now()).toMillis() }
            val steady = nextPollMillis(pause, failures, age)
            noteTheRhythm(steady > pause)
            // while LibreLinkUp answers with fresh readings, the next ask is aimed at the next one; otherwise the rhythm
            val wait = if (answered && steady == pause) {
                // the aim counts from the moment of asking, the wait begins now that the request is done
                (clock.next(askedAt, cloudNewest, pause) - (SystemClock.elapsedRealtime() - now)).coerceAtLeast(1_000L)
            } else {
                clock.reset()
                // the connection came back while this request was still failing: that was no reason yet to end a wait
                if (unreachable && connectionBackAt > now) AFTER_CONNECTION_MS else steady
            }
            waitForNextPoll(wait, settings)
        }
    }

    /** Asking less often goes to the event log, once each way: it explains the gaps between polls. */
    private fun noteTheRhythm(slowly: Boolean) {
        if (slowly == asksSlowly) return
        asksSlowly = slowly
        DebugLog.add(this, "service", if (slowly) "no connection or no new readings: asking less often" else "asking on schedule again")
    }

    /**
     * With "Keep the phone awake" and without battery restrictions, an exact alarm wakes the phone for each poll
     * and the processor sleeps in between: staying awake all the time costs far more than waking up once a minute.
     * Android allows such alarms only to apps without battery restrictions, see [holdWakeLock] for the others.
     */
    private fun wakesByAlarm(s: AppSettings) = s.liveKeepAwake && alarms.canScheduleExactAlarms()

    private suspend fun waitForNextPoll(pauseMs: Long, settings: AppSettings) {
        plannedPauseMs = pauseMs
        dueAt = SystemClock.elapsedRealtime() + pauseMs
        tick.tryReceive()   // one left over from before doesn't end this wait
        val alarmSet = wakesByAlarm(settings) && setTickAlarm(pauseMs)
        releasePollLock()
        // with an alarm the timeout is only the safety net for one that never came, while the phone is awake anyway
        withTimeoutOrNull(if (alarmSet) pauseMs + ALARM_GRACE_MS else pauseMs) { tick.receive() }
        if (alarmSet) alarms.cancel(tickIntent)
    }

    @SuppressLint("MissingPermission")   // checked in wakesByAlarm: apps without battery restrictions need no permission
    private fun setTickAlarm(pauseMs: Long): Boolean = try {
        alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + pauseMs, tickIntent)
        true
    } catch (e: SecurityException) {   // the battery restrictions came back a moment ago
        false
    }

    /**
     * The screen came on after the next ask was due: the phone slept through it (without "Keep the phone awake", or
     * held back by Android). Or minute mode asks only every 5 minutes, without a connection or a new reading for half an
     * hour, and LibreLink may just have sent the readings it held. Someone is looking at the glucose now, so ask at
     * once instead of when the wait ends, still no sooner than a minute after the last ask.
     */
    private fun askIfLate() {
        if (loop?.isActive != true || lastSyncAt == 0L) return
        val now = SystemClock.elapsedRealtime()
        if (now > dueAt + LATE_MS || (asksSlowly && now - lastSyncAt > MIN_GAP_MS)) askNow()
    }

    private fun holdForPoll() = pollLock.acquire(POLL_LOCK_MS)

    private fun releasePollLock() {
        if (pollLock.isHeld) pollLock.release()
    }

    /** The service stops by itself, and its last message stays: what has to be done for minute mode to go on. */
    private fun finish(message: String) {
        synchronized(this) {
            if (ended) return
            ended = true
            leavesMessage = true
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification.message(SettingsStore(this).load(), message))
        }
        running = false
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun postAgain(settings: AppSettings) {
        synchronized(this) { lastPosted = null }
        safePost(settings)
    }

    /** Posting must never break the loop: a failure here would freeze the notification for good. */
    private fun safePost(settings: AppSettings) {
        try {
            post(settings)
        } catch (e: Exception) {
            Log.e(SyncWorker.TAG, "couldn't update the notification", e)
        }
    }

    @Synchronized
    private fun post(settings: AppSettings) {
        if (hidden || ended) return
        val look = notification.look(settings, latest, problem)
        if (look.key == lastPosted) return   // nothing changed: don't bother the system, nor draw the icon for nothing
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, look.build())
        lastPosted = look.key
    }

    /**
     * "Keep the phone awake" while Android allows no alarm for it (with battery restrictions): the processor doesn't
     * sleep at all, so the pause between polls doesn't stretch.
     */
    private fun holdWakeLock(s: AppSettings) {
        if (s.liveKeepAwake && !wakesByAlarm(s)) {
            val lock = keepAwake ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SugarBridge:live")
                .apply { setReferenceCounted(false) }
                .also { keepAwake = it }
            lock.acquire((s.liveMinutes + 5) * 60_000L)   // extended on every round of the loop
        } else {
            keepAwake?.let { if (it.isHeld) it.release() }
        }
    }

    companion object {
        /** For the developer tools: whether the service runs in this process and when it last asked LibreLinkUp. */
        @Volatile var running = false
            private set
        @Volatile var lastTick = 0L
            private set

        /** How long the service waits between polls right now, for the developer tools. */
        @Volatile var plannedPauseMs = 0L
            private set

        // "live" was used by version 1.0.0 with LOW importance: such notifications get no status bar icon,
        // and an app can't change the importance of an existing channel, hence the new id
        const val CHANNEL_LIVE = "glucose"
        internal const val LEGACY_CHANNEL = "live"
        const val CHANNEL_QUIET = "quiet"
        const val NOTIFICATION_ID = 1
        internal const val LEGACY_ARROW_ID = 2   // 1.10.0 showed the arrow in a notification of its own
        internal const val ACTION_STOP = "stop"
        internal const val ACTION_DISMISSED = "dismissed"
        private const val ACTION_RELOAD = "reload"
        private const val ACTION_TICK = "com.sugarbridge.app.MINUTE_TICK"
        private const val POLL_LOCK_MS = 2 * 60_000L      // a poll takes seconds; a longest one is under this
        private const val ALARM_GRACE_MS = 30_000L
        private const val MIN_GAP_MS = 55_000L
        private const val LATE_MS = 5_000L              // an ask this long overdue: the phone slept through it
        private const val AFTER_CONNECTION_MS = 3_000L  // a new connection gets a moment to settle
        private const val AT_WORK_GRACE_MS = 3 * 60_000L

        /** Whether minute mode is at work: its service runs and asked LibreLinkUp when it was to. */
        fun isAtWork(now: Long = System.currentTimeMillis()): Boolean =
            running && now - lastTick in 0..plannedPauseMs + AT_WORK_GRACE_MS

        /** Starts minute mode, unless it runs: starting it again would bring back a notification that was swiped away. */
        fun start(context: Context) {
            if (!running) send(context, null)
        }

        /** Applies new settings to the running service, or starts it. */
        fun reload(context: Context) = send(context, ACTION_RELOAD)

        fun stop(context: Context) {
            running = false   // it is ending: a start that follows at once must not be taken for needless
            context.stopService(Intent(context, LiveSyncService::class.java))
            context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)   // the message of one that ended by itself
        }

        internal fun intent(context: Context, action: String?): Intent = Intent(context, LiveSyncService::class.java).setAction(action)

        private fun send(context: Context, action: String?) {
            try {
                context.startForegroundService(intent(context, action))
            } catch (e: Exception) {   // Android refuses it from the background, unless the battery restrictions are removed
                Log.e(SyncWorker.TAG, "couldn't start minute mode", e)
                DebugLog.add(context, "error", "minute mode couldn't start: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }
}
