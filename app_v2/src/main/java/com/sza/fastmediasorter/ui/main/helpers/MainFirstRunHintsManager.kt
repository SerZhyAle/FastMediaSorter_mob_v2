package com.sza.fastmediasorter.ui.main.helpers

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.core.orientation.isShortLandscape
import com.sza.fastmediasorter.core.util.UriPathResolver
import com.sza.fastmediasorter.databinding.ViewMainFirstRunHintsBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.utils.setOnClickListenerDebounced
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Shows the main screen's first-run hints (S4860): a first-step card with an Add button, a legend naming
 * the Quick Sort destination marker and the media-type letter legend under the list.
 *
 * All three retire together and latch off in preferences the first time a user-added resource is seen, so
 * deleting that resource later does not bring them back (owner decision Q3 for the card: "then never
 * again"; S5248 put both legends under the same rule after the owner kept seeing them).
 *
 * @param showMediaTypeLegend draws the letter legend for the given rows; an empty list hides it.
 */
class MainFirstRunHintsManager(
    private val activity: AppCompatActivity,
    private val hints: ViewMainFirstRunHintsBinding,
    private val onAddResource: () -> Unit,
    private val showMediaTypeLegend: (List<MediaResource>) -> Unit,
    private val ioDispatcher: CoroutineDispatcher,
    private val onFirstStepHintShown: (() -> Unit)? = null,
) {

    // Read on the IO dispatcher only: opening the preferences and resolving the Downloads path touch the disk.
    private val prefs by lazy { activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val downloadsPath: String by lazy {
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
    }

    private var retirementAnswer: Job? = null
    private var firstStepFocusNotified = false

    // What the hints were last drawn for, so a rotation can redraw them without asking the disk again.
    private var shownFor: List<MediaResource> = emptyList()

    fun setup() {
        hints.btnFirstStepAdd.setOnClickListenerDebounced { onAddResource() }
    }

    fun render(resources: List<MediaResource>, isTableShowing: Boolean) {
        retirementAnswer?.cancel()
        // An empty list already shows the empty-state Add prompt; a second invitation would repeat it.
        if (isTableShowing || !MainFirstRunHintsPolicy.hasAnyResource(resources)) {
            showHintsFor(emptyList())
            return
        }
        // The hints keep their current state until the answer arrives, so a re-render does not blink them.
        retirementAnswer = activity.lifecycleScope.launch {
            val retired = withContext(ioDispatcher) { areHintsRetired(resources) }
            showHintsFor(if (retired) emptyList() else resources)
        }
    }

    /** S5331: the legends depend on the window height, which a rotation just changed. */
    fun onConfigurationChanged() = showHintsFor(shownFor)

    private fun showHintsFor(resources: List<MediaResource>) {
        shownFor = resources
        val showFirstStep = MainFirstRunHintsPolicy.hasAnyResource(resources)
        hints.cardFirstStepHint.isVisible = showFirstStep
        if (showFirstStep && !firstStepFocusNotified) {
            firstStepFocusNotified = true
            onFirstStepHintShown?.invoke()
        }
        // S5331: in a short landscape both legends are dropped so two rows of the list stay visible; the
        // first-step card stays because it carries the Add action.
        val legendsFit = !activity.resources.configuration.isShortLandscape()
        hints.tvDestinationLegend.isVisible = legendsFit && MainFirstRunHintsPolicy.showDestinationLegend(resources)
        showMediaTypeLegend(if (legendsFit) resources else emptyList())
    }

    private fun areHintsRetired(resources: List<MediaResource>): Boolean {
        if (prefs.getBoolean(KEY_FIRST_STEP_DONE, false)) return true
        val userAdded = MainFirstRunHintsPolicy.hasUserAddedResource(resources, downloadsPath, ::resolvePath)
        if (userAdded) {
            prefs.edit { putBoolean(KEY_FIRST_STEP_DONE, true) }
            Timber.i("MainFirstRunHintsManager: first user-added resource seen, first-run hints retired")
        }
        return userAdded
    }

    private fun resolvePath(path: String): String? = UriPathResolver.getPath(activity, Uri.parse(path))

    private companion object {
        const val PREFS_NAME = "fms_prefs"
        const val KEY_FIRST_STEP_DONE = "main_first_step_hint_done"
    }
}
