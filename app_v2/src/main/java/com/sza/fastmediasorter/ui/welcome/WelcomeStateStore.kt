package com.sza.fastmediasorter.ui.welcome

import android.content.Context
import com.sza.fastmediasorter.core.debug.StrictModeHelper

/**
 * Persisted outcome of the first-launch welcome wizard.
 *
 * Keeps an explicit [SKIPPED] value distinct from [COMPLETED] while mirroring both as `true`
 * in the legacy `welcome_completed` boolean so existing callers keep upgrade behavior.
 */
enum class WelcomeCompletionState(val storageValue: String?) {
    NOT_COMPLETED(null),
    COMPLETED("completed"),
    SKIPPED("skipped");

    val isDismissed: Boolean
        get() = this != NOT_COMPLETED

    companion object {
        fun fromStorageValue(raw: String?): WelcomeCompletionState? = when (raw) {
            COMPLETED.storageValue -> COMPLETED
            SKIPPED.storageValue -> SKIPPED
            else -> null
        }
    }
}

/**
 * SharedPreferences store for the welcome wizard's completion/skip state (`welcome_prefs`).
 */
object WelcomeStateStore {

    const val PREFS_NAME = "welcome_prefs"
    const val KEY_WELCOME_COMPLETED = "welcome_completed"
    const val KEY_WELCOME_STATE = "welcome_state"

    fun readState(context: Context): WelcomeCompletionState {
        return StrictModeHelper.allowDiskReads {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val stored = WelcomeCompletionState.fromStorageValue(
                prefs.getString(KEY_WELCOME_STATE, null)
            )
            when {
                stored != null -> stored
                prefs.getBoolean(KEY_WELCOME_COMPLETED, false) -> WelcomeCompletionState.COMPLETED
                else -> WelcomeCompletionState.NOT_COMPLETED
            }
        }
    }

    fun markCompleted(context: Context) {
        writeState(context, WelcomeCompletionState.COMPLETED)
    }

    fun markSkipped(context: Context) {
        writeState(context, WelcomeCompletionState.SKIPPED)
    }

    private fun writeState(context: Context, state: WelcomeCompletionState) {
        StrictModeHelper.allowDiskWrites {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_WELCOME_COMPLETED, state.isDismissed)
                .putString(KEY_WELCOME_STATE, state.storageValue)
                .apply()
        }
    }
}
