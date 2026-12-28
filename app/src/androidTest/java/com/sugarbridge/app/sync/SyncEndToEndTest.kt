package com.sugarbridge.app.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.sugarbridge.app.MainActivity
import com.sugarbridge.app.R
import com.sugarbridge.app.debug.DebugLog
import com.sugarbridge.app.glucose.GlucoseUnit
import com.sugarbridge.app.glucose.Reading
import com.sugarbridge.app.glucose.formatGlucose
import com.sugarbridge.app.health.HealthConnectState
import com.sugarbridge.app.health.WRITE_GLUCOSE
import com.sugarbridge.app.health.deleteOwnGlucose
import com.sugarbridge.app.health.healthConnectState
import com.sugarbridge.app.health.ownMinuteKeys
import com.sugarbridge.app.libre.AccountStore
import com.sugarbridge.app.libre.Libre
import com.sugarbridge.app.local.LocalReadings
import com.sugarbridge.app.openApp
import com.sugarbridge.app.resourcesIn
import com.sugarbridge.app.settings.AppSettings
import com.sugarbridge.app.settings.SettingsStore
import com.sugarbridge.app.settings.ThemeMode
import com.sugarbridge.app.useAppLanguage
import com.sugarbridge.app.withUpdateOffers
import com.sugarbridge.app.withoutUpdateOffers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlinx.coroutines.runBlocking

/**
 * The whole chain on a device: a fake LibreLinkUp → sync → Health Connect,
 * and minute mode with glucose in the notification, in two languages.
 */
