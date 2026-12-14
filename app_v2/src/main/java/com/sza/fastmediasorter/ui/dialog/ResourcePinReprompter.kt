package com.sza.fastmediasorter.ui.dialog

import android.app.Activity
import androidx.appcompat.app.AppCompatActivity
import com.sza.fastmediasorter.domain.model.ExchangePinAttempt
import com.sza.fastmediasorter.domain.usecase.exchange.RenewResourcePinUseCase
import com.sza.fastmediasorter.ui.exchange.ExchangePinPhase
import com.sza.fastmediasorter.ui.exchange.ExchangePinPrompt
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangePinPromptManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Prompts for a renewed resource PIN directly from Browse or transfer failure surfaces without
 * sending the user back to My devices. Reuses [ExchangePinPromptManager] and its 13-locale copy.
 */
class ResourcePinReprompter @Inject constructor(
    private val renewPin: RenewResourcePinUseCase,
) {
    private var activePromptManager: ExchangePinPromptManager? = null
    private var provingJob: Job? = null
    private var ticketCounter: Int = 0

    /**
     * Resolves [resourceId] and opens the PIN renewal dialog once.
     *
     * @return false only when [activity] cannot host an AppCompat dialog; true means either the
     *   prompt was started or [onUnavailable] will run if no SFTP target can be resolved.
     */
    fun offer(
        activity: Activity,
        scope: CoroutineScope,
        resourceId: Long?,
        onAccepted: () -> Unit,
        onCancelled: () -> Unit = {},
        onUnavailable: () -> Unit = {},
    ): Boolean {
        val host = activity as? AppCompatActivity ?: return false
        if (activePromptManager == null) {
            scope.launch {
                val target = if (activePromptManager == null) renewPin.targetFor(resourceId) else null
                when {
                    activePromptManager != null -> Unit
                    target == null -> onUnavailable()
                    !host.isFinishing && !host.isDestroyed -> startPrompt(host, scope, target, onAccepted, onCancelled)
                }
            }
        }
        return true
    }

    private fun startPrompt(
        host: AppCompatActivity,
        scope: CoroutineScope,
        target: com.sza.fastmediasorter.domain.usecase.exchange.ResourcePinTarget,
        onAccepted: () -> Unit,
        onCancelled: () -> Unit,
    ) {
        val ticket = ++ticketCounter
        var manager: ExchangePinPromptManager? = null
        manager = ExchangePinPromptManager(
            activity = host,
            onSubmit = { pin ->
                if (provingJob?.isActive != true) {
                    manager?.render(
                        ExchangePinPrompt.Asking(
                            resourceName = target.name,
                            renewing = true,
                            ticket = ticket,
                            phase = ExchangePinPhase.CHECKING,
                        )
                    )
                    provingJob = scope.launch {
                        when (renewPin(target.resourceId, pin)) {
                            ExchangePinAttempt.ACCEPTED -> {
                                clearActivePrompt()
                                onAccepted()
                            }
                            ExchangePinAttempt.REFUSED -> renderPhase(target.name, ticket, ExchangePinPhase.REFUSED)
                            ExchangePinAttempt.UNREACHABLE ->
                                renderPhase(target.name, ticket, ExchangePinPhase.UNREACHABLE)
                            ExchangePinAttempt.FAILED -> renderPhase(target.name, ticket, ExchangePinPhase.FAILED)
                        }
                    }
                }
            },
            onSkip = {
                provingJob?.cancel()
                clearActivePrompt()
                onCancelled()
            },
        )
        activePromptManager = manager
        manager.render(
            ExchangePinPrompt.Asking(
                resourceName = target.name,
                renewing = true,
                ticket = ticket,
                phase = ExchangePinPhase.IDLE,
            )
        )
    }

    private fun renderPhase(resourceName: String, ticket: Int, phase: ExchangePinPhase) {
        activePromptManager?.render(
            ExchangePinPrompt.Asking(
                resourceName = resourceName,
                renewing = true,
                ticket = ticket,
                phase = phase,
            )
        )
    }

    private fun clearActivePrompt() {
        activePromptManager?.render(ExchangePinPrompt.None)
        activePromptManager = null
        provingJob = null
    }
}
