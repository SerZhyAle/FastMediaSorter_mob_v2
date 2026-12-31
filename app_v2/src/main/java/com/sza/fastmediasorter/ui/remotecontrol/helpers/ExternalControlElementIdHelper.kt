package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.DialogInterface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeProviderCompat
import androidx.core.view.children
import com.google.android.material.appbar.MaterialToolbar
import com.sza.fastmediasorter.databinding.ActivityExternalControlBinding
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager.findHostView
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader

/**
 * Publishes a WINDOW.md section 3 element id as the resource name a UI dump shows for this view, or takes it away
 * with null when the view shows something the contract has no word for.
 *
 * The id goes through the accessibility node and not through a view id: `switch` is a Java keyword and
 * `do.device-lock` is no resource name, and rows made in code have no view id to show.
 */
internal fun View.setContractElementId(elementId: String?) {
    val resourceName = elementId?.let { "${context.packageName}:id/$it" }
    val current = ViewCompat.getAccessibilityDelegate(this)
    when {
        current is ElementIdDelegate -> current.resourceName = resourceName
        resourceName != null -> ViewCompat.setAccessibilityDelegate(
            this,
            ElementIdDelegate(current ?: AccessibilityDelegateCompat(), resourceName),
        )
    }
}

/**
 * The id stands on the title and not on the row that takes the tap: the row's description also holds the summary and
 * the expanded state, while the title is the contract's word alone.
 */
internal fun CollapsibleSectionHeader.setHeadingElementId(elementId: String) {
    titleView.setContractElementId(elementId)
}

/** The toolbar makes its title view itself and gives it no id of its own. */
internal fun MaterialToolbar.setTitleElementId(elementId: String) {
    val shown = title?.toString() ?: return
    children.filterIsInstance<TextView>().firstOrNull { it.text.toString() == shown }
        ?.setContractElementId(elementId)
}

/** The elements that keep one meaning; a line that changes its word changes its id where it is rendered. */
internal fun ActivityExternalControlBinding.setFixedElementIds() {
    toolbar.setTitleElementId(ExternalControlElementIds.NAME)
    listOf(ExternalControlElementIds.VIEW_CONTROL, ExternalControlElementIds.VIEW_THIS).forEachIndexed { index, id ->
        tabExternalControlView.getTabAt(index)?.let { tab ->
            // The tab draws its text in a child view, so the tappable tab names itself.
            tab.contentDescription = tab.text
            tab.view.setContractElementId(id)
        }
    }
    with(externalControlSections) {
        headerExternalControlThis.setHeadingElementId(ExternalControlElementIds.T1)
        headerExternalControlWaiting.setHeadingElementId(ExternalControlElementIds.T2)
        headerExternalControlControllers.setHeadingElementId(ExternalControlElementIds.T3)
        headerExternalControlCommands.setHeadingElementId(ExternalControlElementIds.T4)
        headerExternalControlLog.setHeadingElementId(ExternalControlElementIds.T5)
        headerExternalControlTargets.setHeadingElementId(ExternalControlElementIds.C1)
        headerExternalControlTargetCommands.setHeadingElementId(ExternalControlElementIds.C2)
        headerExternalControlSent.setHeadingElementId(ExternalControlElementIds.C3)
        rowExternalControlListening.setContractElementId(ExternalControlElementIds.SWITCH)
        rowExternalControlListening.subtitleView.setContractElementId(ExternalControlElementIds.SWITCH_NOTE)
        rowExternalControlAskLockScreen.setContractElementId(ExternalControlElementIds.ASK_LOCK_SCREEN)
        rowExternalControlAskLockScreen.subtitleView.setContractElementId(
            ExternalControlElementIds.ASK_LOCK_SCREEN_NOTE
        )
        textExternalControlAsksTitle.setContractElementId(ExternalControlElementIds.T5_ASKS)
        textExternalControlWriteError.setContractElementId(ExternalControlElementIds.SAVE_FAILED)
        textExternalControlPrompt.setContractElementId(ExternalControlElementIds.PROMPT_TITLE)
        textExternalControlKind.setContractElementId(ExternalControlElementIds.PROMPT_KIND)
        textExternalControlCountdown.setContractElementId(ExternalControlElementIds.PROMPT_COUNTDOWN)
        btnExternalControlAllow.setContractElementId(ExternalControlElementIds.ALLOW)
        btnExternalControlDecline.setContractElementId(ExternalControlElementIds.DECLINE)
        btnExternalControlFullLog.setContractElementId(ExternalControlElementIds.OPEN_LOG)
    }
}

/** The ids of a confirmation: its title, its answers and, when the body is one word of the contract, its body. */
internal fun AlertDialog.setConfirmElementIds(titleId: String, confirmId: String, bodyId: String? = null) {
    val content = window?.decorView
    content?.findHostView(androidx.appcompat.R.id.alertTitle)?.setContractElementId(titleId)
    content?.findHostView(android.R.id.message)?.setContractElementId(bodyId)
    getButton(DialogInterface.BUTTON_POSITIVE)?.setContractElementId(confirmId)
    getButton(DialogInterface.BUTTON_NEGATIVE)?.setContractElementId(ExternalControlElementIds.CANCEL)
}

/**
 * Adds the resource name on top of [wrapped]. Every call is forwarded, because a level cell and a toggle row keep
 * their role and their checked state in the delegate they already have.
 */
private class ElementIdDelegate(
    private val wrapped: AccessibilityDelegateCompat,
    var resourceName: String?,
) : AccessibilityDelegateCompat() {

    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
        wrapped.onInitializeAccessibilityNodeInfo(host, info)
        resourceName?.let(info::setViewIdResourceName)
    }

    override fun getAccessibilityNodeProvider(host: View): AccessibilityNodeProviderCompat? =
        wrapped.getAccessibilityNodeProvider(host)

    override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean =
        wrapped.performAccessibilityAction(host, action, args)

    override fun sendAccessibilityEvent(host: View, eventType: Int) =
        wrapped.sendAccessibilityEvent(host, eventType)

    override fun sendAccessibilityEventUnchecked(host: View, event: AccessibilityEvent) =
        wrapped.sendAccessibilityEventUnchecked(host, event)

    override fun dispatchPopulateAccessibilityEvent(host: View, event: AccessibilityEvent): Boolean =
        wrapped.dispatchPopulateAccessibilityEvent(host, event)

    override fun onPopulateAccessibilityEvent(host: View, event: AccessibilityEvent) =
        wrapped.onPopulateAccessibilityEvent(host, event)

    override fun onInitializeAccessibilityEvent(host: View, event: AccessibilityEvent) =
        wrapped.onInitializeAccessibilityEvent(host, event)

    override fun onRequestSendAccessibilityEvent(
        host: ViewGroup,
        child: View,
        event: AccessibilityEvent,
    ): Boolean = wrapped.onRequestSendAccessibilityEvent(host, child, event)
}
