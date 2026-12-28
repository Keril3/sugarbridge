package com.sugarbridge.app.ui

import android.content.Context
import com.sugarbridge.app.debug.DebugLog
import com.sugarbridge.app.sync.Problem
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** What the app says in the small window at the bottom of the screen, whichever part of it speaks. */
class Messages(private val context: Context) {
    private val flow = MutableSharedFlow<UiText>(extraBufferCapacity = 8)
    val shown: SharedFlow<UiText> = flow

    fun say(text: UiText) {
        flow.tryEmit(text)
    }

    fun say(id: Int, vararg args: Any) = say(uiText(id, *args))

    /** "Error: …" with the failure described in the current language; its technical detail goes to the event log. */
    fun sayError(id: Int, e: Throwable) {
        val problem = Problem.of(e, context)
        DebugLog.add(context, "error", "${problem.code} ${problem.detail.orEmpty()}".trim())
        say { res -> res.getString(id, problem.text(res)) }
    }
}
