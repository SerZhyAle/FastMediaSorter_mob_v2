package com.sza.fastmediasorter.ui.settings.fragments

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.permissions.PermissionGrantIntentFactory
import com.sza.fastmediasorter.databinding.FragmentPermissionsManagementBinding
import com.sza.fastmediasorter.domain.model.PermissionEntry
import com.sza.fastmediasorter.domain.model.PermissionRow
import com.sza.fastmediasorter.domain.model.PermissionStatus
import com.sza.fastmediasorter.domain.repository.PermissionRegistryRepository
import com.sza.fastmediasorter.domain.repository.PermissionRequestMarkerRepository
import com.sza.fastmediasorter.domain.usecase.BuildPermissionRowsUseCase
import com.sza.fastmediasorter.domain.usecase.CheckPermissionStatusUseCase
import com.sza.fastmediasorter.domain.usecase.PermissionAction
import com.sza.fastmediasorter.domain.usecase.ResolvePermissionActionUseCase
import com.sza.fastmediasorter.ui.common.OverlayFocusTrap
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.common.permissions.PermissionDenialHandler
import com.sza.fastmediasorter.ui.common.permissions.permissionRationale
import com.sza.fastmediasorter.ui.common.widget.StandardToolbar
import com.sza.fastmediasorter.util.focusPositiveButtonByDefault
import com.sza.fastmediasorter.util.showBoundTo
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class PermissionsManagementFragment : Fragment() {

    companion object {
        private const val STATE_GRANT_ALL_IN_PROGRESS = "grant_all_in_progress"
        private const val STATE_SHOWN_SPECIAL_IN_RUN = "shown_special_in_run"
        private const val HELP_SURFACE_ID = "fragment_permissions_management"
    }

    @Inject lateinit var registry: PermissionRegistryRepository

    @Inject lateinit var checkStatus: CheckPermissionStatusUseCase

    @Inject lateinit var buildRows: BuildPermissionRowsUseCase

    @Inject lateinit var resolveAction: ResolvePermissionActionUseCase

    @Inject lateinit var requestMarker: PermissionRequestMarkerRepository

    @Inject lateinit var grantIntentFactory: PermissionGrantIntentFactory

    private lateinit var adapter: PermissionRowAdapter

    private var hiddenSiblings: List<View> = emptyList()

    // True while a "Grant all" run is walking the user through every denied permission. A run is:
    // 1) one requestMultiplePermissions() dialog for the regular permissions, then
    // 2) the special-permission system screens, opened one at a time.
    private var grantAllInProgress = false

    // Special permissions already shown in the current "Grant all" run - so a permission the user
    // declined is not re-opened forever (each return triggers the next one, not the same one).
    private val shownSpecialInRun = mutableSetOf<String>()

    private val requestMultiple = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissionState()
        // After the regular permissions dialog, walk through the denied special permissions.
        launchNextSpecialPermission()
    }

    private val requestSingle = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermissionState()
    }

    // Special permissions (MANAGE_EXTERNAL_STORAGE, MANAGE_MEDIA, etc.) require dedicated system
    // settings screens and cannot be requested via requestMultiplePermissions(). We launch them for
    // result so that returning from the settings screen (via Back or grant) is handled cleanly.
    // On API 34+ the predictive back system can deliver a spurious back event to the underlying
    // Activity when a child Activity launched with plain startActivity() finishes - using
    // ActivityResultLauncher prevents that and gives us a reliable return callback.
    private val specialSettingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { _ ->
            refreshPermissionState()
            if (grantAllInProgress) {
                // Mid "Grant all" run - continue with the next denied special permission. When none
                // remain, launchNextSpecialPermission() ends the run.
                launchNextSpecialPermission()
            }
        }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_permissions_management, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // S2899: The fragment replaces android.R.id.content but the activity's original contentView
        // stays as a non-fragment sibling and remains focusable, so D-pad focus escapes the overlay.
        // Hide the siblings so directional focus search stays inside this fragment.
        hiddenSiblings = OverlayFocusTrap.hideSiblings(view)

        applyWindowInsets(view)

        // Survive config change / process death while a system permission screen is open, so the
        // "Grant all" run resumes from where it left off when specialSettingsLauncher fires.
        savedInstanceState?.let { state ->
            grantAllInProgress = state.getBoolean(STATE_GRANT_ALL_IN_PROGRESS, false)
            state.getStringArrayList(STATE_SHOWN_SPECIAL_IN_RUN)?.let { shownSpecialInRun.addAll(it) }
        }

        adapter = PermissionRowAdapter { entry, status ->
            when (resolveAction(entry, status)) {
                PermissionAction.RequestFromSystem -> requestPermission(entry)
                PermissionAction.OpenSpecialGrantScreen -> explainThenLaunchSpecialGrant(entry)
                // Both a permanent denial and an already granted permission end on the app settings
                // page; the denial is explained by a snackbar first, so the user learns why the
                // system dialog will not come back.
                PermissionAction.OpenAppSettings ->
                    if (status == PermissionStatus.PERMANENTLY_DENIED) {
                        PermissionDenialHandler.handle(this, entry, status)
                    } else {
                        openAppSettings()
                    }
                PermissionAction.None -> Unit
            }
        }

        view.findViewById<RecyclerView>(R.id.rv_permissions).apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = this@PermissionsManagementFragment.adapter
        }

        view.findViewById<Button>(R.id.btn_grant_all).setOnClickListener {
            // Start a fresh "Grant all" run: regular permissions first (one batch dialog), then
            // each denied special permission via its own system screen, one at a time.
            grantAllInProgress = true
            shownSpecialInRun.clear()
            // Exclude special permissions - they require dedicated system settings screens
            // and are silently ignored when passed to requestMultiplePermissions().
            val requestable = registry.getEntries()
                .filterNot { resolveAction.isSpecialGrant(it) }
                .filter { isRequestable(checkStatus(requireContext(), it)) }
            if (requestable.isNotEmpty()) {
                requestable.forEach { requestMarker.markRequested(it.id) }
                // launchNextSpecialPermission() is called in the requestMultiple callback.
                requestMultiple.launch(requestable.map { it.manifestName }.toTypedArray())
            } else {
                // No regular permissions left - open the first pending special permission directly.
                launchNextSpecialPermission()
            }
        }

        view.findViewById<Button>(R.id.btn_open_system_settings).setOnClickListener {
            openAppSettings()
        }

        val toolbar = view.findViewById<StandardToolbar>(R.id.toolbar)
        toolbar.setUpNavigation(requireActivity())
        HelpToolbarEntryManager.install(toolbar, requireActivity(), HELP_SURFACE_ID, UiSurface.SETTINGS)

        refreshPermissionState()

        // S2899: Ensure initial focus is assigned on TV / D-pad when entering the fragment.
        view.post {
            if (isAdded && this.view != null) {
                requestInitialFocus()
            }
        }
    }

    override fun onDestroyView() {
        OverlayFocusTrap.restore(hiddenSiblings)
        hiddenSiblings = emptyList()
        super.onDestroyView()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_GRANT_ALL_IN_PROGRESS, grantAllInProgress)
        outState.putStringArrayList(STATE_SHOWN_SPECIAL_IN_RUN, ArrayList(shownSpecialInRun))
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionState()
        if (activity?.currentFocus == null) {
            requestInitialFocus()
        }
    }

    private fun requestInitialFocus() {
        val root = view ?: return
        val grantAllBtn = root.findViewById<Button>(R.id.btn_grant_all)
        val openSettingsBtn = root.findViewById<Button>(R.id.btn_open_system_settings)
        val toolbar = root.findViewById<StandardToolbar>(R.id.toolbar)
        val target = when {
            grantAllBtn?.isVisible == true -> grantAllBtn
            openSettingsBtn?.isVisible == true -> openSettingsBtn
            else -> toolbar
        }
        target?.requestFocus()
    }

    /**
     * One walk of the registry per refresh: the rows already carry each shown entry's status, so the
     * Grant-all button re-checks only an entry the grouping left out of the list.
     */
    private fun refreshPermissionState() {
        val context = requireContext()
        val entries = registry.getEntries()
        val rows = buildRows(entries, context)
        adapter.refresh(rows)
        val shown = rows.filterIsInstance<PermissionRow.Entry>().associate { it.entry.id to it.status }
        val hasPending = entries.any { isRequestable(shown[it.id] ?: checkStatus(context, it)) }
        view?.findViewById<Button>(R.id.btn_grant_all)?.visibility = if (hasPending) View.VISIBLE else View.GONE
    }

    /**
     * A grant-all run can still change something only while the system would show a request. The same
     * predicate drives the batch contents and the button's visibility, so the button never promises a
     * run that would do nothing.
     */
    private fun isRequestable(status: PermissionStatus): Boolean =
        status == PermissionStatus.NOT_YET_REQUESTED || status == PermissionStatus.DENIED

    private fun requestPermission(entry: PermissionEntry) {
        requestMarker.markRequested(entry.id)
        requestSingle.launch(entry.manifestName)
    }

    /**
     * Advances a "Grant all" run: opens the system settings screen for the next still-denied
     * special permission that has not been shown yet in this run. When none remain, the run ends.
     */
    private fun launchNextSpecialPermission() {
        val entry = registry.getEntries()
            .filter { resolveAction.isSpecialGrant(it) }
            .filter { it.manifestName !in shownSpecialInRun }
            .firstOrNull { checkStatus(requireContext(), it) == PermissionStatus.DENIED }
        if (entry != null) {
            shownSpecialInRun += entry.manifestName
            explainThenLaunchSpecialGrant(entry, onDeclined = ::launchNextSpecialPermission)
        } else {
            Timber.d(
                "PermissionsManagement: grant-all run finished (shown ${shownSpecialInRun.size} special permissions)"
            )
            grantAllInProgress = false
            shownSpecialInRun.clear()
        }
    }

    /**
     * S4008: a system settings screen never says why this app wants the grant, so the registry's own
     * paragraph comes first. A declined explanation hands over to [onDeclined], which lets a Grant-all
     * run move on to the next permission instead of stalling. Only a cancel counts as declining: the
     * dismiss that follows a destroyed view must not open the next screen.
     */
    private fun explainThenLaunchSpecialGrant(entry: PermissionEntry, onDeclined: () -> Unit = {}) {
        if (entry.rationaleRes == null) {
            launchSpecialGrantSettings(entry)
            return
        }
        val context = requireContext()
        val negativeLabel = if (grantAllInProgress) R.string.welcome_skip else R.string.cancel
        MaterialAlertDialogBuilder(context)
            .setTitle(entry.titleRes)
            .setMessage(context.permissionRationale(entry.manifestName))
            .setPositiveButton(R.string.grant_permission) { _, _ -> launchSpecialGrantSettings(entry) }
            .setNegativeButton(negativeLabel) { _, _ -> onDeclined() }
            .setOnCancelListener { onDeclined() }
            .showBoundTo(viewLifecycleOwner)
            ?.focusPositiveButtonByDefault()
    }

    private fun launchSpecialGrantSettings(entry: PermissionEntry) {
        val target = grantIntentFactory.grantIntent(entry)
        try {
            specialSettingsLauncher.launch(target)
        } catch (e: ActivityNotFoundException) {
            // Some ROMs / emulators do not provide an activity for this intent action.
            Timber.e(e, "launchSpecialGrantSettings: no activity for ${target.action}, falling back to app settings")
            specialSettingsLauncher.launch(grantIntentFactory.appDetailsIntent())
        }
    }

    private fun openAppSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", requireContext().packageName, null)
            }
        )
    }

    private fun applyWindowInsets(view: View) {
        val viewBinding = FragmentPermissionsManagementBinding.bind(view)
        val toolbarContainer = viewBinding.toolbarContainer
        val rvPermissions = viewBinding.rvPermissions
        val baseRootBottom = view.paddingBottom
        val baseToolbarLeft = toolbarContainer.paddingLeft
        val baseToolbarRight = toolbarContainer.paddingRight
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            toolbarContainer.updatePadding(
                left = baseToolbarLeft + bars.left,
                top = bars.top,
                right = baseToolbarRight + bars.right
            )
            rvPermissions.updatePadding(left = bars.left, right = bars.right)
            // The root, not the list: list padding lets rows scroll under the gesture handle.
            view.updatePadding(bottom = baseRootBottom + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }
}
