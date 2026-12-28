package com.sugarbridge.app.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sugarbridge.app.MainActivity
import com.sugarbridge.app.MainViewModel
import com.sugarbridge.app.R
import com.sugarbridge.app.debug.DebugLog
import com.sugarbridge.app.glucose.GlucoseUnit
import com.sugarbridge.app.glucose.MGDL_PER_MMOL
import com.sugarbridge.app.glucose.Reading
import com.sugarbridge.app.glucose.formatGlucose
import com.sugarbridge.app.health.HealthConnectState
import com.sugarbridge.app.health.WRITE_GLUCOSE
import com.sugarbridge.app.health.deleteOwnGlucose
import com.sugarbridge.app.health.healthConnectState
import com.sugarbridge.app.health.insertReadings
import com.sugarbridge.app.libre.Account
import com.sugarbridge.app.libre.AccountStore
import com.sugarbridge.app.libre.HttpResponse
import com.sugarbridge.app.libre.HttpTransport
import com.sugarbridge.app.libre.Libre
import com.sugarbridge.app.libre.Session
import com.sugarbridge.app.libre.sha256
import com.sugarbridge.app.libreview.HistoryStore
import com.sugarbridge.app.resourcesIn
import com.sugarbridge.app.settings.AppFont
import com.sugarbridge.app.settings.AppSettings
import com.sugarbridge.app.settings.LANGUAGES
import com.sugarbridge.app.settings.SettingsStore
import com.sugarbridge.app.settings.ThemeMode
import com.sugarbridge.app.sync.SyncStore
import com.sugarbridge.app.update.APK_NAME
import com.sugarbridge.app.update.GITHUB_PAGE
import com.sugarbridge.app.update.GITHUB_REPO
import com.sugarbridge.app.update.UpdateOffer
import com.sugarbridge.app.update.Updater
import com.sugarbridge.app.useAppLanguage
import com.sugarbridge.app.withUpdateOffers
import com.sugarbridge.app.withoutUpdateOffers
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlinx.coroutines.runBlocking

