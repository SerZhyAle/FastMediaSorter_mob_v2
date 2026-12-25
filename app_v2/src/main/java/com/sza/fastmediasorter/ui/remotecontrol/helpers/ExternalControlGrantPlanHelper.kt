package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.externalControlLabel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteBulkAction
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteGrantChangePlan
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlPickerTarget
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlState

/** Confirmation dialog payload for raising non-safe commands to `always`. */
internal data class GrantAlwaysConfirmation(
    val message: String,
    val bodyId: String,
    val onConfirm: () -> Unit,
)

/**
 * Resolves carrier scopes, grant-change plans, and confirmation prompts for section T3
 * (REMOTE-CONTROL 0.26 rules 9-10, WINDOW.md 0.26 T3).
 */
internal object ExternalControlGrantPlanHelper {

    fun activeTransports(
        state: ExternalControlState,
        controllers: List<RemoteControlController>,
    ): List<RemoteTransport> = listOfNotNull(
        RemoteTransport.SERVER.takeIf {
            state.directory.supported || controllers.any { it.transport == RemoteTransport.SERVER }
        },
        RemoteTransport.VIA_GD.takeIf {
            state.directory.drive != DriveCarrierState.ABSENT ||
                controllers.any { it.transport == RemoteTransport.VIA_GD }
        },
    ).ifEmpty { controllers.map(RemoteControlController::transport).distinct() }

    fun buildConfirmation(
        context: Context,
        state: ExternalControlState,
        controllers: List<RemoteControlController>,
        plan: RemoteGrantChangePlan,
        singleController: RemoteControlController?,
        onConfirm: () -> Unit,
    ): GrantAlwaysConfirmation {
        if (plan.isAllToAll) {
            val classes = plan.raisedNonSafeClasses.ifEmpty {
                RemoteCommandGrantTable.buildGroups(state.commands)
                    .map { it.riskClass }
                    .filter { it != RemoteRiskClass.SAFE }
            }
            val classNames = joinClasses(context, classes)
            return GrantAlwaysConfirmation(
                message = context.getString(R.string.external_control_bulk_all_to_all_body, classNames),
                bodyId = ExternalControlElementIds.BULK_ALL_TO_ALL_BODY,
                onConfirm = onConfirm,
            )
        }
        val classNames = joinClasses(context, plan.raisedNonSafeClasses)
        val who = when {
            state.pickerTarget is ExternalControlPickerTarget.NewDevices ->
                context.getString(R.string.external_control_new_devices)
            state.selectedControllerKey == null ||
                singleController == null ||
                plan.affectedKeys.any { it != singleController.key } ->
                context.getString(R.string.external_control_all_devices, controllers.size)
            else -> singleController.device.deviceName
        }
        return GrantAlwaysConfirmation(
            message = context.getString(R.string.external_control_bulk_always_body, who, classNames),
            bodyId = ExternalControlElementIds.BULK_ALWAYS_BODY,
            onConfirm = onConfirm,
        )
    }

    fun planBulkAction(
        action: RemoteBulkAction,
        state: ExternalControlState,
        controllers: List<RemoteControlController>,
        transports: List<RemoteTransport>,
    ): RemoteGrantChangePlan {
        val groups = RemoteCommandGrantTable.buildGroups(state.commands)
        val refs = controllers.map {
            com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerTargetRef(it.key, it.device.deviceName)
        }
        return when {
            action == RemoteBulkAction.ALL_TO_ALL -> RemoteCommandGrantTable.planAllToAll(
                groups = groups,
                allControllers = refs,
                grantsByKey = state.grants.associateBy { it.key },
                activeTransports = transports,
                templatesByTransport = state.newDeviceTemplates,
                allSpecs = state.commands,
            )
            state.pickerTarget is ExternalControlPickerTarget.NewDevices ->
                RemoteCommandGrantTable.planTemplateBulkAction(
                    action = action,
                    groups = groups,
                    transports = transports,
                    templatesByTransport = state.newDeviceTemplates,
                    allSpecs = state.commands,
                )
            else -> RemoteCommandGrantTable.planBulkAction(
                action = action,
                groups = groups,
                selectedKey = state.selectedControllerKey,
                allControllers = refs,
                grantsByKey = state.grants.associateBy { it.key },
                allSpecs = state.commands,
            )
        }
    }

    private fun joinClasses(context: Context, classes: List<RemoteRiskClass>): String =
        classes.joinToString(", ") { context.getString(it.externalControlLabel()) }
}
