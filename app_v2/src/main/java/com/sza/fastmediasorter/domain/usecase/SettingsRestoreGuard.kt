package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.SettingsRestoreException
import com.sza.fastmediasorter.domain.model.SettingsRestoreFailure
import com.sza.fastmediasorter.domain.repository.RawSettingsRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Runs [block] after a verified snapshot of the settings and puts that snapshot back when it fails.
 *
 * Not cancellable: writing a restored theme re-creates the settings screen, which cancels the scope the
 * restore was started from, and a restore cut there would undo itself every time.
 */
@Suppress("TooGenericExceptionCaught") // any failure of the block must return the settings, then travel on
suspend fun <T> RawSettingsRepository.withSettingsRollback(block: suspend () -> T): T =
    withContext(NonCancellable) {
        val snapshot = saveSnapshot()
        try {
            block()
        } catch (e: Exception) {
            Timber.w(e, "Settings change failed, returning the previous settings")
            runCatching { restoreSnapshot(snapshot) }.onFailure { rollbackError ->
                rollbackError.rethrowIfCancellation()
                e.addSuppressed(rollbackError)
                throw SettingsRestoreException(
                    SettingsRestoreFailure.ROLLBACK_FAILED,
                    "Previous settings could not be returned",
                    e
                )
            }
            throw e
        }
    }
