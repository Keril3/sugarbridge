package com.sugarbridge.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.core.net.toUri
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import com.sugarbridge.app.health.HealthConnectState
import com.sugarbridge.app.health.SAMSUNG_HEALTH_PACKAGE
import com.sugarbridge.app.health.WRITE_GLUCOSE
import com.sugarbridge.app.health.healthConnectSettingsIntent
import com.sugarbridge.app.health.healthConnectState
import com.sugarbridge.app.health.healthConnectStoreIntent
import com.sugarbridge.app.libre.Libre
import com.sugarbridge.app.libreview.LibreViewActivity
import com.sugarbridge.app.local.LibreNotificationListener
import com.sugarbridge.app.settings.minuteModeOff
import com.sugarbridge.app.settings.minuteModeOn
import com.sugarbridge.app.settings.setAppLanguage
import com.sugarbridge.app.sync.LiveSyncService
import com.sugarbridge.app.sync.createNotificationChannels
import com.sugarbridge.app.sync.scheduleSync
import com.sugarbridge.app.ui.AppActions
import com.sugarbridge.app.ui.SugarApp
import com.sugarbridge.app.ui.theme.LocalNight
import com.sugarbridge.app.ui.theme.SugarTheme
import com.sugarbridge.app.update.GITHUB_PAGE
import com.sugarbridge.app.update.UpdateOffer
import com.sugarbridge.app.update.Updater
import com.sugarbridge.app.update.scheduleUpdateChecks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity(), AppActions {

    private val vm: MainViewModel by viewModels()

    private var permissionAskedAt = 0L

    private val healthPermission =
        registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
            vm.refreshStatus()
            when {
                WRITE_GLUCOSE in granted -> Unit
                // an answer this quick means no dialog was shown: after two refusals Health Connect stops asking,
                // and the permission can only be given in its own settings
                SystemClock.elapsedRealtime() - permissionAskedAt < SILENT_REFUSAL_MS -> {
                    Toast.makeText(this, R.string.msg_hc_no_dialog, Toast.LENGTH_LONG).show()
                    openHealthConnect()
                }
                else -> vm.messages.say(R.string.msg_hc_denied)
            }
        }

    // minute mode is turned on either way: without the permission its notification just isn't visible in the shade
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            vm.updateSettings { it.minuteModeOn() }
        }

    private val libreView =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            result.data?.getStringExtra(LibreViewActivity.EXTRA_PATH)?.let(vm.history::importFile)
        }

    private val csvPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm.history::importUri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycleScope.launch(Dispatchers.IO) {   // safe to call on every start; not on the thread that draws the first screen
            Libre.client(this@MainActivity)       // that screen waits for the account, which takes the Keystore a while: a head start
            createNotificationChannels(this@MainActivity)
            scheduleSync(this@MainActivity)
            scheduleUpdateChecks(this@MainActivity)
        }
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            SugarTheme(vm.ui.settings) {
                // status bar icons follow the chosen theme, not only the phone's
                val night = LocalNight.current
                LaunchedEffect(night) {
                    val bars = if (night) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                }
                SugarApp(vm, this)
            }
        }
    }

    /**
     * The app language changed. The screen stays (see configChanges in the manifest) and Compose redraws
     * every text in the new language; only the notification channels need their new names.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        createNotificationChannels(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        vm.refreshStatus()
    }

    /**
     * What SugarBridge itself asks through its door no other app can open ([internalIntent]): the package installer
     * answering, a tap on the notification about a new version. Any other app may start this screen, so nothing of
     * this is taken from a plain start: the installer's answer holds an Intent to launch, and another app would get
     * to launch anything in SugarBridge's name with it.
     *
     * Open to all: Health Connect's link, and a CSV opened with SugarBridge from a browser, a file manager or "Share".
     */
    private fun handleIntent(intent: Intent?) {
        if (intent?.component?.className == INTERNAL_ENTRY) {
            when (intent.action) {
                Updater.ACTION_INSTALL_STATUS -> onInstallStatus(intent)
                UpdateOffer.ACTION_OFFER -> vm.updates.showOffer()
                UpdateOffer.ACTION_INSTALL -> {   // "Download and install" in the notification
                    vm.updates.showOffer()
                    vm.updates.closeOffer()
                    installUpdate()
                }
            }
            return
        }
        when (intent?.action) {
            // Health Connect's "privacy policy" link, on the permission screen and in the permission settings
            ACTION_PERMISSIONS_RATIONALE, Intent.ACTION_VIEW_PERMISSION_USAGE -> {
                vm.privacyOpen = true
                return
            }
        }
        val uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri != null) vm.history.importUri(uri)
    }

    override fun requestHealthPermission() {
        if (healthConnectState(this) != HealthConnectState.AVAILABLE) return
        permissionAskedAt = SystemClock.elapsedRealtime()
        healthPermission.launch(setOf(WRITE_GLUCOSE))
    }

    override fun installHealthConnect() = open(healthConnectStoreIntent(this))

    override fun openHealthConnect() = open(healthConnectSettingsIntent())

    override fun setLive(enabled: Boolean) {
        val needsPermission = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        when {
            !enabled -> vm.updateSettings { it.minuteModeOff() }
            needsPermission && vm.ui.settings.liveShowValue -> notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else -> vm.updateSettings { it.minuteModeOn() }
        }
    }

    /** null follows the phone. The screen redraws in the new language in place (see onConfigurationChanged). */
    override fun setLanguage(tag: String?) {
        vm.languageChosen()
        setAppLanguage(this, tag)
    }

    override fun openGitHub() = open(Intent(Intent.ACTION_VIEW, GITHUB_PAGE.toUri()))

    /** Installing needs the "install unknown apps" permission once; Android's settings screen grants it. */
    override fun installUpdate() {
        if (Updater.canInstall(this)) {
            vm.updates.install()
        } else {
            vm.messages.say(R.string.update_allow_unknown)
            open(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri()))
        }
    }

    /** First Android asks for the person's confirmation, then reports how the install went. */
    private fun onInstallStatus(intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)?.let(::open)
            PackageInstaller.STATUS_SUCCESS -> Unit   // Android restarts the app in its new version
            PackageInstaller.STATUS_FAILURE_ABORTED -> Unit   // the person said no
            else -> vm.updates.refused(
                conflict = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, 0) == PackageInstaller.STATUS_FAILURE_CONFLICT,
                detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty(),
            )
        }
    }

    override fun openLibreView() = libreView.launch(Intent(this, LibreViewActivity::class.java))

    override fun pickCsv() =
        csvPicker.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream"))

    /** The notification channel settings: the notification can be turned off there, minute mode keeps working. */
    override fun hideNotification() {
        val channel = if (vm.ui.settings.liveShowValue) LiveSyncService.CHANNEL_LIVE else LiveSyncService.CHANNEL_QUIET
        open(
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, channel)
        )
    }

    @SuppressLint("BatteryLife")   // the app is not for Google Play, and sleep gets in the way of minute mode
    override fun requestBatteryUnrestricted() =
        open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri()))

    /** A website, a profile or an email address from the "Feedback" window. */
    override fun openLink(url: String) {
        open(if (url.startsWith("mailto:")) Intent(Intent.ACTION_SENDTO, url.toUri()) else Intent(Intent.ACTION_VIEW, url.toUri()))
    }

    /** Usage access lets the developer tools show when Samsung Health was opened or worked in the background. */
    override fun openUsageAccess() {
        val ours = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, "package:$packageName".toUri())
        open(if (ours.resolveActivity(packageManager) != null) ours else Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
    }

    /** Android's switch for SugarBridge's notification access, or the list of all apps if there is no such page. */
    override fun openNotificationAccess() {
        val ours = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, LibreNotificationListener.component(this).flattenToString())
        open(if (ours.resolveActivity(packageManager) != null) ours else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    /** SugarBridge's page in Android's settings: there "⋮ → Allow restricted settings" unlocks the access switches. */
    override fun openAppInfo() = open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))

    override fun openSamsungHealth() {
        packageManager.getLaunchIntentForPackage(SAMSUNG_HEALTH_PACKAGE)?.let(::open)
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            vm.messages.say(R.string.msg_no_app)
        } catch (e: SecurityException) {
            vm.messages.say(R.string.msg_not_allowed)
        }
    }

    companion object {
        /** Faster than anyone can read and answer the Health Connect dialog. */
        private const val SILENT_REFUSAL_MS = 1_000L

        /** Health Connect's link to an app's privacy policy (see the manifest). */
        private const val ACTION_PERMISSIONS_RATIONALE = "androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE"

        /** The manifest's alias of this screen that isn't exported. */
        private const val INTERNAL_ENTRY = "com.sugarbridge.app.InternalEntry"

        /** Opens this screen through the door only SugarBridge can open, see [handleIntent]. */
        fun internalIntent(context: Context, action: String): Intent =
            Intent().setClassName(context, INTERNAL_ENTRY).setAction(action).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
