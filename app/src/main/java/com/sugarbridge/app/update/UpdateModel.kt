package com.sugarbridge.app.update

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sugarbridge.app.R
import com.sugarbridge.app.debug.DebugLog
import com.sugarbridge.app.settings.AppSettings
import com.sugarbridge.app.ui.Messages
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A newer version on GitHub and the state of downloading it. */
data class UpdateUi(
    val available: Release? = null,
    val checking: Boolean = false,
    val progress: Float? = null,     // downloading: 0..1
    val checkedNothing: Boolean = false,
)

/** New versions on the screens: looking for one, offering it once, downloading it and handing it to Android. */
class UpdateModel(
    private val context: Context,
    private val scope: CoroutineScope,
    private val messages: Messages,
    private val settings: () -> AppSettings,
) {
    var state by mutableStateOf(UpdateUi())
        private set
    var offer by mutableStateOf<Release?>(null)   // the window offering a new version
        private set

    private var checkJob: Job? = null

    /** On every return to the screen: asks GitHub only with the switch on; a version found before is still shown. */
    fun refresh() {
        if (settings().autoUpdateCheck) check(force = false) else state = state.copy(available = Updater.known(context))
    }

    /** Looks for a newer version on GitHub: by itself on start at most every 6 hours, or when asked. */
    fun check(force: Boolean = true) {
        if (state.checking || state.progress != null) return
        if (checkJob?.isActive == true) {   // the check by itself is under way: it isn't started twice, the button takes over
            if (!force) return
            checkJob?.cancel()
        }
        state = state.copy(checking = force, checkedNothing = false)
        checkJob = scope.launch {
            try {
                val found = withContext(Dispatchers.IO) { Updater.check(context, force) }
                state = state.copy(available = found, checkedNothing = force && found == null)
                // the check by itself offers a new version in a window, once; "Check for updates" shows it in place
                if (!force && found != null && UpdateOffer.shouldOffer(context, settings(), found)) offer = found
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (force) sayError(e)
            } finally {
                // not for a check the button took over from: the button's own one is still running
                if (checkJob === currentCoroutineContext()[Job]) state = state.copy(checking = false)
            }
        }
    }

    /** Downloads the new version, checks it and hands it to Android, which asks the person to confirm. */
    fun install() {
        val release = state.available ?: return
        if (state.progress != null) return
        state = state.copy(progress = 0f)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val file = Updater.download(context, release) { p -> scope.launch { if (state.progress != null) state = state.copy(progress = p) } }
                    try {
                        Updater.verify(context, file)
                        Updater.install(context, file)
                    } finally {
                        file.delete()   // the installer has its own copy: tens of megabytes needn't stay in the cache
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: UpdateRejected) {
                val reason = when (e.reason) {
                    UpdateRejected.Reason.OTHER_KEY -> R.string.update_other_key
                    UpdateRejected.Reason.NOT_NEWER -> R.string.update_not_newer
                    UpdateRejected.Reason.NOT_SUGARBRIDGE -> R.string.update_not_sugarbridge
                }
                messages.say { res -> res.getString(R.string.update_failed, res.getString(reason)) }
            } catch (e: Exception) {
                sayError(e)
            } finally {
                state = state.copy(progress = null)
            }
        }
    }

    /** The notification about a new version was tapped: offer it in the window. */
    fun showOffer() {
        val release = Updater.known(context) ?: return
        state = state.copy(available = release)
        offer = release
    }

    /** The offer window was answered; it doesn't come back for this version. */
    fun closeOffer() {
        offer?.let { UpdateOffer.markOffered(context, it.version) }
        offer = null
    }

    /** Android's installer refused, for the Activity. Its own words are technical and go to the log. */
    fun refused(conflict: Boolean, detail: String) {
        DebugLog.add(context, "error", "installer: $detail")
        messages.say { res -> res.getString(R.string.update_failed, res.getString(if (conflict) R.string.update_other_key else R.string.error_other)) }
    }

    /** An update failure in GitHub's words: the update doesn't come from LibreLinkUp. The technical part goes to the log. */
    private fun sayError(e: Exception) {
        DebugLog.add(context, "error", "update: ${e.message ?: e.javaClass.simpleName}")
        messages.say { res ->
            val reason = when (e) {
                is GitHubError -> res.getString(R.string.error_github_server, e.code)
                is IOException -> res.getString(R.string.error_github_network)
                else -> res.getString(R.string.error_other)
            }
            res.getString(R.string.update_failed, reason)
        }
    }
}
