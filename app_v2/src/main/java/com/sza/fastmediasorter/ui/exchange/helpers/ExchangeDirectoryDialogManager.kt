package com.sza.fastmediasorter.ui.exchange.helpers

import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.Window
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogExchangeDirectoryBinding
import com.sza.fastmediasorter.ui.browse.BrowseActivity
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.exchange.ExchangeDirectoryState
import com.sza.fastmediasorter.ui.exchange.ExchangeDirectoryViewModel
import com.sza.fastmediasorter.ui.exchange.MyDevicesActivity
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.matchSystemBarIconsToBackground

/**
 * Full-screen "From my devices" dialog of the add-resource wizard. A completed batch returns to the resource list;
 * failed or skipped attachments keep the directory open so the user can retry.
 */
class ExchangeDirectoryDialogManager(
    private val activity: AppCompatActivity,
    private val viewModel: ExchangeDirectoryViewModel,
    private val onAttachmentsCompleted: (List<Long>) -> Unit = { activity.finish() },
    private val onPartialResourcesCreated: (List<Long>) -> Unit = {},
    private val onOpenResource: (Long) -> Unit = { resourceId ->
        activity.startActivity(BrowseActivity.createIntent(activity, resourceId, skipAvailabilityCheck = true))
    },
) {

    private var dialog: AppCompatDialog? = null
    private var binding: DialogExchangeDirectoryBinding? = null
    private var directoryAdapter: ExchangeDirectoryAdapter? = null
    private val pinPrompt = ExchangePinPromptManager(activity, viewModel::submitPin, viewModel::skipPin)

    init {
        activity.collectOnLifecycle(viewModel.state, block = ::render)
        activity.collectOnLifecycle(viewModel.pinPrompt, block = pinPrompt::render)
        activity.collectOnLifecycle(viewModel.attachmentsCompleted) { createdResourceIds ->
            dialog?.dismiss()
            onAttachmentsCompleted(createdResourceIds)
        }
        activity.collectOnLifecycle(viewModel.messages) { message ->
            Toast.makeText(activity, MyDevicesDialogManager.resolve(activity, message), Toast.LENGTH_LONG).show()
        }
    }

    fun show() {
        if (dialog != null) return
        val view = DialogExchangeDirectoryBinding.inflate(LayoutInflater.from(activity))
        view.root.applySystemBarInsetPadding()
        view.rvExchangeDirectory.layoutManager = LinearLayoutManager(activity)
        view.rvExchangeDirectory.adapter = ExchangeDirectoryAdapter(
            onToggle = viewModel::toggle,
            onPinNeeded = viewModel::askPin,
            onOpenResource = onOpenResource,
            driveChannelOn = viewModel.driveChannelOn.value,
            onToggleSource = viewModel::toggleSourceExpanded,
        ).also { directoryAdapter = it }
        view.btnExchangeDirectoryBack.setOnClickListener { dialog?.dismiss() }
        view.btnExchangeDirectoryMyDevices.setOnClickListener { MyDevicesActivity.start(activity) }
        view.btnExchangeDirectoryConnect.setOnClickListener { viewModel.attachSelected() }
        binding = view
        val created = AppCompatDialog(activity, R.style.ThemeOverlay_FastMediaSorter_Dialog_FullScreen).apply {
            supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(view.root)
            setOnDismissListener {
                val pendingIds = viewModel.consumePendingCreatedResourceIds()
                dialog = null
                binding = null
                directoryAdapter = null
                viewModel.close()
                if (pendingIds.isNotEmpty()) {
                    onPartialResourcesCreated(pendingIds)
                }
            }
        }
        val shown = created.showBoundTo(activity)
        if (shown == null) {
            binding = null
            directoryAdapter = null
            return
        }
        dialog = shown
        shown.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // Full-screen dialog windows do not inherit the host activity's system-bar icon shade.
            matchSystemBarIconsToBackground(com.google.android.material.R.attr.colorSurface)
        }
        DialogKeyboardDelegate.applyTo(
            dialog = shown,
            onHelp = null,
            helpSurfaceId = "dialog_exchange_directory",
            onConfirm = {
                val loaded = viewModel.state.value as? ExchangeDirectoryState.Loaded
                if (loaded != null && loaded.selectedCount > 0) {
                    viewModel.attachSelected()
                }
            },
        )
        viewModel.open()
    }

    private fun render(state: ExchangeDirectoryState) {
        val view = binding ?: return
        val loaded = state as? ExchangeDirectoryState.Loaded
        val statusText = when {
            loaded == null -> activity.getString(R.string.exchange_devices_list_loading)
            loaded.unreachableServerNames.isNotEmpty() -> activity.getString(
                R.string.exchange_directory_servers_unreachable_named,
                loaded.unreachableServerNames.joinToString(", "),
            )
            loaded.unreachable > 0 -> activity.getString(R.string.exchange_directory_some_unreachable)
            loaded.awaitingSealRefresh -> activity.getString(R.string.exchange_directory_waiting_keys)
            loaded.pending -> activity.getString(R.string.exchange_devices_list_loading)
            loaded.rows.isEmpty() -> activity.getString(R.string.exchange_directory_empty)
            else -> null
        }
        view.textExchangeDirectoryStatus.isVisible = statusText != null
        statusText?.let(view.textExchangeDirectoryStatus::setText)
        directoryAdapter?.submitList(loaded?.rows.orEmpty())
        val selectedCount = loaded?.selectedCount ?: 0
        val canConnect = loaded?.anyAttachable == true && selectedCount > 0
        view.btnExchangeDirectoryConnect.isVisible = canConnect
        view.btnExchangeDirectoryConnect.isEnabled = canConnect
        if (canConnect) {
            view.btnExchangeDirectoryConnect.text = activity.resources.getQuantityString(
                R.plurals.exchange_directory_connect_count,
                selectedCount,
                selectedCount,
            )
        }
    }
}
