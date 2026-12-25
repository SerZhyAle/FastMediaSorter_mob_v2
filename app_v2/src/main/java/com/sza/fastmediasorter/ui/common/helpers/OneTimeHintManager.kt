package com.sza.fastmediasorter.ui.common.helpers

import android.content.Context
import android.view.View
import androidx.core.view.isVisible
import com.sza.fastmediasorter.core.ui.OneTimeHintStore
import com.sza.fastmediasorter.core.ui.SharedPreferencesOneTimeHintStore

/**
 * Pure session state machine tracking which one-time hints remain visible during the current visit.
 *
 * Consumes the persistent quota on first eligible display so reopening the screen never repeats a
 * hint, while keeping it visible across repeated renders within the same visit until dismissed.
 */
class OneTimeHintSession(private val store: OneTimeHintStore) {

    private val visibleThisVisit = mutableSetOf<String>()

    fun shouldShow(hintId: String, eligible: Boolean = true): Boolean = when {
        !eligible -> false
        hintId in visibleThisVisit -> true
        else -> store.consumeFirstShow(hintId).also { show ->
            if (show) visibleThisVisit.add(hintId)
        }
    }

    fun dismiss(hintId: String) {
        visibleThisVisit.remove(hintId)
        store.markDismissed(hintId)
    }

    fun isVisibleThisVisit(hintId: String): Boolean = hintId in visibleThisVisit

    fun clear() {
        visibleThisVisit.clear()
    }
}

/**
 * Binds one-time screen hint containers and their manual close ("X") buttons to [OneTimeHintStore].
 */
class OneTimeHintManager(private val store: OneTimeHintStore) {

    constructor(context: Context) : this(SharedPreferencesOneTimeHintStore(context))

    private val session = OneTimeHintSession(store)

    fun bind(
        hintId: String,
        container: View,
        closeButton: View,
        eligible: Boolean = true,
        focusFallback: (() -> View?)? = null,
        onDismissed: (() -> Unit)? = null,
    ): Boolean {
        val shouldShow = eligible && session.shouldShow(hintId, eligible = true)
        container.isVisible = shouldShow
        if (shouldShow) {
            closeButton.setOnClickListener {
                dismiss(hintId, container, focusFallback, onDismissed)
            }
        } else {
            closeButton.setOnClickListener(null)
        }
        return shouldShow
    }

    fun dismiss(
        hintId: String,
        container: View,
        focusFallback: (() -> View?)? = null,
        onDismissed: (() -> Unit)? = null,
    ) {
        session.dismiss(hintId)
        if (container.hasFocus()) {
            focusFallback?.invoke()?.takeIf { it.isVisible && it.isFocusable }?.requestFocus()
        }
        container.isVisible = false
        onDismissed?.invoke()
    }

    fun isVisibleThisVisit(hintId: String): Boolean = session.isVisibleThisVisit(hintId)

    fun consumeWithoutBinding(hintId: String): Boolean = store.consumeFirstShow(hintId)

    fun dismissWithoutBinding(hintId: String) {
        session.dismiss(hintId)
    }

    fun clear() {
        session.clear()
    }
}