/**
 * Walks through the screens with demo data in English and in Russian (and the other languages when asked, see
 * [otherLanguages]) and saves screenshots to the app's files/shots/<language>, with cut.txt listing the texts that
 * didn't fit. Get one with: adb exec-out run-as com.sugarbridge.app cat files/shots/en/home.png > home.png
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotTest {

    @get:Rule
    // v1 on purpose: the v2 rule holds coroutines back until the test clock moves; these tests check what shows at once
    @Suppress("DEPRECATION")
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)
    private val firstDay = today.minusDays(20)

    /** A plausible day: flat at night, rises after meals. */
    private fun mgDlAt(t: Instant): Double {
        val local = t.atZone(zone)
        val h = local.hour + local.minute / 60.0
        val meals = listOf(8.0, 13.5, 19.5).sumOf { m -> 75 * exp(-((h - m - 1.2) * (h - m - 1.2)) / 1.1) }
        return 98 + 10 * sin(h / 2.5 + local.dayOfYear) + meals
    }

    private fun day(date: LocalDate): List<Reading> =
        (0 until 96).map { i -> date.atStartOfDay(zone).plusMinutes(15L * i).toInstant() }
            .filter { it.isBefore(Instant.now()) }
            .map { Reading(it, Math.round(mgDlAt(it) * 10) / 10.0, 0) }

    private fun demoCsv(): String {
        val format = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm")
        val rows = generateSequence(firstDay) { it.plusDays(1) }.takeWhile { !it.isAfter(today) }
            .flatMap { day(it) }
            .map { r ->
                val time = r.time.atZone(zone).format(format)
                "FreeStyle LibreLink,ABCD-1234,$time,0,${String.format(Locale.US, "%.1f", r.mmol)},,,,,,,,,,,,,,"
            }
        return (sequenceOf(
            "Glucose Data,Generated on,${today.format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))} 12:00 UTC,Generated by,Tenshi",
            "Device,Serial Number,Device Timestamp,Record Type,Historic Glucose mmol/L,Scan Glucose mmol/L," +
                "Non-numeric Rapid-Acting Insulin,Rapid-Acting Insulin (units),Non-numeric Food,Carbohydrates (grams)," +
                "Carbohydrates (servings),Non-numeric Long-Acting Insulin,Long-Acting Insulin (units),Notes," +
                "Strip Glucose mmol/L,Ketone mmol/L,Meal Insulin (units),Correction Insulin (units),User Change Insulin (units)",
        ) + rows).joinToString("\n")
    }

    @Before
    fun seed() {
        withoutUpdateOffers(context)   // and no version found by an earlier check: its banner would be on the screens
        // background sync is off: with the demo account LibreLinkUp would answer "wrong password"
        // no check for updates by itself: a newer version on GitHub would cover the screens with its offer
        SettingsStore(context).save(AppSettings(backgroundMinutes = 0, liveEnabled = false, autoUpdateCheck = false))
        HistoryStore.clear(context)   // a history kept from another run would replace the empty History tab
        SettingsStore(context).languageChosen = true
        AccountStore(context).save(Account("tenshi@example.com", "demo", Session("ru", "demo-token", sha256("demo"))))
        val now = Instant.now()
        val recent = (48 downTo 1).map { now.minusSeconds(it * 900L) }.map { Reading(it, Math.round(mgDlAt(it) * 10) / 10.0, 0) } +
            Reading(now.minusSeconds(40), mgDlAt(now), 4)
        SyncStore(context).saveSuccess(recent, 3)   // "the last sync was just now": no automatic sync
        // a few events of every kind for the log, instead of whatever earlier tests left there
        DebugLog.clear(context)
        DebugLog.add(context, "service", "started: every 1 min")
        DebugLog.add(context, "sync", "minute: newest 18:04:00, 61 s old; 48 points, wrote 1 (18:04); LibreLinkUp 640 ms, Health Connect 90 ms")
        DebugLog.add(context, "phone", "screen off")
        DebugLog.add(context, "sync", "minute: newest 18:05:00, 64 s old; 48 points, wrote 1 (18:05); LibreLinkUp 610 ms, Health Connect 85 ms")
        if (healthConnectState(context) == HealthConnectState.AVAILABLE) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, WRITE_GLUCOSE)
            // two weeks are already "in Health Connect": those days get a mark in the history,
            // and the home screen gets the estimated HbA1c for 14 days
            runBlocking { insertReadings(context, (0L..13L).flatMap { day(today.minusDays(it)) }) }
        }
    }

    @After
    fun cleanUp() {
        runBlocking {
            runCatching { deleteOwnGlucose(context, firstDay.atStartOfDay(zone).toInstant(), Instant.now().plusSeconds(3600)) }
        }
        instrumentation.uiAutomation.executeShellCommand("cmd uimode night no").close()
        useAppLanguage(context, null)
        Libre.signOut(context)
        SyncStore(context).clearDisplay()
        withUpdateOffers(context)
    }

    private fun shot(language: String, name: String) {
        compose.waitForIdle()
        Thread.sleep(700)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        val dir = File(context.filesDir, "shots/$language").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        findCutText(name)
    }

    /** Texts on the screens that didn't fit, as "screen: text", for the language being walked through. */
    private val cut = mutableListOf<String>()

    /**
     * A translation longer than the room for it shows up as a text taller or wider than its place, lines left out,
     * an ending "…" or a word broken between two lines. Chinese, Japanese and Korean break between any two letters,
     * so only other scripts count for that.
     */
    private fun findCutText(screen: String) {
        val cjk = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL)
        fun Char.breaksWords() = isLetter() && Character.UnicodeScript.of(code) !in cjk
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
            .forEach { node ->
                val layouts = mutableListOf<TextLayoutResult>()
                if (node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) != true) return@forEach
                val layout = layouts.firstOrNull() ?: return@forEach
                val text = layout.layoutInput.text.text
                val lines = 0 until layout.lineCount
                // not didOverflowWidth: the layout handed to tests is as wide as a short text, its paragraph as wide as
                // the room, so it says "overflow" for every single line
                val tooWide = lines.any { layout.getLineRight(it) - layout.getLineLeft(it) > layout.layoutInput.constraints.maxWidth + 1 }
                val hidden = layout.lineCount > 0 && layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) < text.trimEnd().length
                val ellipsis = lines.any { layout.isLineEllipsized(it) }
                val brokenWord = (0 until layout.lineCount - 1).any { line ->
                    val end = layout.getLineEnd(line)
                    end in 1 until text.length && text[end - 1].breaksWords() && text[end].breaksWords()
                }
                if (layout.didOverflowHeight || tooWide || hidden || ellipsis || brokenWord) cut += "$screen: ${text.replace('\n', ' ').take(80)}"
            }
    }

    @Test
    fun englishScreens() = allScreens("en")

    @Test
    fun russianScreens() = allScreens("ru")

    /**
     * The other ten languages, for checking a translation: -e languages all (or de,fr,…). They take long, so an
     * ordinary run skips them; the screenshots and files/shots/<language>/cut.txt show how each one fits.
     */
    @Test
    fun otherLanguages() {
        val asked = InstrumentationRegistry.getArguments().getString("languages")
        assumeTrue("run with -e languages all", asked != null)
        val languages = if (asked == "all") LANGUAGES.map { it.tag } - setOf("en", "ru") else asked!!.split(',')
        languages.forEachIndexed { i, language ->
            if (i > 0) {
                cleanUp()
                seed()
            }
            allScreens(language)
        }
    }

    private fun allScreens(language: String) {
        cut.clear()
        useAppLanguage(context, language)
        val res = resourcesIn(context, language)
        fun text(id: Int) = res.getString(id)

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var vm: MainViewModel
        scenario.onActivity { vm = ViewModelProvider(it)[MainViewModel::class.java] }

        compose.waitUntil(10_000) { vm.ui.signedIn && vm.ui.canWrite != null }
        compose.onNodeWithText(text(R.string.tab_now)).assertExists()   // the screen really is in this language
        shot(language, "home")
        scenario.onActivity { vm.messages.say(R.string.msg_nothing_new) }   // what "Sync now" says: a small window of its own
        compose.onNodeWithTag("popup").assertExists()
        shot(language, "popup")
        compose.onNodeWithTag("popup").performClick()   // a tap closes it
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("popup").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("mascot").performClick()   // she tilts her head, closes her eyes and smiles
        shot(language, "home_tap")
        compose.waitUntil(20_000) { vm.ui.gmi14 != null }
        compose.onNodeWithText(res.getString(R.string.gmi_hint, 70)).performScrollTo()
        shot(language, "home_gmi")

        // the chart opens full screen; a finger dragged along it picks a point
        compose.onNodeWithText(text(R.string.chart_hint)).performScrollTo().performClick()
        compose.onNodeWithTag("chart-full").performTouchInput {
            down(Offset(width * 0.3f, height * 0.5f))
            moveTo(Offset(width * 0.55f, height * 0.5f))
            up()
        }
        shot(language, "chart")
        Espresso.pressBack()

        compose.onNodeWithText(text(R.string.tab_history)).performClick()
        shot(language, "history_empty")

        val file = File(context.cacheDir, "demo.csv").apply { writeText(demoCsv()) }
        scenario.onActivity { vm.history.importFile(file.absolutePath) }
        compose.waitUntil(20_000) { vm.history.shown.loaded && !vm.history.shown.busy }
        shot(language, "history")

        // the history chart opens full screen; a finger picks a point with its date
        compose.onNodeWithTag("history-chart").performClick()
        compose.onNodeWithTag("chart-full").performTouchInput {
            down(Offset(width * 0.5f, height * 0.5f))
            up()
        }
        shot(language, "history_chart")
        Espresso.pressBack()
        // the days' heading and its quick choices stand on a glass bar, readable on the sky by day and by night
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("days-header"))   // further down the list
        shot(language, "history_days")
        compose.onNodeWithTag("select-all").performClick()
        compose.waitUntil(5_000) { vm.history.shown.selected.isNotEmpty() }
        compose.onNodeWithTag("select-none").performClick()
        compose.waitUntil(5_000) { vm.history.shown.selected.isEmpty() }
        scenario.onActivity { vm.updateSettings { it.copy(theme = ThemeMode.DARK) } }
        shot(language, "history_days_night")
        scenario.onActivity { vm.updateSettings { it.copy(theme = ThemeMode.LIGHT) } }
        // the days to write are picked in the calendar
        // the bar with the write button lies over the end of the list: press the button itself, not the screen there
        compose.onNodeWithTag("sync-period").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("calendar-title").assertExists()
        shot(language, "calendar")
        compose.onNodeWithTag("calendar-title").performClick()   // the grid of months
        shot(language, "calendar_months")
        compose.onNodeWithText(text(R.string.cancel)).performClick()

        // "Back" leads to the History start page, where the loaded history is one tap away
        Espresso.pressBack()
        compose.onNodeWithTag("view-loaded").assertExists()
        shot(language, "history_start")
        // a new export over the loaded history asks how to combine them
        scenario.onActivity { vm.history.importFile(File(context.cacheDir, "demo.csv").apply { writeText(demoCsv()) }.absolutePath) }
        compose.waitUntil(20_000) { vm.history.pendingMerge != null }
        compose.onNodeWithTag("merge-add").assertExists()
        shot(language, "merge")
        compose.onNodeWithTag("merge-add").performClick()
        compose.waitUntil(20_000) { vm.history.pendingMerge == null && vm.history.open }

        // settings in four tabs, each starting at its top
        compose.onNodeWithText(text(R.string.tab_settings)).performClick()
        shot(language, "settings")
        compose.onNodeWithText(text(R.string.settings_background_intro)).performScrollTo()
        shot(language, "settings_sync")
        // glucose without the internet, both sources on: the access still to give and what came last
        scenario.onActivity { vm.updateSettings { it.copy(localNotification = true, localBroadcasts = true) } }
        compose.onNodeWithTag("local").performScrollTo()
        shot(language, "settings_local")
        scenario.onActivity { vm.updateSettings { it.copy(localNotification = false, localBroadcasts = false) } }
        compose.onNodeWithText(text(R.string.settings_tab_glucose)).performClick()
        shot(language, "settings_glucose")
        compose.onNodeWithText(text(R.string.settings_tab_look)).performClick()
        compose.onNodeWithTag("font").assertExists()
        shot(language, "settings_look")
        // the fonts that come with the app; the phone's own is the one above
        for (font in listOf(AppFont.PIXEL, AppFont.SANS, AppFont.SERIF)) {
            scenario.onActivity { vm.updateSettings { it.copy(font = font) } }
            shot(language, "settings_font_${font.name.lowercase()}")
        }
        // the neutral theme follows the phone's light and dark
        scenario.onActivity { vm.updateSettings { it.copy(font = AppFont.SYSTEM, theme = ThemeMode.NEUTRAL) } }
        shot(language, "settings_neutral")
        compose.onNodeWithText(text(R.string.tab_now)).performClick()
        shot(language, "home_neutral")
        instrumentation.uiAutomation.executeShellCommand("cmd uimode night yes").close()
        Thread.sleep(1500)
        shot(language, "home_neutral_night")
        instrumentation.uiAutomation.executeShellCommand("cmd uimode night no").close()
        Thread.sleep(1500)
        scenario.onActivity { vm.updateSettings { it.copy(theme = ThemeMode.LIGHT) } }
        compose.onNodeWithText(text(R.string.tab_settings)).performClick()
        compose.onNodeWithText(text(R.string.settings_tab_app)).performClick()
        shot(language, "settings_app")
        compose.onNodeWithTag("feedback").performScrollTo()
        shot(language, "settings_feedback")

        // minute mode turned background sync off: the notice stays until its link or its ✕ is tapped;
        // the link leads from the App tab to the Sync tab's background sync
        scenario.onActivity { vm.updateSettings { it.copy(backgroundNotice = true) } }
        compose.onNodeWithTag("background-notice").assertExists()
        shot(language, "background_notice")
        compose.onNodeWithTag("window-close").performClick()
        compose.waitUntil(5_000) { !vm.ui.settings.backgroundNotice }
        compose.onNodeWithTag("background-notice").assertDoesNotExist()
        scenario.onActivity { vm.updateSettings { it.copy(backgroundNotice = true) } }
        compose.onNodeWithTag("background-notice-link").performClick()
        compose.waitUntil(5_000) { !vm.ui.settings.backgroundNotice }
        compose.onNodeWithTag("background-notice").assertDoesNotExist()
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithText(text(R.string.settings_background_intro)).assertIsDisplayed() }.isSuccess }

        // the developer tools, on the App tab
        compose.onNodeWithText(text(R.string.settings_tab_app)).performClick()
        scenario.onActivity { vm.updateSettings { it.copy(developer = true) } }
        // a message popping up at the bottom may cover the button for a moment: press the button itself
        compose.onNodeWithText(text(R.string.settings_developer_open)).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(15_000) { compose.onAllNodesWithText(text(R.string.dev_version)).fetchSemanticsNodes().isNotEmpty() }
        shot(language, "developer")
        compose.onNodeWithTag("developer").performScrollToNode(hasTestTag("log"))
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("log-entry").fetchSemanticsNodes().isNotEmpty() }
        shot(language, "developer_log")
        Espresso.pressBack()
        scenario.onActivity { vm.updateSettings { it.copy(developer = false) } }

        // the target range on the Glucose tab
        compose.onNodeWithText(text(R.string.settings_tab_glucose)).performClick()

        // the target range is typed in: a new lower bound with the decimal separator of the language, then Save
        val locale = Locale.forLanguageTag(language)
        compose.onNode(hasSetTextAction() and hasText(formatGlucose(70.0, GlucoseUnit.MMOL, locale))).performTextReplacement(String.format(locale, "%.1f", 4.2))
        compose.onNodeWithText(text(R.string.target_save)).performClick()
        compose.waitUntil(5_000) { abs(vm.ui.settings.lowMgDl - 4.2 * MGDL_PER_MMOL) < 0.1 }
        scenario.onActivity { vm.updateSettings { it.copy(lowMgDl = 70.0) } }

        compose.onNodeWithText(text(R.string.tab_now)).performClick()
        scenario.onActivity { vm.updateSettings { it.copy(theme = ThemeMode.DARK) } }   // the sun/moon switch
        shot(language, "home_night")
        compose.onNodeWithText(text(R.string.tab_settings)).performClick()
        compose.onNodeWithText(text(R.string.settings_tab_look)).performClick()
        shot(language, "settings_night")
        scenario.onActivity { vm.updateSettings { it.copy(theme = ThemeMode.LIGHT) } }
        compose.onNodeWithText(text(R.string.tab_now)).performClick()

        // low vision: the plain font, larger, with more contrast, here also with the largest text
        scenario.onActivity { vm.updateSettings { it.copy(lowVision = true, textScale = 1.3f) } }
        shot(language, "home_low_vision")
        compose.onNodeWithText(text(R.string.tab_settings)).performClick()
        shot(language, "settings_low_vision")
        scenario.onActivity { vm.updateSettings { it.copy(lowVision = false, textScale = 1f) } }
        compose.onNodeWithText(text(R.string.tab_now)).performClick()

        // from the 12-hour chart straight to the loaded history
        compose.onNodeWithTag("all-history").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(5_000) { vm.history.open }
        compose.onNodeWithTag("history-chart").assertExists()
        compose.onNodeWithText(text(R.string.tab_now)).performClick()

        scenario.onActivity { ViewModelProvider(it)[MainViewModel::class.java].signOut() }
        SettingsStore(context).languageChosen = false   // the very first start: the language screen
        compose.waitUntil(5_000) { !vm.ui.signedIn && !vm.ui.languageChosen }
        compose.onNodeWithText(text(R.string.language_title)).assertExists()
        shot(language, "language")
        SettingsStore(context).languageChosen = true
        compose.waitUntil(5_000) { vm.ui.languageChosen }
        compose.onNodeWithText(text(R.string.login_title)).assertExists()
        shot(language, "login")

        // a new version is out (GitHub is a stand-in here): the check by itself offers it in a window, once
        context.getSharedPreferences("update", Context.MODE_PRIVATE).edit().clear().commit()
        Updater.transportForTests = HttpTransport { _, _, _, _ ->
            HttpResponse(
                200,
                """{"tag_name": "v99.0.0", "html_url": "$GITHUB_PAGE", "assets": [{"name": "$APK_NAME",
                   "browser_download_url": "https://github.com/$GITHUB_REPO/releases/download/v99.0.0/$APK_NAME"}]}""",
            )
        }
        scenario.onActivity { vm.updateSettings { it.copy(autoUpdateCheck = true) } }
        compose.waitUntil(10_000) { vm.updates.offer != null }
        compose.onNodeWithTag("update-offer").assertExists()
        shot(language, "update_offer")
        compose.onNodeWithText(text(R.string.update_later)).performClick()
        compose.waitUntil(5_000) { vm.updates.offer == null }
        assertTrue("offered again", !UpdateOffer.shouldOffer(context, vm.ui.settings, Updater.known(context)!!))
        scenario.close()
        File(context.filesDir, "shots/$language/cut.txt").writeText(cut.distinct().joinToString("\n"))
    }
}