@RunWith(AndroidJUnit4::class)
class SyncEndToEndTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val from = Instant.now().minus(Duration.ofHours(14))
    private val to = Instant.now().plus(Duration.ofHours(1))
    private lateinit var cloud: FakeCloud

    private fun clearSyncState() {
        context.getSharedPreferences(SyncStore.NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** Signs in to this LibreLinkUp, with nothing synced yet. */
    private fun useCloud(fake: FakeCloud) {
        cloud = fake
        Libre.signOut(context)
        Libre.transportForTests = fake
        Libre.signIn(context, "e2e@example.com", "secret")
        clearSyncState()
    }

    @Before
    fun setUp() {
        assumeTrue("Health Connect is not available", healthConnectState(context) == HealthConnectState.AVAILABLE)
        withoutUpdateOffers(context)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, WRITE_GLUCOSE)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        useCloud(FakeCloud(start = Instant.now().minusSeconds(180)))   // the latest reading is 3.5 minutes old
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0))
        runBlocking { deleteOwnGlucose(context, from, to) }
    }

    @After
    fun tearDown() {
        withUpdateOffers(context)
        LiveSyncService.stop(context)
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0))
        runBlocking { deleteOwnGlucose(context, from, to) }
        Libre.signOut(context)
        Libre.transportForTests = null
        clearSyncState()
        useAppLanguage(context, null)
    }

    @Test
    fun everyReadingIsWrittenOnce() = runBlocking {
        val first = syncOnce(context)
        assertEquals(49, first.written)   // 48 history points + the current reading
        assertEquals(0, syncOnce(context).written)

        cloud.tick(60, 120.0)   // a new reading a minute later
        val third = syncOnce(context)
        assertEquals(1, third.written)
        assertEquals(120.0, third.latest!!.mgDl, 0.0)
        assertEquals(50, ownMinuteKeys(context, from, to).size)

        val snapshot = SyncStore(context).snapshot()
        assertEquals(1, snapshot.lastWritten)
        assertEquals(50, snapshot.recent.size)

        // the sensor clock runs ahead: Health Connect would reject a reading "from the future" with the whole batch
        cloud.tick(600, 130.0)
        val fourth = syncOnce(context)
        assertEquals(0, fourth.written)
        assertEquals(130.0, fourth.latest!!.mgDl, 0.0)   // it is still shown on screen
    }

    @Test
    fun liveModeShowsGlucoseThenGoesQuietInEnglish() = liveModeShowsGlucoseThenGoesQuiet("en")

    @Test
    fun liveModeShowsGlucoseThenGoesQuietInRussian() = liveModeShowsGlucoseThenGoesQuiet("ru")

    private fun liveModeShowsGlucoseThenGoesQuiet(language: String) {
        useAppLanguage(context, language)
        val res = resourcesIn(context, language)
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveShowValue = true, liveKeepAwake = false))
        // with the app on screen Android allows starting the service; MainActivity starts it by itself.
        // No ActivityScenario: it waits for the main thread to go idle, and animations on the emulator never let it
        openApp()

        val unit = res.getString(R.string.unit_mmol)
        val withValue = waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(unit) }
        assertTrue(withValue, withValue.contains(formatGlucose(115.0, GlucoseUnit.MMOL, res.configuration.locales[0])))
        assertTrue(withValue, withValue.contains(res.getString(R.string.level_in_range)))
        Thread.sleep(1500)
        saveScreenshot(language, "statusbar")   // glucose as a number in the status bar
        screenshotOfShade(language, "notification")

        SettingsStore(context).update { it.copy(liveShowValue = false) }
        LiveSyncService.reload(context)
        val quiet = waitForNotification { it.contains(LiveSyncService.CHANNEL_QUIET) }
        assertTrue(quiet, quiet.contains(res.getString(R.string.notif_watching)))

        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    /**
     * The app syncs by itself too: when opened, by "Sync now" and in the background. The notification must
     * show that newer value at once, not only on the service's own next round, which may be minutes away.
     */
    @Test
    fun notificationFollowsSyncsMadeOutsideTheService() {
        useAppLanguage(context, "en")
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false))
        openApp()
        val before = waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(formatGlucose(115.0, GlucoseUnit.MMOL)) }
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()

        cloud.tick(60, 160.0)
        runBlocking { syncAndRecord(context) }   // what the app, the background job or "Sync now" do
        val after = waitForNotification(timeoutMs = 10_000) { it.contains(formatGlucose(160.0, GlucoseUnit.MMOL)) }
        assertTrue("$before → $after", after.contains(LiveSyncService.CHANNEL_LIVE))
    }

    /**
     * One status bar icon for the parts chosen in Settings: the arrow over the number or beside it, the number
     * alone, the arrow alone, and Tenshi-chan only without both. The arrow's own notification of 1.10.0, left
     * behind by the update, is cleared away.
     */
    @Test
    fun theStatusBarIconShowsTheChosenParts() {
        useAppLanguage(context, "en")
        val manager = context.getSystemService(NotificationManager::class.java)
        createNotificationChannels(context)
        manager.notify(
            LiveSyncService.LEGACY_ARROW_ID,
            Notification.Builder(context, LiveSyncService.CHANNEL_LIVE).setSmallIcon(R.drawable.ic_stat_tenshi).setContentTitle("↗ rising").setOngoing(true).build(),
        )
        val settings = AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false)
        SettingsStore(context).save(settings.copy(statusArrowAbove = false))
        openApp()
        val value = formatGlucose(115.0, GlucoseUnit.MMOL)
        waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(value) }
        assertTrue("the old arrow notification is gone", manager.activeNotifications.none { it.id == LiveSyncService.LEGACY_ARROW_ID })
        val (n, a) = settings.statusNumberSize to settings.statusArrowSize
        waitFor("beside") { if (looksLike(iconOf(ours()), StatusIcon.beside(value, 4, n, a))) true else null }   // LibreLinkUp says 4: rising
        assertEquals(1, manager.activeNotifications.count { it.packageName == context.packageName && it.notification.channelId == LiveSyncService.CHANNEL_LIVE })

        SettingsStore(context).update { it.copy(statusArrowAbove = true) }
        LiveSyncService.reload(context)
        waitFor("over the number") { if (looksLike(iconOf(ours()), StatusIcon.above(value, 4, n, a))) true else null }

        SettingsStore(context).update { it.copy(liveStatusValue = false) }   // the arrow alone
        LiveSyncService.reload(context)
        waitFor("the arrow alone") { if (looksLike(iconOf(ours()), StatusIcon.arrow(4, a)!!)) true else null }

        SettingsStore(context).update { it.copy(liveStatusValue = true, liveArrow = false) }   // the number alone
        LiveSyncService.reload(context)
        waitFor("the number alone") { if (looksLike(iconOf(ours()), StatusIcon.number(value, n))) true else null }

        SettingsStore(context).update { it.copy(liveStatusValue = false) }   // neither: Tenshi-chan
        LiveSyncService.reload(context)
        waitFor("Tenshi-chan") { if (ours().notification.smallIcon.type == Icon.TYPE_RESOURCE) true else null }
    }

    /**
     * The notification's background follows the app's theme: the phone's own with "Like the phone", light or
     * dark when chosen. Changing the theme redraws it at once.
     */
    @Test
    fun theNotificationFollowsTheTheme() {
        useAppLanguage(context, "en")
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false))
        openApp()
        waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(formatGlucose(115.0, GlucoseUnit.MMOL)) }
        fun colorized(n: Notification) = n.extras.getBoolean(Notification.EXTRA_COLORIZED)
        assertFalse("the phone's own background", colorized(ours().notification))

        SettingsStore(context).update { it.copy(theme = ThemeMode.DARK) }
        LiveSyncService.reload(context)
        val dark = waitFor("a dark background") { ours().notification.takeIf { colorized(it) } }
        assertTrue("dark: ${Integer.toHexString(dark.color)}", Color.luminance(dark.color) < 0.1f)
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        screenshotOfShade("en", "notification_dark")
        instrumentation.uiAutomation.executeShellCommand("cmd statusbar collapse").close()

        SettingsStore(context).update { it.copy(theme = ThemeMode.LIGHT) }
        LiveSyncService.reload(context)
        val light = waitFor("a light background") { ours().notification.takeIf { colorized(it) && Color.luminance(it.color) > 0.9f } }
        assertTrue(Color.luminance(light.color) > 0.9f)

        SettingsStore(context).update { it.copy(theme = ThemeMode.SYSTEM) }
        LiveSyncService.reload(context)
        waitFor("the phone's background again") { if (!colorized(ours().notification)) true else null }
    }

    private fun iconOf(n: StatusBarNotification) = (n.notification.smallIcon.loadDrawable(context) as BitmapDrawable).bitmap

    private fun <T : Any> waitFor(what: String, timeoutMs: Long = 15_000, get: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            runCatching(get).getOrNull()?.let { return it }
            Thread.sleep(250)
        }
        throw AssertionError("timed out waiting for $what")
    }

    /** Android scales a posted icon down, so the shapes are compared at one small size by their opacity. */
    private fun looksLike(icon: Bitmap, expected: Bitmap): Boolean {
        val n = 40
        val a = Bitmap.createScaledBitmap(icon, n, n, true)
        val b = Bitmap.createScaledBitmap(expected, n, n, true)
        var diff = 0L
        for (x in 0 until n) for (y in 0 until n) diff += abs(android.graphics.Color.alpha(a.getPixel(x, y)) - android.graphics.Color.alpha(b.getPixel(x, y)))
        return diff / (n * n) < 12
    }

    /** The trend arrow and the number in the status bar each have a switch in Settings. */
    @Test
    fun arrowAndStatusBarNumberCanBeTurnedOff() {
        useAppLanguage(context, "en")
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false))
        openApp()
        val withArrow = waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(formatGlucose(115.0, GlucoseUnit.MMOL)) }
        assertTrue(withArrow, withArrow.contains("↗"))   // LibreLinkUp says 4: rising
        assertEquals(Icon.TYPE_BITMAP, smallIcon().type)   // the number drawn as the icon
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        Thread.sleep(1500)
        saveScreenshot("en", "statusbar_arrow")

        SettingsStore(context).update { it.copy(liveArrow = false) }
        LiveSyncService.reload(context)
        val noArrow = waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && !it.contains("↗") }
        assertTrue(noArrow, noArrow.contains(formatGlucose(115.0, GlucoseUnit.MMOL)))

        SettingsStore(context).update { it.copy(liveStatusValue = false) }
        LiveSyncService.reload(context)
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (smallIcon().type != Icon.TYPE_RESOURCE && SystemClock.uptimeMillis() < deadline) Thread.sleep(250)
        assertEquals(Icon.TYPE_RESOURCE, smallIcon().type)   // Tenshi-chan's icon again, the value still in the shade
        assertTrue(waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) }.contains(formatGlucose(115.0, GlucoseUnit.MMOL)))
    }

    /**
     * A new value updates the notification in place: its time stays the same, so Android keeps its place among
     * other ongoing notifications instead of moving it first on every update (it used to swap with a VPN's).
     */
    @Test
    fun updatesKeepTheNotificationsPlace() {
        useAppLanguage(context, "en")
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false))
        openApp()
        waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(formatGlucose(115.0, GlucoseUnit.MMOL)) }
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        val before = ours()

        Thread.sleep(1500)   // so that a new post time would differ
        cloud.tick(60, 160.0)
        runBlocking { syncAndRecord(context) }
        waitForNotification(timeoutMs = 10_000) { it.contains(formatGlucose(160.0, GlucoseUnit.MMOL)) }
        val after = ours()

        assertTrue("it was not updated: ${before.postTime} → ${after.postTime}", after.postTime > before.postTime)
        assertEquals("the time Android sorts by changed", before.notification.`when`, after.notification.`when`)
    }

    private fun ours() = context.getSystemService(NotificationManager::class.java).activeNotifications
        .first { it.id == LiveSyncService.NOTIFICATION_ID }

    /** The developer log gets every sync with its trigger, and the screen going off and on while minute mode runs. */
    @Test
    fun theLogRecordsSyncsAndTheScreen() {
        DebugLog.clear(context)
        useAppLanguage(context, "en")
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false))
        openApp()
        waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(formatGlucose(115.0, GlucoseUnit.MMOL)) }
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_SLEEP").close()
        Thread.sleep(2000)
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        instrumentation.uiAutomation.executeShellCommand("wm dismiss-keyguard").close()
        val deadline = SystemClock.uptimeMillis() + 10_000
        fun texts() = DebugLog.read(context).map { "${it.kind} ${it.text}" }
        while (texts().none { it == "phone screen on" } && SystemClock.uptimeMillis() < deadline) Thread.sleep(250)
        val log = texts()
        val all = log.joinToString(" | ")
        assertTrue(all, log.any { it.startsWith("service minute mode on") })
        assertTrue(all, log.any { it.startsWith("sync minute, first:") && it.contains("wrote") })
        assertTrue(all, "phone screen off" in log && "phone screen on" in log)

        // "Clear" empties the log and remembers when, so Samsung Health's lines from before aren't shown again
        val beforeClear = Instant.now()
        DebugLog.clear(context)
        assertTrue(DebugLog.read(context).isEmpty())
        assertTrue(!DebugLog.clearedAt(context).isBefore(beforeClear.truncatedTo(ChronoUnit.MILLIS)))
    }

    private fun smallIcon(): Icon =
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .first { it.id == LiveSyncService.NOTIFICATION_ID }.notification.smallIcon

    /** A swipe on Android 14+ removes the notification and sends the service "dismissed"; pinned brings it right back. */
    @Test
    fun pinnedNotificationComesBackAfterASwipe() {
        useAppLanguage(context, "en")
        SettingsStore(context).save(
            AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false, livePinned = true)
        )
        openApp()
        waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(formatGlucose(115.0, GlucoseUnit.MMOL)) }
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()

        swipe()
        cloud.tick(60, 150.0)
        runBlocking { syncAndRecord(context) }
        waitForNotification(timeoutMs = 10_000) { it.contains(formatGlucose(150.0, GlucoseUnit.MMOL)) }
    }

    @Test
    fun unpinnedNotificationStaysHiddenAfterASwipe() {
        useAppLanguage(context, "en")
        SettingsStore(context).save(
            AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false, livePinned = false)
        )
        openApp()
        waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(formatGlucose(115.0, GlucoseUnit.MMOL)) }
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()

        swipe()
        cloud.tick(60, 150.0)
        runBlocking { syncAndRecord(context) }
        Thread.sleep(5000)
        val manager = context.getSystemService(NotificationManager::class.java)
        val texts = manager.activeNotifications.map { "${it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)}" }
        assertTrue(texts.toString(), texts.none { it.contains(formatGlucose(150.0, GlucoseUnit.MMOL)) })
    }

    /** Whatever brings a swiped-away notification back, from then on it follows the glucose: it stood still at the old value. */
    @Test
    fun aNotificationThatComesBackFollowsTheGlucoseAgain() {
        useAppLanguage(context, "en")
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false))
        openApp()
        waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(formatGlucose(115.0, GlucoseUnit.MMOL)) }

        swipe()
        context.startForegroundService(Intent(context, LiveSyncService::class.java))
        Thread.sleep(1000)
        cloud.tick(60, 150.0)
        runBlocking { syncAndRecord(context) }
        waitForNotification(timeoutMs = 10_000) { it.contains(formatGlucose(150.0, GlucoseUnit.MMOL)) }
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    /** The sensor ended an hour ago: its last value must not stand in the status bar as if it were the glucose now. */
    @Test
    fun anOldReadingLeavesTheStatusBar() {
        useAppLanguage(context, "en")
        useCloud(FakeCloud(start = Instant.now().minusSeconds(3600)))
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10, liveShowValue = true, liveKeepAwake = false))
        openApp()
        val old = resourcesIn(context, "en").getString(R.string.home_stale)
        val shown = waitForNotification { it.contains(LiveSyncService.CHANNEL_LIVE) && it.contains(old) }
        assertTrue(shown, shown.contains("Last value " + formatGlucose(115.0, GlucoseUnit.MMOL)))
        assertEquals("Tenshi-chan instead of the number", Icon.TYPE_RESOURCE, smallIcon().type)
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    /** Signed out, minute mode ends and leaves a message. "Stop" on it takes the message away too, not only the mode. */
    @Test
    fun stopTakesAwayAMessageLeftBehind() {
        useAppLanguage(context, "en")
        Libre.signOut(context)
        openApp()
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveMinutes = 10))
        LiveSyncService.start(context)
        waitForNotification { it.contains(resourcesIn(context, "en").getString(R.string.notif_sign_in)) }
        waitFor("the service to end") { if (!LiveSyncService.running) true else null }

        context.startService(Intent(context, LiveSyncService::class.java).setAction(LiveSyncService.ACTION_STOP))   // the button
        val manager = context.getSystemService(NotificationManager::class.java)
        waitFor("the message to go") { if (manager.activeNotifications.none { it.id == LiveSyncService.NOTIFICATION_ID }) true else null }
        assertFalse(SettingsStore(context).load().liveEnabled)
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    /** Android may end minute mode, and nothing else syncs while it is on: a job of its own looks after it. */
    @Test
    fun aJobWatchesMinuteModeWhileItIsOn() {
        fun watched() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(MinuteWatchWorker.WORK_NAME).get().any { !it.state.isFinished }
        scheduleSync(context, AppSettings(backgroundMinutes = 0, liveEnabled = true))
        waitFor("the job") { if (watched()) true else null }
        scheduleSync(context, AppSettings(backgroundMinutes = 0, liveEnabled = false))
        waitFor("the job to go with minute mode") { if (!watched()) true else null }
    }

    /** What the system sends to the service when the user swipes the notification away. */
    private fun swipe() {
        context.startService(Intent(context, LiveSyncService::class.java).setAction(LiveSyncService.ACTION_DISMISSED))
        Thread.sleep(1000)
    }

    /** Without the cloud the failure reads as a sentence; the exception's own words go only to the event log. */
    @Test
    fun aFailureReadsAsASentence() = runBlocking {
        cloud.unreachable = true
        runCatching { syncAndRecord(context, "test") }
        val error = SyncStore(context).snapshot().error!!
        assertTrue(error.code.name, error.isConnection)
        val text = error.text(context.resources)
        assertFalse(text, text.contains("resolve") || text.contains("Exception") || text.contains("("))
        assertTrue(DebugLog.read(context).last().text.contains("Unable to resolve host"))
    }

    /** Minute mode with the cloud out of reach: the notification says so in words, with the last value and its time. */
    @Test
    fun minuteModeTellsTheCloudIsOutOfReach() {
        runBlocking { syncOnce(context) }   // the last value is on the phone
        cloud.unreachable = true
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveShowValue = true, liveKeepAwake = false))
        openApp()
        val res = context.resources
        val shown = waitForNotification { it.contains(res.getString(R.string.notif_retry)) }
        assertTrue(shown, shown.contains(res.getString(R.string.notif_offline)) || shown.contains(res.getString(R.string.notif_no_internet)))
        assertTrue(shown, shown.contains(formatGlucose(115.0, GlucoseUnit.MMOL, res.configuration.locales[0])))
        assertFalse(shown, shown.contains("resolve"))
    }

    /** With the glucose coming from an app on the phone, the cloud out of reach replaces nothing on screen. */
    @Test
    fun aLocalReadingKeepsTheGlucoseWhileTheCloudIsOutOfReach() {
        cloud.unreachable = true
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveShowValue = true, liveKeepAwake = false))
        openApp()
        val res = context.resources
        waitForNotification { it.contains(res.getString(R.string.notif_retry)) }
        runBlocking { LocalReadings.receive(context, Reading(Instant.now().minusSeconds(20), 140.0, 4), "Juggluco") }
        val unit = res.getString(R.string.unit_mmol)
        val shown = waitForNotification { it.contains(unit) && it.contains(formatGlucose(140.0, GlucoseUnit.MMOL, res.configuration.locales[0])) }
        assertFalse(shown, shown.contains(res.getString(R.string.notif_retry)))
        // the next failed sync leaves no error on the screens while the local glucose is fresh
        runBlocking { runCatching { syncAndRecord(context, "test") } }
        assertEquals(null, SyncStore(context).snapshot().error)
        assertEquals("Juggluco", SyncStore(context).snapshot().localSource)
    }

    /**
     * LibreLinkUp gets a reading a minute or two after an app on the phone has it. Its answer, older, must not take the
     * phone's newer value off the screens and the notification: the glucose went back in time on every sync.
     */
    @Test
    fun aNewerReadingFromThePhoneStaysWhenLibreLinkUpAnswersWithAnOlderOne() {
        val res = context.resources
        val locale = res.configuration.locales[0]
        runBlocking { LocalReadings.receive(context, Reading(Instant.now().minusSeconds(20), 140.0, 4), "Juggluco") }
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = true, liveShowValue = true, liveKeepAwake = false))
        LiveSyncService.start(context)   // its first round asks LibreLinkUp at once: 115, 3.5 minutes old
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (SyncStore(context).snapshot().lastWritten == 0 && SystemClock.uptimeMillis() < deadline) Thread.sleep(250)
        assertTrue("LibreLinkUp wasn't asked", SyncStore(context).snapshot().lastWritten > 0)
        Thread.sleep(2_000)   // the round ends with the notification
        assertEquals(140.0, SyncStore(context).snapshot().recent.last().mgDl, 0.0)
        val shown = ours().notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        assertTrue(shown, shown.contains(formatGlucose(140.0, GlucoseUnit.MMOL, locale)))
    }

    /** Waits for the service notification and returns "channel | title | text". */
    private fun waitForNotification(timeoutMs: Long = 30_000, matches: (String) -> Boolean): String {
        val manager = context.getSystemService(NotificationManager::class.java)
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var last: String? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val texts = manager.activeNotifications.map {
                val extras = it.notification.extras
                "${it.notification.channelId} | ${extras.getCharSequence(Notification.EXTRA_TITLE)} | ${extras.getCharSequence(Notification.EXTRA_TEXT)}"
            }
            texts.firstOrNull(matches)?.let { return it }
            last = texts.lastOrNull() ?: last
            Thread.sleep(250)
        }
        throw AssertionError("no matching notification; the last one: $last")
    }

    private fun screenshotOfShade(language: String, name: String) {
        instrumentation.uiAutomation.executeShellCommand("cmd statusbar expand-notifications").close()
        Thread.sleep(2000)
        saveScreenshot(language, name)
        instrumentation.uiAutomation.executeShellCommand("cmd statusbar collapse").close()
        Thread.sleep(500)
    }

    private fun saveScreenshot(language: String, name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        val dir = File(context.filesDir, "shots/$language").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** A sync still running when the person signs out: what it brings belongs to nobody any more. */
    @Test
    fun aSyncEndingAfterTheSignOutWritesNothing() = runBlocking {
        cloud.whileAnswering = {
            Libre.signOut(context)
            SyncStore(context).clearDisplay()
        }
        val outcome = runCatching { syncAndRecord(context, "test") }
        assertEquals(Problem.Code.SIGNED_OUT, (outcome.exceptionOrNull() as? SyncBlocked)?.code)
        assertTrue(ownMinuteKeys(context, from, to).isEmpty())
        assertTrue(SyncStore(context).snapshot().recent.isEmpty())
    }

    /** A sign-in still running when the person signs out must not bring the password back. */
    @Test
    fun aSignInEndingAfterTheSignOutSavesNothing() {
        val client = Libre.client(context)!!
        Libre.signOut(context)
        client.login()
        assertNull(AccountStore(context).load())
        assertNull(Libre.client(context))
    }
}
