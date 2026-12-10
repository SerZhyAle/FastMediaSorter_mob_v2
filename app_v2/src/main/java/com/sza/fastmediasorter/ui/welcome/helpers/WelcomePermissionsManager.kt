package com.sza.fastmediasorter.ui.welcome.helpers

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.permissions.PermissionGrantIntentFactory
import com.sza.fastmediasorter.databinding.PageWelcomePermissionsBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.PermissionEntry
import com.sza.fastmediasorter.domain.model.PermissionStatus
import com.sza.fastmediasorter.domain.repository.PermissionRegistryRepository
import com.sza.fastmediasorter.domain.repository.PermissionRequestMarkerRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.BuildPermissionRowsUseCase
import com.sza.fastmediasorter.domain.usecase.CheckPermissionStatusUseCase
import com.sza.fastmediasorter.domain.usecase.FilterWelcomePermissionsUseCase
import com.sza.fastmediasorter.domain.usecase.PermissionAction
import com.sza.fastmediasorter.domain.usecase.ResolvePermissionActionUseCase
import com.sza.fastmediasorter.domain.usecase.WelcomePermissionContext
import com.sza.fastmediasorter.ui.common.permissions.PermissionDenialHandler
import com.sza.fastmediasorter.ui.common.permissions.permissionRationale
import com.sza.fastmediasorter.ui.settings.fragments.PermissionRowAdapter
import com.sza.fastmediasorter.util.focusPositiveButtonByDefault
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Owns the welcome permissions page (S0402, narrowed by S5306): starts from the build's welcome
 * permission set and filters optional rows by the user's wizard choices and device hardware via
 * [FilterWelcomePermissionsUseCase]. Runs the grant-all flow in required-media-first order (required
 * runtime batch -> optional runtime batch -> special-permission screens) via Activity-registered
 * ActivityResult launchers.
 *
 * Field-injected into WelcomeActivity (Hilt deps) then [attach]ed to the Activity so it can own the
 * launchers; the grant-all run state survives recreation through [onSaveInstanceState]/[onRestoreInstanceState].
 */
