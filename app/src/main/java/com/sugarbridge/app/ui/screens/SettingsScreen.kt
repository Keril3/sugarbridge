package com.sugarbridge.app.ui.screens

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.sugarbridge.app.MainViewModel
import com.sugarbridge.app.R
import com.sugarbridge.app.glucose.GlucoseUnit
import com.sugarbridge.app.glucose.TARGET_MAX_MGDL
import com.sugarbridge.app.glucose.TARGET_MIN_MGDL
import com.sugarbridge.app.glucose.formatGlucose
import com.sugarbridge.app.glucose.isValidTarget
import com.sugarbridge.app.glucose.parseGlucose
import com.sugarbridge.app.glucose.text
import com.sugarbridge.app.settings.AppFont
import com.sugarbridge.app.settings.AppSettings
import com.sugarbridge.app.settings.LANGUAGES
import com.sugarbridge.app.settings.ThemeMode
import com.sugarbridge.app.settings.appLanguage
import com.sugarbridge.app.ui.AppActions
import com.sugarbridge.app.ui.clockFormat
import com.sugarbridge.app.ui.components.BottomSpace
import com.sugarbridge.app.ui.components.ButtonRow
import com.sugarbridge.app.ui.components.ChoiceRow
import com.sugarbridge.app.ui.components.DottedDivider
import com.sugarbridge.app.ui.components.GlassBar
import com.sugarbridge.app.ui.components.Hint
import com.sugarbridge.app.ui.components.OutlinedTitle
import com.sugarbridge.app.ui.components.PrimaryButton
import com.sugarbridge.app.ui.components.ScreenColumn
import com.sugarbridge.app.ui.components.SecondaryButton
import com.sugarbridge.app.ui.components.SwitchRow
import com.sugarbridge.app.ui.components.TabItem
import com.sugarbridge.app.ui.components.XpMeter
import com.sugarbridge.app.ui.components.XpWindow
import com.sugarbridge.app.ui.currentLocale
import com.sugarbridge.app.ui.minutesText
import com.sugarbridge.app.ui.rememberDateFormat
import com.sugarbridge.app.ui.theme.LocalXp
import com.sugarbridge.app.ui.theme.Tenshi
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/** The tabs of Settings: what keeps the glucose coming, how it is shown, how the app looks, the app itself. */
enum class SettingsTab(@param:StringRes val label: Int, @param:DrawableRes val icon: Int) {
    SYNC(R.string.settings_tab_sync, R.drawable.ic_settings_sync),
    GLUCOSE(R.string.settings_tab_glucose, R.drawable.ic_settings_glucose),
    LOOK(R.string.settings_tab_look, R.drawable.ic_settings_look),
    APP(R.string.settings_tab_app, R.drawable.ic_settings_app),
}

/**
 * Settings in four tabs, so nothing is far to scroll to. The title and the tabs stay in place, and each tab
 * starts at its top.
 */
@Composable
fun SettingsScreen(vm: MainViewModel, actions: AppActions) {
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 14.dp).padding(top = 2.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTitle(stringResource(R.string.settings_title).uppercase(currentLocale()), style = MaterialTheme.typography.headlineSmall)
            GlassBar(Modifier.fillMaxWidth().testTag("settings-tabs")) {
                SettingsTab.entries.forEach { tab ->
                    TabItem(stringResource(tab.label), tab.icon, selected = tab == vm.settingsTab, onClick = { vm.settingsTab = tab }, iconSize = 20.dp)
                }
            }
        }
        key(vm.settingsTab) {
            ScreenColumn(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                when (vm.settingsTab) {
                    SettingsTab.SYNC -> SyncTab(vm, actions)
                    SettingsTab.GLUCOSE -> GlucoseTab(vm)
                    SettingsTab.LOOK -> LookTab(vm, actions)
                    SettingsTab.APP -> AppTab(vm, actions)
                }
                BottomSpace()
            }
        }
    }
}

