package com.sugarbridge.app

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sugarbridge.app.debug.DebugLog
import com.sugarbridge.app.glucose.GlucoseBins
import com.sugarbridge.app.glucose.GmiCache
import com.sugarbridge.app.glucose.GmiResult
import com.sugarbridge.app.glucose.text
import com.sugarbridge.app.health.HealthConnectState
import com.sugarbridge.app.health.SAMSUNG_HEALTH_PACKAGE
import com.sugarbridge.app.health.forEachOwnGlucose
import com.sugarbridge.app.health.hasGlucosePermission
import com.sugarbridge.app.health.healthConnectState
import com.sugarbridge.app.health.isInstalled
import com.sugarbridge.app.libre.Libre
import com.sugarbridge.app.libre.LoginFailed
import com.sugarbridge.app.libreview.HistoryModel
import com.sugarbridge.app.libreview.LibreViewActivity
import com.sugarbridge.app.local.LibreNotificationListener
import com.sugarbridge.app.local.LocalReadings
import com.sugarbridge.app.settings.AppSettings
import com.sugarbridge.app.settings.SettingsStore
import com.sugarbridge.app.settings.sameInMinuteMode
import com.sugarbridge.app.sync.LiveSyncService
import com.sugarbridge.app.sync.Problem
import com.sugarbridge.app.sync.SyncBlocked
import com.sugarbridge.app.sync.SyncSnapshot
import com.sugarbridge.app.sync.SyncStore
import com.sugarbridge.app.sync.scheduleSync
import com.sugarbridge.app.sync.syncAndRecord
import com.sugarbridge.app.ui.Messages
import com.sugarbridge.app.ui.UiText
import com.sugarbridge.app.ui.clockFormat
import com.sugarbridge.app.ui.screens.SettingsTab
import com.sugarbridge.app.update.UpdateModel
import com.sugarbridge.app.update.scheduleUpdateChecks
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Tab { NOW, HISTORY, SETTINGS }

/** Everything the home and settings screens need. */
data class UiState(
    val signedIn: Boolean = false,
    val email: String? = null,
    val languageChosen: Boolean = true,
    val healthConnect: HealthConnectState = HealthConnectState.AVAILABLE,
    val canWrite: Boolean? = null,            // null = not checked yet
    val samsungHealth: Boolean = true,
    val batteryUnrestricted: Boolean = true,
    val notificationAccess: Boolean = false,  // for the glucose from LibreLink's notification
    val settings: AppSettings = AppSettings(),
    val sync: SyncSnapshot = SyncSnapshot(),
    val syncing: Boolean = false,
    val signingIn: Boolean = false,
    val checking: Boolean = false,
    val checkResult: CheckResult? = null,
    val gmi14: GmiResult? = null,   // estimated HbA1c for 14 and 90 days from our own records in Health Connect
    val gmi90: GmiResult? = null,
)

