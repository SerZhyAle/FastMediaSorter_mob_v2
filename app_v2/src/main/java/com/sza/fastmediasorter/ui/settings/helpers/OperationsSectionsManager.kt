package com.sza.fastmediasorter.ui.settings.helpers

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import com.sza.fastmediasorter.databinding.FragmentSettingsDestinationsBinding
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.settings.SettingsActivity

/**
 * S0535 / S0780, extracted from `OperationsSettingsFragment` by S1883: the Operations tab's collapsible
 * groups - which ones exist, which are hidden by the build, and how a deep link opens one of them.
 *
 * The extraction is not cosmetic. The tab already delegates five feature groups to their own managers,
 * and adding the Wear OS group pushed the fragment past detekt's class-size ceiling; the section wiring
 * is the part of it that belongs to no single feature, so it is the honest thing to lift out.
 */
class OperationsSectionsManager(
    private val binding: FragmentSettingsDestinationsBinding,
    context: Context,
) {

    private val sectionsManager = CollapsibleSectionsManager(context)

    /** S1967: the fragment hands this to the base so a search jump can expand the group it landed in. */
    fun sections(): CollapsibleSectionsManager = sectionsManager

    /**
     * Registers every group, default collapsed. Both build-dependent groups are decided by the caller
     * rather than read here: CLAUDE.md Rule 14 keeps flavor flags out of shared code, and the caller
     * already holds both answers. The Scheduled group is hidden where the flavor disables scheduled
     * operations; the Wear OS group is not registered at all where the build carries no watch bridge,
     * because a hidden card would otherwise keep writing an expansion state for a group the user can
     * never open.
     */
    fun registerAll(wearAvailable: Boolean, scheduledAvailable: Boolean) {
        register(binding.headerSafety, binding.containerSafety, "operations__safety")
        register(binding.headerCopyMove, binding.containerFileOperations, "operations__file_ops")
        register(binding.headerDestinations, binding.containerDestinations, "operations__destinations")
        register(binding.headerSendCommands, binding.containerSendCommands, "operations__send_commands")
        if (scheduledAvailable) {
            register(binding.headerScheduled, binding.containerScheduled, "operations__scheduled")
        } else {
            binding.headerScheduled.isVisible = false
            binding.containerScheduled.isVisible = false
        }
        register(binding.headerBehaviour, binding.containerBehaviour, "operations__behaviour")
        register(binding.headerCameraPhotos, binding.containerCameraPhotos, "operations__photography")
        register(binding.headerVideoCapture, binding.containerVideoCapture, "operations__video_recording")
        register(binding.headerMicRecording, binding.containerMicRecording, "operations__voice_recorder")
        register(
            binding.headerScreenRecording,
            binding.containerScreenRecording,
            "operations__screen_recording",
        )
        if (wearAvailable) {
            register(binding.headerWear, binding.containerWear, "operations__wear")
        }
        register(
            binding.headerAdditionalPrograms,
            binding.containerAdditionalPrograms,
            "operations__additional_programs",
        )
        register(binding.headerSystemApps, binding.containerSystemApps, "operations__system_apps")
        register(binding.headerScreenGestures, binding.containerScreenGestures, "operations__screen_gestures")
    }

    /**
     * S0780: deep link from the programs-panel "Configure" item and, since S1883, from the Wear
     * companion's own settings route. The extra is consumed so it does not re-fire on rotation.
     */
    fun handleIntentSection(intent: Intent) {
        val sectionId = intent.getStringExtra(SettingsActivity.EXTRA_EXPAND_SECTION) ?: return
        if (!isHandled(sectionId)) {
            return
        }
        intent.removeExtra(SettingsActivity.EXTRA_EXPAND_SECTION)
        ensureExpanded(sectionId)
    }

    /** Expands the named group and scrolls its header to the top of the settings scroll container. */
    fun ensureExpanded(sectionId: String) {
        val header = headerFor(sectionId) ?: return
        if (!header.isVisible) {
            return
        }
        if (!sectionsManager.expandImmediately(header)) {
            header.setExpanded(true, notify = true)
        }
        val target = scrollTargetFor(sectionId, header)
        scheduleScrollToTop(target)
    }

    // Expanding a collapsed card triggers a layout pass on SettingsGroupsGridLayout; wait for the
    // enclosing scroll container to finish laying out before reading the target's top offset, and
    // retry once after layout settles if an async observer or layout transition clamped scrollY.
    private fun scheduleScrollToTop(target: View) {
        val scrollView = findEnclosingScrollContainer(target)
        val layoutHost = scrollView ?: target
        val contentChild = scrollView?.getChildAt(0)
        val attemptScroll = {
            if (target.isAttachedToWindow) {
                scrollDescendantToTop(target)
            }
        }
        val scrollAndFollow = {
            target.post {
                attemptScroll()
                if (contentChild != null) followLayoutChanges(contentChild, attemptScroll)
            }
        }
        if (layoutHost.isLaidOut && !layoutHost.isLayoutRequested) {
            scrollAndFollow()
        } else {
            layoutHost.doOnLayout { scrollAndFollow() }
        }
    }

    // Settings flows fill in the groups above the target after the first scroll, moving it off screen,
    // so the scroll is repeated on each layout change until the settle window closes.
    private fun followLayoutChanges(content: View, attemptScroll: () -> Unit) {
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> content.post { attemptScroll() } }
        content.addOnLayoutChangeListener(listener)
        content.postDelayed({ content.removeOnLayoutChangeListener(listener) }, SCROLL_SETTLE_WINDOW_MS)
    }

    private fun isHandled(sectionId: String): Boolean = headerFor(sectionId) != null

    private fun headerFor(sectionId: String): CollapsibleSectionHeader? = when (sectionId) {
        SettingsActivity.SECTION_ADDITIONAL_PROGRAMS -> binding.headerAdditionalPrograms
        SettingsActivity.SECTION_WEAR -> binding.headerWear
        SettingsActivity.SECTION_INCOMING_LINKS -> binding.headerSystemApps
        else -> null
    }

    // The incoming-link rows sit deep inside System apps, so scrolling to the group header would leave
    // them off screen.
    private fun scrollTargetFor(sectionId: String, header: View): View = when (sectionId) {
        SettingsActivity.SECTION_INCOMING_LINKS -> binding.layoutIncomingLinksSubgroup
        else -> header
    }

    private fun register(header: CollapsibleSectionHeader, container: View, key: String) {
        sectionsManager.register(header, container, key, defaultExpanded = false)
    }

    companion object {
        private const val SCROLL_SETTLE_WINDOW_MS = 1000L

        /**
         * Scrolls the nearest enclosing [NestedScrollView] or [ScrollView] so [target] sits at the top
         * of the viewport. `requestRectangleOnScreen` only scrolls the minimum distance to reveal the
         * header at the bottom edge, hiding the expanded toggles below it.
         */
        internal fun scrollDescendantToTop(target: View): Boolean {
            val scrollView = findEnclosingScrollContainer(target)
            val contentChild = scrollView?.getChildAt(0) as? ViewGroup
            return if (scrollView != null && contentChild != null) {
                scrollView.scrollTo(0, computeTargetTop(contentChild, target))
                true
            } else {
                if (scrollView == null) {
                    target.requestRectangleOnScreen(Rect(0, 0, target.width, target.height), false)
                }
                false
            }
        }

        private fun computeTargetTop(contentChild: ViewGroup, target: View): Int {
            val rect = Rect(0, 0, target.width, target.height)
            contentChild.offsetDescendantRectToMyCoords(target, rect)
            return rect.top.coerceAtLeast(0)
        }

        private fun findEnclosingScrollContainer(view: View): ViewGroup? {
            var current = view.parent
            while (current is ViewGroup) {
                if (current is NestedScrollView || current is ScrollView) {
                    return current
                }
                current = current.parent
            }
            return null
        }
    }
}