/** LibreLinkUp, Health Connect, the minute mode, background sync and glucose without the internet. */
@Composable
private fun SyncTab(vm: MainViewModel, actions: AppActions) {
    val ui = vm.ui
    val s = ui.settings
    XpWindow("LibreLinkUp") {
        Text(ui.email ?: "—", style = MaterialTheme.typography.bodyLarge)
        ButtonRow {
            PrimaryButton(stringResource(R.string.settings_check), onClick = vm::checkLibre, loading = ui.checking)
            SecondaryButton(stringResource(R.string.settings_sign_out), onClick = vm::signOut, danger = true)
        }
        // what LibreLinkUp answered stays here, in its own window, instead of a message that slips away
        ui.checkResult?.let { result ->
            Text(
                result.text.resolve(LocalResources.current),
                style = MaterialTheme.typography.bodyMedium,
                color = if (result.ok) Tenshi.InRange else MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("check-result"),
            )
        }
    }

    XpWindow(stringResource(R.string.settings_hc_title)) {
        Text(
            stringResource(
                when (ui.canWrite) {
                    true -> R.string.settings_hc_allowed
                    false -> R.string.settings_hc_denied
                    null -> R.string.settings_hc_checking
                }
            ),
            style = MaterialTheme.typography.bodyLarge,
            color = if (ui.canWrite == false) MaterialTheme.colorScheme.error else LocalXp.current.text,
        )
        // once writing is allowed there is nothing to ask for: Health Connect itself changes permissions
        if (ui.canWrite == false) {
            PrimaryButton(stringResource(R.string.settings_permissions), onClick = actions::requestHealthPermission, modifier = Modifier.fillMaxWidth())
        }
        ButtonRow {
            SecondaryButton(stringResource(R.string.settings_open_hc), onClick = actions::openHealthConnect)
            if (ui.samsungHealth) SecondaryButton(stringResource(R.string.settings_open_samsung), onClick = actions::openSamsungHealth)
        }
        if (ui.canWrite == true) Hint(stringResource(R.string.settings_hc_manage))
        Hint(stringResource(R.string.settings_hc_hint))
    }

    XpWindow(stringResource(R.string.settings_live_title)) {
        SwitchRow(
            stringResource(R.string.settings_live_switch),
            stringResource(R.string.settings_live_switch_hint),
            checked = s.liveEnabled,
            onChange = actions::setLive,
        )
        ChoiceRow(
            options = AppSettings.LIVE_CHOICES,
            selected = s.liveMinutes,
            label = { if (it == 1) stringResource(R.string.settings_live_every_minute) else stringResource(R.string.settings_live_every, it) },
            onSelect = { minutes -> vm.updateSettings { it.copy(liveMinutes = minutes) } },
            enabled = s.liveEnabled,
        )
        SwitchRow(
            stringResource(R.string.settings_live_value),
            stringResource(R.string.settings_live_value_hint),
            checked = s.liveShowValue,
            onChange = { on -> vm.updateSettings { it.copy(liveShowValue = on) } },
            enabled = s.liveEnabled,
        )
        SwitchRow(
            stringResource(R.string.settings_pinned),
            stringResource(R.string.settings_pinned_hint),
            checked = s.livePinned,
            onChange = { on -> vm.updateSettings { it.copy(livePinned = on) } },
            enabled = s.liveEnabled,
        )
        SwitchRow(
            stringResource(R.string.settings_keep_awake),
            stringResource(R.string.settings_keep_awake_hint),
            checked = s.liveKeepAwake,
            onChange = { on -> vm.updateSettings { it.copy(liveKeepAwake = on) } },
            enabled = s.liveEnabled,
        )
        SecondaryButton(stringResource(R.string.settings_hide_notification), onClick = actions::hideNotification, enabled = s.liveEnabled, modifier = Modifier.fillMaxWidth())
        if (!ui.batteryUnrestricted) {
            PrimaryButton(stringResource(R.string.settings_battery), onClick = actions::requestBatteryUnrestricted, modifier = Modifier.fillMaxWidth())
        }
        Hint(stringResource(R.string.settings_live_hint))
    }

    // the notice about background sync leads here
    val backgroundWindow = remember { BringIntoViewRequester() }
    LaunchedEffect(vm.focusBackground) {
        if (vm.focusBackground) {
            backgroundWindow.bringIntoView()
            vm.focusBackground = false
        }
    }
    XpWindow(stringResource(R.string.settings_background_title), Modifier.bringIntoViewRequester(backgroundWindow)) {
        // first the answer to "do I need this for the minute mode?"
        Text(stringResource(R.string.settings_background_intro), style = MaterialTheme.typography.bodyMedium)
        if (s.liveEnabled && s.backgroundMinutes == 0 && s.backgroundBeforeLive > 0) {
            Text(stringResource(R.string.settings_background_paused), style = MaterialTheme.typography.bodyMedium, color = LocalXp.current.accent)
        }
        ChoiceRow(
            options = AppSettings.BACKGROUND_CHOICES,
            selected = s.backgroundMinutes,
            label = { if (it == 0) stringResource(R.string.settings_off) else minutesText(it) },
            onSelect = { minutes -> vm.updateSettings { it.copy(backgroundMinutes = minutes) } },
        )
        Hint(stringResource(R.string.settings_background_hint))
        if (!ui.batteryUnrestricted) {
            Hint(stringResource(R.string.battery_text))
            PrimaryButton(stringResource(R.string.settings_battery), onClick = actions::requestBatteryUnrestricted, modifier = Modifier.fillMaxWidth())
        }
    }

    LocalCard(vm, actions)
}