/** The result of "Check connection", shown under the button: what LibreLinkUp answered, or why it didn't. */
class CheckResult(val ok: Boolean, val text: UiText)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val context: Context get() = getApplication()
    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val settingsStore = SettingsStore(app)

    var ui by mutableStateOf(UiState())
        private set
    var focusBackground by mutableStateOf(false)   // Settings scroll to the background sync window once
    var settingsTab by mutableStateOf(SettingsTab.SYNC)
    var privacyOpen by mutableStateOf(false)   // the privacy window: from Health Connect's link or About
    var tab by mutableStateOf(Tab.NOW)

    private var gmiJob: Job? = null
    private val gmiCache = GmiCache(app)

    val messages = Messages(app)
    val updates = UpdateModel(app, viewModelScope, messages, settings = { ui.settings })

    // the service and the background job write to the preferences: the screen updates by itself. One save changes
    // several keys and Android reports each of them, so they are taken together: one reading and one redraw a sync
    private var refreshQueued = false
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (!refreshQueued) {
            refreshQueued = true
            viewModelScope.launch(Dispatchers.Main) {   // not Main.immediate: after the other keys of this save
                refreshQueued = false
                refreshLocal()
                history.showAdded()
            }
        }
    }
    private val syncPrefs = app.getSharedPreferences(SyncStore.NAME, Context.MODE_PRIVATE)
    private val settingsPrefs = app.getSharedPreferences(SettingsStore.NAME, Context.MODE_PRIVATE)

    init {
        syncPrefs.registerOnSharedPreferenceChangeListener(listener)
        settingsPrefs.registerOnSharedPreferenceChangeListener(listener)
        refreshAccount()
        refreshLocal()
        gmiCache.load()?.let { ui = ui.copy(gmi14 = it.days14, gmi90 = it.days90) }   // at once, not after reading the records
    }

    /** After the settings above are read: the kept history comes back right away, and is counted with their target range. */
    val history = HistoryModel(
        app, viewModelScope, messages,
        settings = { ui.settings },
        changeSettings = ::updateSettings,
        openTab = { tab = Tab.HISTORY },
        recordsChanged = { refreshGmi(force = true) },   // past days change the estimated HbA1c
    )

    override fun onCleared() {
        syncPrefs.unregisterOnSharedPreferenceChangeListener(listener)
        settingsPrefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun refreshAccount() {
        ui = ui.copy(signedIn = Libre.client(context) != null, email = Libre.email(context))
    }

    private fun refreshLocal() {
        ui = ui.copy(
            settings = settingsStore.load(),
            languageChosen = settingsStore.languageChosen,
            sync = SyncStore(context).snapshot(),
        )
    }

    /** The language screen was answered (or skipped): it won't be shown again. */
    fun languageChosen() {
        settingsStore.languageChosen = true
    }

    /** On every return to the screen: Health Connect, the permission, Samsung Health, the battery. */
    fun refreshStatus() {
        refreshAccount()
        refreshLocal()
        viewModelScope.launch {
            // questions to Android's services, on every return to the screen: not on the thread that draws it
            val status = withContext(Dispatchers.IO) {
                val hc = healthConnectState(context)
                UiState(
                    healthConnect = hc,
                    canWrite = hc == HealthConnectState.AVAILABLE && runCatching { hasGlucosePermission(context) }.getOrDefault(false),
                    samsungHealth = isInstalled(context, SAMSUNG_HEALTH_PACKAGE),
                    batteryUnrestricted = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
                    notificationAccess = LibreNotificationListener.hasAccess(context),
                )
            }
            ui = ui.copy(
                healthConnect = status.healthConnect,
                canWrite = status.canWrite,
                samsungHealth = status.samsungHealth,
                batteryUnrestricted = status.batteryUnrestricted,
                notificationAccess = status.notificationAccess,
            )
            if (ui.settings.liveEnabled && ui.signedIn && status.canWrite == true) LiveSyncService.start(context)
            autoSync()
            if (status.healthConnect == HealthConnectState.AVAILABLE) refreshGmi()
        }
        updates.refresh()
    }

    /**
     * Estimated HbA1c (GMI) for 14 and 90 days from all SugarBridge readings in Health Connect, in one pass
     * over 90 days of records. Kept between starts and counted again only when old enough, see [GmiCache].
     */
    private fun refreshGmi(force: Boolean = false) {
        if (gmiJob?.isActive == true) {
            if (!force) return
            gmiJob?.cancel()   // it counts by the target range or the records from before
        }
        if (!force && gmiCache.load()?.isFresh(Instant.now(), ui.settings.lowMgDl, ui.settings.highMgDl) == true) return
        gmiJob = viewModelScope.launch {
            val now = Instant.now()
            val s = ui.settings
            val days14 = GlucoseBins(now.minus(Duration.ofDays(14)), now, s.lowMgDl, s.highMgDl)
            val days90 = GlucoseBins(now.minus(Duration.ofDays(90)), now, s.lowMgDl, s.highMgDl)
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    forEachOwnGlucose(context, now.minus(Duration.ofDays(90)), now) { time, mgDl ->
                        days14.add(time, mgDl)
                        days90.add(time, mgDl)
                    }
                }.isSuccess
            }
            if (ok) {
                val (gmi14, gmi90) = withContext(Dispatchers.Default) { days14.result() to days90.result() }
                ui = ui.copy(gmi14 = gmi14, gmi90 = gmi90)
                gmiCache.save(gmi14, gmi90, now, s.lowMgDl, s.highMgDl)
            }
        }
    }

    /** The app was opened and the last sync is older than two minutes: refresh by ourselves. */
    private fun autoSync() {
        val s = ui
        val stale = s.sync.lastOkAt?.let { Duration.between(it, Instant.now()) > Duration.ofMinutes(2) } ?: true
        if (s.signedIn && s.canWrite == true && stale) syncNow(quiet = true)
    }

    fun syncNow(quiet: Boolean = false) {
        if (ui.syncing) return
        ui = ui.copy(syncing = true)
        viewModelScope.launch {
            try {
                val result = syncAndRecord(context, if (quiet) "app opened" else "button")
                if (result.written > 0 && ui.gmi90 == null) refreshGmi(force = true)   // the very first readings
                if (!quiet) {
                    if (result.written == 0) messages.say(R.string.msg_nothing_new) else messages.say(R.string.msg_written, result.written)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LoginFailed) {
                Libre.signOut(context)
                refreshAccount()
                messages.say(R.string.msg_sign_in_again)
            } catch (e: Exception) {
                if (!quiet) messages.sayError(R.string.msg_error, e)
            } finally {
                ui = ui.copy(syncing = false)
                refreshLocal()
            }
        }
    }

    fun signIn(email: String, password: String) {
        if (ui.signingIn) return
        ui = ui.copy(signingIn = true)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { Libre.signIn(context, email.trim(), password) }
                SyncStore(context).clearDisplay()   // perhaps another person's: nothing of the account before is mixed in
                languageChosen()
                messages.say(R.string.msg_signed_in)
                refreshStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.sayError(R.string.msg_sign_in_failed, e)
            } finally {
                ui = ui.copy(signingIn = false)
                refreshAccount()
            }
        }
    }

    fun signOut() {
        LiveSyncService.stop(context)   // the mode stays on in the settings and comes back after signing in
        Libre.signOut(context)
        LibreViewActivity.forgetSession(context)
        SyncStore(context).clearDisplay()
        ui = ui.copy(checkResult = null)
        refreshAccount()
        refreshLocal()
    }

    /** "Check connection": a request to LibreLinkUp without writing to Health Connect. */
    fun checkLibre() {
        if (ui.checking) return
        ui = ui.copy(checking = true)
        viewModelScope.launch {
            try {
                val client = Libre.client(context) ?: throw SyncBlocked(Problem.Code.SIGNED_OUT)
                val readings = withContext(Dispatchers.IO) { client.readings() }
                val last = readings.lastOrNull()
                val unit = ui.settings.unit
                val region = client.region
                val text = UiText { res ->
                    val locale = res.configuration.locales[0]
                    val value = last?.text(res.getString(unit.label), unit, locale) ?: "—"
                    val time = last?.time?.atZone(zone)?.format(clockFormat(context, locale)) ?: "—"
                    res.getString(R.string.msg_check_ok, readings.size, value, time, region)
                }
                ui = ui.copy(checkResult = CheckResult(true, text))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val problem = Problem.of(e, context)
                DebugLog.add(context, "error", "check: ${problem.code} ${problem.detail.orEmpty()}".trim())
                ui = ui.copy(checkResult = CheckResult(false, UiText { res -> res.getString(R.string.msg_error, problem.text(res)) }))
            } finally {
                ui = ui.copy(checking = false)
            }
        }
    }

    fun updateSettings(change: (AppSettings) -> AppSettings) {
        val before = settingsStore.load()
        val after = settingsStore.update(change)
        ui = ui.copy(settings = after)
        if (after.backgroundMinutes != before.backgroundMinutes || after.liveEnabled != before.liveEnabled) scheduleSync(context, after)
        if (after.autoUpdateCheck != before.autoUpdateCheck || after.updatePrompt != before.updatePrompt) {
            scheduleUpdateChecks(context, after)
            if (after.autoUpdateCheck && !before.autoUpdateCheck) updates.check(force = false)
        }
        when {
            after.liveEnabled && !before.liveEnabled -> if (ui.signedIn) LiveSyncService.start(context)
            !after.liveEnabled && before.liveEnabled -> LiveSyncService.stop(context)
            after.liveEnabled && !after.sameInMinuteMode(before) -> LiveSyncService.reload(context)
        }
        if (after.lowMgDl != before.lowMgDl || after.highMgDl != before.highMgDl) {
            history.recount()
            if (ui.gmi90 != null) refreshGmi(force = true)   // its time in range follows the new target range
        }
    }

    /** The link in the notice: Settings, scrolled to background sync; the notice is done. */
    fun openBackgroundSettings() {
        tab = Tab.SETTINGS
        settingsTab = SettingsTab.SYNC
        focusBackground = true
        updateSettings { it.copy(backgroundNotice = false) }
    }

    fun dismissBackgroundNotice() = updateSettings { it.copy(backgroundNotice = false) }

    /** "All-time history" on the home screen: the History tab, with the loaded history open if there is one. */
    fun openHistory() {
        tab = Tab.HISTORY
        history.open = history.shown.loaded
    }

    /** "From LibreLink's notification"; turned on without the access, Android's switch for it opens. */
    fun setLocalNotification(on: Boolean, openAccess: () -> Unit) {
        updateSettings { it.copy(localNotification = on) }
        if (on && !LibreNotificationListener.hasAccess(context)) openAccess()
    }

    /** "From Juggluco or xDrip+": the receiver for their broadcasts is on only with it. */
    fun setLocalBroadcasts(on: Boolean) {
        updateSettings { it.copy(localBroadcasts = on) }
        LocalReadings.setBroadcasts(context, on)
    }
}