class WelcomePermissionsManager @Inject constructor(
    private val registry: PermissionRegistryRepository,
    private val checkStatus: CheckPermissionStatusUseCase,
    private val resolveAction: ResolvePermissionActionUseCase,
    private val buildRows: BuildPermissionRowsUseCase,
    private val requestMarker: PermissionRequestMarkerRepository,
    private val grantIntentFactory: PermissionGrantIntentFactory,
    private val settingsRepository: SettingsRepository,
    private val filterWelcomePermissions: FilterWelcomePermissionsUseCase,
) {

    private var activity: FragmentActivity? = null
    private var binding: PageWelcomePermissionsBinding? = null
    private var contextProvider: ((AppSettings) -> WelcomePermissionContext)? = null
    private val adapter = PermissionRowAdapter { entry, status -> onRowAction(entry, status) }

    // Full permission set this build can request (SDK + flavor filtered); resolved once in attach().
    private var allWelcomeEntries: List<PermissionEntry> = emptyList()

    // Subset currently shown on page 5 and walked by Grant All (narrowed by wizard state).
    private var activeEntries: List<PermissionEntry> = emptyList()
    private var latestSettings: AppSettings? = null
    private var restoredActiveEntryIds: List<String>? = null

    private var requestMultiple: ActivityResultLauncher<Array<String>>? = null
    private var requestSingle: ActivityResultLauncher<String>? = null
    private var specialSettingsLauncher: ActivityResultLauncher<Intent>? = null

    // True while a "Grant all" run is walking the user through denied permissions: required runtime
    // batch, then optional runtime batch, then special-permission system screens one at a time.
    private var grantAllInProgress = false
    private var grantAllStage = STAGE_IDLE
    private var grantAllIncludeAllTools = false

    // Special permissions already shown in the current run, so a declined permission is not re-opened
    // forever (each return triggers the next one, not the same one).
    private val shownSpecialInRun = mutableSetOf<String>()

    // Invoked once when a grant-all run finishes (after the last special-permission screen returns).
    // Lets the enable-all orchestrator chain the default-player stage onto the permissions stage.
    private var grantAllOnComplete: (() -> Unit)? = null
    private var pendingGrantAllFocus = false

    /** Wire the manager to its host Activity (owns the ActivityResult launchers). */
    fun attach(
        activity: FragmentActivity,
        contextProvider: (AppSettings) -> WelcomePermissionContext,
    ) {
        this.activity = activity
        this.contextProvider = contextProvider
        // Resolve the build's welcome entries and restore the active subset BEFORE registering
        // ActivityResult launchers: recreation mid-run may redeliver a result synchronously (S0910).
        allWelcomeEntries = registry.getWelcomeEntries()
        val restoredIds = restoredActiveEntryIds
        activeEntries = if (restoredIds != null) {
            val idSet = restoredIds.toSet()
            allWelcomeEntries.filter { it.id in idSet }
        } else {
            allWelcomeEntries.filterNot { it.optional }
        }
        restoredActiveEntryIds = null

        val registryHost = activity.activityResultRegistry

        requestMultiple = registryHost.register(
            KEY_REQUEST_MULTIPLE,
            ActivityResultContracts.RequestMultiplePermissions(),
        ) {
            refreshRows()
            if (!grantAllInProgress) return@register
            when (grantAllStage) {
                STAGE_REQUIRED_RUNTIME -> launchOptionalRuntimeBatch()
                else -> launchNextSpecialPermission()
            }
        }

        requestSingle = registryHost.register(
            KEY_REQUEST_SINGLE,
            ActivityResultContracts.RequestPermission(),
        ) {
            refreshRows()
        }

        // Special permissions require dedicated system settings screens and cannot be requested via
        // requestMultiplePermissions(). Launching for result gives a reliable return callback and, on
        // API 34+, avoids the predictive-back system delivering a spurious back event to this Activity.
        specialSettingsLauncher = registryHost.register(
            KEY_SPECIAL_SETTINGS,
            ActivityResultContracts.StartActivityForResult(),
        ) {
            refreshRows()
            if (grantAllInProgress) {
                // Mid-run: continue with the next denied special permission. When none remain,
                // launchNextSpecialPermission() ends the run.
                launchNextSpecialPermission()
            }
        }

        // Refresh statuses whenever the page returns to the foreground (returning from a system
        // settings screen, or the user toggling a permission in OS settings), mirroring the Settings
        // fragment's onResume refresh.
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                refreshRows()
            }
        })

        activity.collectOnLifecycle(settingsRepository.getSettings()) { settings ->
            latestSettings = settings
            if (!grantAllInProgress) {
                applyFilteredEntries(settings)
            }
        }

        refreshRows()
    }

    /** Re-filter active rows after an in-memory wizard pick (profile or primary window) changed. */
    fun refreshForCurrentWizardState() {
        if (grantAllInProgress) return
        val cached = latestSettings
        if (cached != null) {
            applyFilteredEntries(cached)
        } else {
            activity?.lifecycleScope?.launch {
                val settings = settingsRepository.getSettings().first()
                latestSettings = settings
                if (!grantAllInProgress) {
                    applyFilteredEntries(settings)
                }
            }
        }
    }

    private fun applyFilteredEntries(settings: AppSettings, includeAllTools: Boolean = false) {
        val provider = contextProvider ?: return
        val context = provider(settings).copy(isEnableAllFlow = includeAllTools)
        activeEntries = filterWelcomePermissions(allWelcomeEntries, context)
        refreshRows()
    }

    /** Render the adaptive permission rows + grant-all affordance into the page. */
    fun bind(binding: PageWelcomePermissionsBinding) {
        this.binding = binding
        binding.rvPermissions.apply {
            layoutManager = LinearLayoutManager(binding.root.context)
            adapter = this@WelcomePermissionsManager.adapter
        }
        binding.btnGrantAll.setOnClickListener { runGrantAll {} }
        binding.btnOpenSettings.setOnClickListener { openAppSettings() }
        refreshRows()
    }

    fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_GRANT_ALL_IN_PROGRESS, grantAllInProgress)
        outState.putInt(STATE_GRANT_ALL_STAGE, grantAllStage)
        outState.putBoolean(STATE_GRANT_ALL_INCLUDE_ALL_TOOLS, grantAllIncludeAllTools)
        outState.putStringArrayList(STATE_SHOWN_SPECIAL_IN_RUN, ArrayList(shownSpecialInRun))
        outState.putStringArrayList(STATE_ACTIVE_ENTRY_IDS, ArrayList(activeEntries.map { it.id }))
    }

    fun onRestoreInstanceState(state: Bundle?) {
        state ?: return
        grantAllInProgress = state.getBoolean(STATE_GRANT_ALL_IN_PROGRESS, false)
        grantAllStage = state.getInt(STATE_GRANT_ALL_STAGE, STAGE_IDLE)
        grantAllIncludeAllTools = state.getBoolean(STATE_GRANT_ALL_INCLUDE_ALL_TOOLS, false)
        state.getStringArrayList(STATE_SHOWN_SPECIAL_IN_RUN)?.let {
            shownSpecialInRun.clear()
            shownSpecialInRun.addAll(it)
        }
        restoredActiveEntryIds = state.getStringArrayList(STATE_ACTIVE_ENTRY_IDS)
    }

    private fun onRowAction(entry: PermissionEntry, status: PermissionStatus) {
        val act = activity ?: return
        when (resolveAction(entry, status)) {
            PermissionAction.RequestFromSystem -> {
                requestMarker.markRequested(entry.id)
                requestSingle?.launch(entry.manifestName)
            }
            PermissionAction.OpenSpecialGrantScreen -> explainThenLaunchSpecialGrant(entry)
            // Both a permanent denial and an already granted permission end on the app settings page;
            // the denial is explained by a snackbar first, so the user learns why the system dialog
            // will not come back.
            PermissionAction.OpenAppSettings ->
                if (status == PermissionStatus.PERMANENTLY_DENIED) {
                    PermissionDenialHandler.handle(act, entry, status)
                } else {
                    openAppSettings()
                }
            PermissionAction.None -> Unit
        }
    }

    /** Focus the Grant All CTA when visible, deferring until [bind]/[refreshRows] if not yet bound. */
    fun requestGrantAllFocus(): Boolean {
        val button = binding?.btnGrantAll
        if (button != null && button.visibility == View.VISIBLE) {
            pendingGrantAllFocus = false
            return button.requestFocus()
        }
        pendingGrantAllFocus = true
        return false
    }

    /** Public entry: run grant-all, then invoke [onComplete] once the run finishes (callable by the
     *  enable-all orchestrator to chain onto the next stage). The page button passes an empty callback. */
    fun runGrantAll(includeAllTools: Boolean = false, onComplete: () -> Unit) {
        grantAllOnComplete = onComplete
        grantAllIncludeAllTools = includeAllTools
        startGrantAllRun()
    }

    /** Re-wire the grant-all completion callback after this manager was re-created (rotation/process
     *  death, S0910) mid-run - [grantAllOnComplete] is a transient field and does not survive
     *  recreation, so a caller resuming an in-progress run must restore it explicitly. No-op when no
     *  run is in progress, so a caller cannot accidentally arm a callback for a run that never starts. */
    fun reattachGrantAllCallback(onComplete: () -> Unit) {
        if (grantAllInProgress) {
            grantAllOnComplete = onComplete
        }
    }

    private fun startGrantAllRun() {
        val act = activity ?: return
        act.lifecycleScope.launch {
            val settings = settingsRepository.getSettings().first()
            latestSettings = settings
            applyFilteredEntries(settings, includeAllTools = grantAllIncludeAllTools)
            // Start a fresh run: required media permissions first, then optional runtime permissions,
            // then each denied special permission via its own system screen, one at a time.
            grantAllInProgress = true
            shownSpecialInRun.clear()
            launchRequiredRuntimeBatch()
        }
    }

    private fun launchRequiredRuntimeBatch() {
        val act = activity ?: return
        val requestable = activeEntries
            .filter { !it.optional && !resolveAction.isSpecialGrant(it) }
            .filter { isRequestable(checkStatus(act, it)) }
        if (requestable.isNotEmpty()) {
            grantAllStage = STAGE_REQUIRED_RUNTIME
            requestable.forEach { requestMarker.markRequested(it.id) }
            requestMultiple?.launch(requestable.map { it.manifestName }.toTypedArray())
        } else {
            launchOptionalRuntimeBatch()
        }
    }

    private fun launchOptionalRuntimeBatch() {
        val act = activity ?: return
        val requestable = activeEntries
            .filter { it.optional && !resolveAction.isSpecialGrant(it) }
            .filter { isRequestable(checkStatus(act, it)) }
        if (requestable.isNotEmpty()) {
            grantAllStage = STAGE_OPTIONAL_RUNTIME
            requestable.forEach { requestMarker.markRequested(it.id) }
            requestMultiple?.launch(requestable.map { it.manifestName }.toTypedArray())
        } else {
            launchNextSpecialPermission()
        }
    }

    /**
     * Advances a "Grant all" run: opens the system settings screen for the next still-denied special
     * permission not yet shown in this run. When none remain, the run ends.
     */
    private fun launchNextSpecialPermission() {
        val act = activity ?: return
        grantAllStage = STAGE_SPECIAL
        val entry = activeEntries
            .filter { resolveAction.isSpecialGrant(it) }
            .sortedBy { it.optional }
            .filter { it.manifestName !in shownSpecialInRun }
            .firstOrNull { checkStatus(act, it) == PermissionStatus.DENIED }
        if (entry != null) {
            shownSpecialInRun += entry.manifestName
            explainThenLaunchSpecialGrant(entry, onDeclined = ::launchNextSpecialPermission)
        } else {
            Timber.i("WelcomePermissions: grant-all run finished (shown ${shownSpecialInRun.size} special permissions)")
            grantAllInProgress = false
            grantAllStage = STAGE_IDLE
            val wasEnableAll = grantAllIncludeAllTools
            grantAllIncludeAllTools = false
            shownSpecialInRun.clear()
            if (wasEnableAll) {
                latestSettings?.let { applyFilteredEntries(it, includeAllTools = false) }
            }
            grantAllOnComplete?.invoke()
            grantAllOnComplete = null
        }
    }

    /**
     * S4008: a system settings screen never says why this app wants the grant, so the registry's own
     * paragraph comes first. A declined explanation hands over to [onDeclined], which lets a Grant-all
     * run move on to the next permission and still reach its completion callback. Only a cancel counts
     * as declining: the dismiss that follows a destroyed host must not open the next screen.
     */
    private fun explainThenLaunchSpecialGrant(entry: PermissionEntry, onDeclined: () -> Unit = {}) {
        val act = activity ?: return
        if (entry.rationaleRes == null) {
            launchSpecialGrantSettings(entry)
            return
        }
        val negativeLabel = if (grantAllInProgress) R.string.welcome_skip else R.string.cancel
        MaterialAlertDialogBuilder(act)
            .setTitle(entry.titleRes)
            .setMessage(act.permissionRationale(entry.manifestName))
            .setPositiveButton(R.string.grant_permission) { _, _ -> launchSpecialGrantSettings(entry) }
            .setNegativeButton(negativeLabel) { _, _ -> onDeclined() }
            .setOnCancelListener { onDeclined() }
            .showBoundToHost(act)
            ?.focusPositiveButtonByDefault()
    }

    private fun launchSpecialGrantSettings(entry: PermissionEntry) {
        val launcher = specialSettingsLauncher ?: return
        val target = grantIntentFactory.grantIntent(entry)
        try {
            launcher.launch(target)
        } catch (e: ActivityNotFoundException) {
            // Some ROMs / emulators do not provide an activity for this intent action.
            Timber.w(e, "No activity for ${target.action}, falling back to app settings")
            launcher.launch(grantIntentFactory.appDetailsIntent())
        }
    }

    private fun openAppSettings() {
        val act = activity ?: return
        act.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", act.packageName, null)
        })
    }

    /** Rebuild the rows from the cached adaptive set and update the grant-all CTA visibility. */
    private fun refreshRows() {
        val act = activity ?: return
        adapter.refresh(buildRows(activeEntries, act))
        val hasPending = activeEntries.any { isRequestable(checkStatus(act, it)) }
        binding?.btnGrantAll?.visibility = if (hasPending) View.VISIBLE else View.GONE
        if (pendingGrantAllFocus && hasPending) {
            binding?.btnGrantAll?.let { btn ->
                pendingGrantAllFocus = false
                btn.post { if (btn.visibility == View.VISIBLE) btn.requestFocus() }
            }
        }
    }

    /**
     * A grant-all run can still change something only while the system would show a request. The same
     * predicate drives the batch contents and the CTA's visibility, so the button never promises a run
     * that would do nothing.
     */
    private fun isRequestable(status: PermissionStatus): Boolean =
        status == PermissionStatus.NOT_YET_REQUESTED || status == PermissionStatus.DENIED

    companion object {
        private const val STAGE_IDLE = 0
        private const val STAGE_REQUIRED_RUNTIME = 1
        private const val STAGE_OPTIONAL_RUNTIME = 2
        private const val STAGE_SPECIAL = 3

        private const val STATE_GRANT_ALL_IN_PROGRESS = "welcome_perm_grant_all_in_progress"
        private const val STATE_GRANT_ALL_STAGE = "welcome_perm_grant_all_stage"
        private const val STATE_GRANT_ALL_INCLUDE_ALL_TOOLS = "welcome_perm_grant_all_include_all_tools"
        private const val STATE_SHOWN_SPECIAL_IN_RUN = "welcome_perm_shown_special_in_run"
        private const val STATE_ACTIVE_ENTRY_IDS = "welcome_perm_active_entry_ids"

        // Stable ActivityResult keys so launchers survive recreation without auto-unregister timing
        // issues (the manager is field-injected into the Activity, not a lifecycle-owning component).
        private const val KEY_REQUEST_MULTIPLE = "welcome_perm_request_multiple"
        private const val KEY_REQUEST_SINGLE = "welcome_perm_request_single"
        private const val KEY_SPECIAL_SETTINGS = "welcome_perm_special_settings"
    }
}