/**
 * Glucose without the internet, from apps on the phone: LibreLink's notification, if it shows the glucose, and
 * Juggluco or xDrip+, which connect to the sensor themselves. Each says what last came from it.
 */
@Composable
private fun LocalCard(vm: MainViewModel, actions: AppActions) {
    val ui = vm.ui
    val s = ui.settings
    val sync = ui.sync
    XpWindow(stringResource(R.string.local_title), Modifier.testTag("local")) {
        Text(stringResource(R.string.local_intro), style = MaterialTheme.typography.bodyMedium)
        SwitchRow(
            stringResource(R.string.local_notification),
            stringResource(R.string.local_notification_hint),
            checked = s.localNotification,
            onChange = { on -> vm.setLocalNotification(on, actions::openNotificationAccess) },
        )
        if (s.localNotification && !ui.notificationAccess) {
            PrimaryButton(stringResource(R.string.local_notification_access), onClick = actions::openNotificationAccess, modifier = Modifier.fillMaxWidth())
            Hint(stringResource(R.string.local_notification_restricted))
            SecondaryButton(stringResource(R.string.dev_app_info), onClick = actions::openAppInfo, modifier = Modifier.fillMaxWidth())
        }
        SwitchRow(
            stringResource(R.string.local_broadcasts),
            stringResource(R.string.local_broadcasts_hint),
            checked = s.localBroadcasts,
            onChange = vm::setLocalBroadcasts,
        )
        if (s.localNotification || s.localBroadcasts) {
            val clock = clockFormat(LocalContext.current)
            val day = rememberDateFormat("dMMM")
            val last = sync.localReading
            Text(
                when {
                    last != null && sync.localSource != null -> {
                        val time = last.time.atZone(ZoneId.systemDefault())
                        val at = if (time.toLocalDate() == LocalDate.now()) time.format(clock) else time.format(day) + " " + time.format(clock)
                        stringResource(R.string.local_last, sync.localSource, last.copy(trend = 0).text(stringResource(s.unit.label), s.unit, currentLocale()), at)
                    }
                    else -> stringResource(R.string.local_nothing)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = LocalXp.current.accent,
                modifier = Modifier.testTag("local-last"),
            )
            if (s.localNotification && sync.localMissText != null && (sync.localAt == null || sync.localMissAt?.isAfter(sync.localAt) == true)) {
                Hint(stringResource(R.string.local_miss, sync.localMissText))
            }
        }
    }
}

/** The unit and target range, and the glucose in the status bar. */
@Composable
private fun GlucoseTab(vm: MainViewModel) {
    val ui = vm.ui
    val s = ui.settings
    XpWindow(stringResource(R.string.settings_display_title)) {
        ChoiceRow(
            options = GlucoseUnit.entries.toList(),
            selected = s.unit,
            label = { stringResource(it.label) },
            onSelect = { unit -> vm.updateSettings { it.copy(unit = unit) } },
        )
        TargetRange(s) { low, high -> vm.updateSettings { it.copy(lowMgDl = low, highMgDl = high) } }
    }

    StatusBarCard(s, ui.sync.recent.lastOrNull(), vm::updateSettings)
}

/** Theme, font, text and language. */
@Composable
private fun LookTab(vm: MainViewModel, actions: AppActions) {
    val s = vm.ui.settings
    ThemeCard(s.theme) { mode -> vm.updateSettings { it.copy(theme = mode) } }
    FontCard(s.font) { font -> vm.updateSettings { it.copy(font = font) } }
    XpWindow(stringResource(R.string.settings_text_title)) {
        Text(stringResource(R.string.settings_text_size), style = MaterialTheme.typography.bodyLarge)
        ChoiceRow(
            options = AppSettings.TEXT_SCALES,
            selected = AppSettings.TEXT_SCALES.minBy { abs(it - s.textScale) },
            label = {
                stringResource(
                    when (AppSettings.TEXT_SCALES.indexOf(it)) {
                        0 -> R.string.text_size_small
                        1 -> R.string.text_size_normal
                        2 -> R.string.text_size_large
                        else -> R.string.text_size_huge
                    }
                )
            },
            onSelect = { scale -> vm.updateSettings { it.copy(textScale = scale) } },
        )
        SwitchRow(
            stringResource(R.string.settings_low_vision),
            stringResource(R.string.settings_low_vision_hint),
            checked = s.lowVision,
            onChange = { on -> vm.updateSettings { it.copy(lowVision = on) } },
        )
    }

    LanguageCard(actions)
}

/** The version and updates, the developer tools, feedback. */
@Composable
private fun AppTab(vm: MainViewModel, actions: AppActions) {
    AboutCard(vm, actions)
    DeveloperCard(vm, actions)
    FeedbackCard(actions)
}

/** The look: the phone's light or dark, always light or dark, or the calm neutral one. */
@Composable
private fun ThemeCard(theme: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    XpWindow(stringResource(R.string.theme_card)) {
        ChoiceRow(
            options = ThemeMode.entries.toList(),
            selected = theme,
            label = {
                stringResource(
                    when (it) {
                        ThemeMode.SYSTEM -> R.string.theme_system
                        ThemeMode.LIGHT -> R.string.theme_light
                        ThemeMode.DARK -> R.string.theme_dark
                        ThemeMode.NEUTRAL -> R.string.theme_neutral
                    }
                )
            },
            onSelect = onSelect,
        )
        Hint(stringResource(R.string.theme_neutral_hint))
    }
}

/** The font: the phone's own, or one of those that come with the app and look alike in every language. */
@Composable
private fun FontCard(font: AppFont, onSelect: (AppFont) -> Unit) {
    XpWindow(stringResource(R.string.font_title), Modifier.testTag("font")) {
        ChoiceRow(
            options = AppFont.entries.toList(),
            selected = font,
            label = {
                stringResource(
                    when (it) {
                        AppFont.SYSTEM -> R.string.font_system
                        AppFont.PIXEL -> R.string.font_pixel
                        AppFont.SANS -> R.string.font_sans
                        AppFont.SERIF -> R.string.font_serif
                    }
                )
            },
            onSelect = onSelect,
        )
        Hint(stringResource(R.string.font_hint))
    }
}

/** The developer tools: their switch and, once on, the button that opens them. */
@Composable
private fun DeveloperCard(vm: MainViewModel, actions: AppActions) {
    var tools by remember { mutableStateOf(false) }
    XpWindow(stringResource(R.string.settings_developer), Modifier.testTag("developer-card")) {
        SwitchRow(
            stringResource(R.string.settings_developer_switch),
            stringResource(R.string.settings_developer_hint),
            checked = vm.ui.settings.developer,
            onChange = { on -> vm.updateSettings { it.copy(developer = on) } },
        )
        if (vm.ui.settings.developer) {
            SecondaryButton(stringResource(R.string.settings_developer_open), onClick = { tools = true }, modifier = Modifier.fillMaxWidth())
        }
    }
    if (tools) DeveloperDialog(vm, actions) { tools = false }
}

/** Every language in its own name; the first option follows the phone. The screen redraws in the new language in place. */
@Composable
private fun LanguageCard(actions: AppActions) {
    val context = LocalContext.current
    val current = remember(currentLocale()) { appLanguage(context)?.tag }
    XpWindow(stringResource(R.string.language_card)) {
        val system = stringResource(R.string.language_system)
        ChoiceRow(
            options = listOf<String?>(null) + LANGUAGES.map { it.tag },
            selected = current,
            label = { tag -> LANGUAGES.firstOrNull { it.tag == tag }?.name ?: system },
            onSelect = actions::setLanguage,
        )
    }
}

/** The version, the GitHub page and updates from GitHub Releases. */
@Composable
private fun AboutCard(vm: MainViewModel, actions: AppActions) {
    val context = LocalContext.current
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    val update = vm.updates.state
    XpWindow(stringResource(R.string.settings_about_title)) {
        Text(stringResource(R.string.settings_version, version), style = MaterialTheme.typography.bodyLarge)
        val release = update.available
        val progress = update.progress
        when {
            progress != null -> {
                XpMeter(progress, Modifier.fillMaxWidth())
                Hint(stringResource(R.string.update_downloading, (progress * 100).roundToInt()))
            }
            release != null -> {
                Text(stringResource(R.string.update_available, release.version), style = MaterialTheme.typography.bodyMedium, color = Tenshi.InRange)
                PrimaryButton(stringResource(R.string.update_install), onClick = actions::installUpdate, modifier = Modifier.fillMaxWidth())
                Hint(stringResource(R.string.update_play_protect))
            }
            update.checkedNothing -> Hint(stringResource(R.string.update_latest))
        }
        ButtonRow {
            SecondaryButton(
                if (update.checking) stringResource(R.string.update_checking) else stringResource(R.string.update_check),
                onClick = { vm.updates.check() },
                enabled = !update.checking && progress == null,
            )
            SecondaryButton("GitHub", onClick = actions::openGitHub, icon = R.drawable.ic_link_chain)
        }
        val s = vm.ui.settings
        SwitchRow(
            stringResource(R.string.settings_update_auto),
            stringResource(R.string.settings_update_auto_hint),
            checked = s.autoUpdateCheck,
            onChange = { on -> vm.updateSettings { it.copy(autoUpdateCheck = on) } },
            modifier = Modifier.testTag("update-auto"),
        )
        SwitchRow(
            stringResource(R.string.settings_update_prompt),
            stringResource(R.string.settings_update_prompt_hint),
            checked = s.updatePrompt,
            onChange = { on -> vm.updateSettings { it.copy(updatePrompt = on) } },
            enabled = s.autoUpdateCheck,   // nothing to offer without the check by itself
            modifier = Modifier.testTag("update-prompt"),
        )
        DottedDivider()
        Hint(stringResource(R.string.settings_about_hint))
        SecondaryButton(stringResource(R.string.privacy_title), onClick = { vm.privacyOpen = true }, modifier = Modifier.testTag("privacy-open"))
    }
}

/**
 * Target range: the saved bounds on their own line, then two fields to type new ones in the chosen unit.
 * "Save" is active only for a range that makes sense.
 */
@Composable
private fun TargetRange(s: AppSettings, onDone: (Double, Double) -> Unit) {
    val xp = LocalXp.current
    val locale = currentLocale()
    val unit = stringResource(s.unit.label)
    val focus = LocalFocusManager.current
    var lowText by remember(s.lowMgDl, s.unit, locale) { mutableStateOf(formatGlucose(s.lowMgDl, s.unit, locale)) }
    var highText by remember(s.highMgDl, s.unit, locale) { mutableStateOf(formatGlucose(s.highMgDl, s.unit, locale)) }
    val low = parseGlucose(lowText, s.unit)
    val high = parseGlucose(highText, s.unit)
    val valid = isValidTarget(low, high)
    val changed = lowText != formatGlucose(s.lowMgDl, s.unit, locale) || highText != formatGlucose(s.highMgDl, s.unit, locale)
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = LocalXp.current.buttonBorder,
        unfocusedBorderColor = xp.dots,
        focusedLabelColor = xp.accent,
        cursorColor = xp.accent,
        focusedTextColor = xp.text,
        unfocusedTextColor = xp.text,
    )
    val keyboard = KeyboardOptions(
        keyboardType = if (s.unit == GlucoseUnit.MMOL) KeyboardType.Decimal else KeyboardType.Number,
        imeAction = ImeAction.Done,
    )
    fun save() {
        if (valid && low != null && high != null) {
            onDone(low, high)
            focus.clearFocus()
        }
    }

    Text(
        stringResource(R.string.settings_target_range, formatGlucose(s.lowMgDl, s.unit, locale), formatGlucose(s.highMgDl, s.unit, locale), unit),
        style = MaterialTheme.typography.bodyLarge,
    )
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = lowText,
            onValueChange = { lowText = it.take(5) },
            label = { Text(stringResource(R.string.target_from)) },
            singleLine = true,
            colors = fieldColors,
            shape = MaterialTheme.shapes.small,
            keyboardOptions = keyboard,
            keyboardActions = KeyboardActions(onDone = { save() }),
            isError = low == null,
            modifier = Modifier.weight(1f),
        )
        Text("–", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = highText,
            onValueChange = { highText = it.take(5) },
            label = { Text(stringResource(R.string.target_to)) },
            singleLine = true,
            colors = fieldColors,
            shape = MaterialTheme.shapes.small,
            keyboardOptions = keyboard,
            keyboardActions = KeyboardActions(onDone = { save() }),
            isError = high == null,
            modifier = Modifier.weight(1f),
        )
        Text(unit, style = MaterialTheme.typography.labelMedium, color = xp.textMuted)
    }
    if (!valid) {
        Text(
            stringResource(
                R.string.target_invalid,
                formatGlucose(TARGET_MIN_MGDL, s.unit, locale),
                formatGlucose(TARGET_MAX_MGDL, s.unit, locale),
                unit,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    PrimaryButton(stringResource(R.string.target_save), onClick = ::save, enabled = valid && changed, modifier = Modifier.fillMaxWidth())
    Hint(stringResource(R.string.settings_target_hint))
}
