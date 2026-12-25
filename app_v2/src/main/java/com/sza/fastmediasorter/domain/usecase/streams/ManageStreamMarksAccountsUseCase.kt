package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.streams.StreamMarksAccountKind
import com.sza.fastmediasorter.data.streams.StreamMarksAccountStore
import com.sza.fastmediasorter.domain.streams.StreamMarksAccountSyncState
import com.sza.fastmediasorter.domain.streams.StreamMarksRow
import com.sza.fastmediasorter.domain.streams.StreamMarksSyncManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** The person's side of STREAM-MARKS-SYNC: which accounts take part, and what each one did. */
class ManageStreamMarksAccountsUseCase @Inject constructor(
    private val accounts: StreamMarksAccountStore,
    private val sync: StreamMarksSyncManager,
) {

    fun observeRows(): Flow<List<StreamMarksRow>> =
        combine(accounts.observeAccounts(), sync.accountStates) { items, states ->
            items.map {
                StreamMarksRow(
                    key = it.key,
                    isDrive = it.kind == StreamMarksAccountKind.GOOGLE_DRIVE,
                    displayName = it.displayName,
                    isEnabled = it.enabled,
                    canTakePart = it.canTakePart,
                    isGuest = it.isGuest,
                    state = states[it.key] ?: StreamMarksAccountSyncState.Off,
                )
            }
        }

    /**
     * Turns [accountKey] on and syncs it. Nothing happens when the account is no longer listed: a sign-in may
     * have picked another Google account, which was not the one asked about.
     */
    suspend fun turnOn(accountKey: String) {
        if (accounts.accounts().none { it.key == accountKey }) return
        accounts.setEnabled(accountKey, true)
        // The manager drops a request made before it has seen the account on.
        withTimeoutOrNull(ENABLE_TIMEOUT_MS) {
            sync.accountStates.first {
                (it[accountKey] ?: StreamMarksAccountSyncState.Off) != StreamMarksAccountSyncState.Off
            }
        }
        sync.syncNow()
    }

    suspend fun turnOff(accountKey: String) = accounts.setEnabled(accountKey, false)

    /** Deletes this device's list from the account; false when the account is gone. */
    suspend fun deleteList(accountKey: String): Boolean = accounts.withdraw(accountKey)

    fun syncNow() = sync.syncNow()

    private companion object {
        const val ENABLE_TIMEOUT_MS = 5_000L
    }
}
