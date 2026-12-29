package com.sza.fastmediasorter.core.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverUseCase
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Handles one-act reversal actions from quiet circle join notifications (`WINDOW.md` 0.29 section 4a):
 * - `notice-device-added-remove` ("Remove"): revokes the joined device and rotates the circle secret.
 * - `notice-same-pc-undo` ("Undo"): revokes the same-device family program and rotates the circle secret.
 */
@AndroidEntryPoint
class CircleJoinNoticeReceiver : BroadcastReceiver() {

    @Inject
    lateinit var accounts: DeviceExchangeAccountRepository

    @Inject
    lateinit var circleMembership: CircleMembershipManager

    @Inject
    lateinit var handoverUseCase: Lazy<CircleLocalHandoverUseCase>

    @Inject
    lateinit var notifier: CircleJoinNotifier

    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action?.takeIf { it == ACTION_REMOVE_DEVICE || it == ACTION_UNDO_SAME_DEVICE }
        val entryIdentity = intent.getStringExtra(EXTRA_ENTRY_IDENTITY)?.takeIf(String::isNotBlank)
        val targetDeviceId = intent.getStringExtra(EXTRA_TARGET_DEVICE_ID)?.takeIf(String::isNotBlank)
        if (action == null || entryIdentity == null || targetDeviceId == null) return

        val pending = goAsync()
        applicationScope.launch(ioDispatcher) {
            try {
                handleAction(action, entryIdentity, targetDeviceId)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun handleAction(action: String, entryIdentity: String, targetDeviceId: String) {
        val entry = accounts.entries.first().firstOrNull { it.identity == entryIdentity }
        if (entry != null) {
            val directory = runCatching { accounts.directory(entry).devices }
                .onFailure { it.rethrowIfCancellation() }
                .getOrDefault(emptyList())
            runCatching {
                if (action == ACTION_UNDO_SAME_DEVICE) {
                    handoverUseCase.get().undoSameDeviceJoin(entry, targetDeviceId, directory)
                } else {
                    circleMembership.removeMember(
                        entry = entry,
                        targetDeviceId = targetDeviceId,
                        directory = directory,
                        nowMs = System.currentTimeMillis(),
                    )
                }
            }.onFailure { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "CircleJoinNoticeReceiver: failed to remove joined peer")
            }
        }
        if (action == ACTION_REMOVE_DEVICE) {
            notifier.onDeviceRemovedFromNotice(entryIdentity, targetDeviceId)
        } else {
            notifier.cancelSameDeviceNotice()
        }
    }

    companion object {
        const val ACTION_REMOVE_DEVICE = "com.sza.fastmediasorter.action.CIRCLE_NOTICE_REMOVE_DEVICE"
        const val ACTION_UNDO_SAME_DEVICE = "com.sza.fastmediasorter.action.CIRCLE_NOTICE_UNDO_SAME_DEVICE"
        const val EXTRA_ENTRY_IDENTITY = "extra_circle_entry_identity"
        const val EXTRA_TARGET_DEVICE_ID = "extra_circle_target_device_id"

        fun removeDeviceIntent(
            context: Context,
            entryIdentity: String,
            targetDeviceId: String,
        ): Intent = Intent(context, CircleJoinNoticeReceiver::class.java)
            .setAction(ACTION_REMOVE_DEVICE)
            .putExtra(EXTRA_ENTRY_IDENTITY, entryIdentity)
            .putExtra(EXTRA_TARGET_DEVICE_ID, targetDeviceId)

        fun undoSameDeviceIntent(
            context: Context,
            entryIdentity: String,
            targetDeviceId: String,
        ): Intent = Intent(context, CircleJoinNoticeReceiver::class.java)
            .setAction(ACTION_UNDO_SAME_DEVICE)
            .putExtra(EXTRA_ENTRY_IDENTITY, entryIdentity)
            .putExtra(EXTRA_TARGET_DEVICE_ID, targetDeviceId)
    }
}
