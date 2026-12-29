package com.sza.fastmediasorter.ui.delivery

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.FragmentExtensionsManagerBinding
import com.sza.fastmediasorter.databinding.ItemExtensionBinding
import com.sza.fastmediasorter.databinding.ItemExtensionSectionHeaderBinding
import com.sza.fastmediasorter.domain.delivery.ExtensionItem
import com.sza.fastmediasorter.domain.delivery.ExtensionSection
import com.sza.fastmediasorter.domain.delivery.ExtensionStatus
import com.sza.fastmediasorter.ui.common.OverlayFocusTrap
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.matchStatusBarIconsToHeader
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Fragment displaying the Extensions Manager settings screen (S0386 Phase 08, grouped in Phase 11).
 * Lists all modules and language data packs under Translation &amp; OCR / Media Playback section headers,
 * showing statuses, sizes, and download/uninstall actions.
 */
@AndroidEntryPoint
class ExtensionsManagerFragment : Fragment() {

    companion object {
        const val TAG = "ExtensionsManagerFragment"
        private const val HELP_SURFACE_ID = "fragment_extensions_manager"
    }

    private var _binding: FragmentExtensionsManagerBinding? = null
    private val binding get() = _binding!!

    private val viewModel: ExtensionsManagerViewModel by viewModels()

    private var hiddenSiblings: List<View> = emptyList()

    // The host window keeps its own shade (the Welcome wizard has page colours, not the Primary header),
    // so the overlay puts back what it found.
    private var hostLightStatusBars: Boolean? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentExtensionsManagerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // S2899: Hide the activity's underlying content so D-pad focus cannot escape the overlay.
        hiddenSiblings = OverlayFocusTrap.hideSiblings(view)

        applyWindowInsets()
        activity?.window?.let { window ->
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            hostLightStatusBars = controller.isAppearanceLightStatusBars
            window.matchStatusBarIconsToHeader()
        }

        binding.btnBack.setOnClickListener {
            parentFragmentManager.popBackStack()
        }

        binding.btnHelp.setOnClickListener {
            HelpOpenManager.open(requireActivity(), HELP_SURFACE_ID, UiSurface.SETTINGS)
        }
        binding.btnInstallAll.setOnClickListener { viewModel.installAll() }
        binding.btnUninstallAll.setOnClickListener { confirmUninstallAll() }

        val adapter = ExtensionsAdapter(
            lifecycleOwner = viewLifecycleOwner,
            onDownloadClick = { viewModel.download(it) },
            onCancelClick = { viewModel.cancelDownload(it) },
            onUninstallClick = { confirmUninstall(it) }
        )

        binding.recyclerExtensions.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerExtensions.adapter = adapter

        collectOnLifecycle(viewModel.extensions) { adapter.submitList(buildRows(it)) }

        // S2899: Ensure initial focus on TV / D-pad
        view.post {
            if (isAdded && _binding != null) {
                requestInitialFocus()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (activity?.currentFocus == null) {
            requestInitialFocus()
        }
    }

    private fun requestInitialFocus() {
        val binding = _binding ?: return
        val target = if (binding.btnInstallAll.isVisible) binding.btnInstallAll else binding.btnBack
        target.requestFocus()
    }

    // Edge-to-edge safety (CLAUDE.md Rule 17): the header keeps its colored background under the status
    // bar but pads its content below it, and the footer button bar pads above the navigation bar, so
    // neither the title nor the bulk-action buttons sit under system bars / display cutout (Android 16).
    private fun applyWindowInsets() {
        // Base paddings declared in XML, captured once so repeated inset dispatches add the system-bar
        // offset on top of the design padding instead of accumulating or discarding it.
        val appBar = binding.appBar
        val baseAppBarLeft = appBar.paddingLeft
        val baseAppBarRight = appBar.paddingRight
        val footer = binding.footerActions
        val baseFooterLeft = footer.paddingLeft
        val baseFooterRight = footer.paddingRight
        val baseFooterBottom = footer.paddingBottom
        val description = binding.tvDescription
        val baseDescriptionLeft = description.paddingLeft
        val baseDescriptionRight = description.paddingRight
        val list = binding.recyclerExtensions
        val baseListLeft = list.paddingLeft
        val baseListRight = list.paddingRight
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            appBar.updatePadding(
                left = baseAppBarLeft + bars.left,
                top = bars.top,
                right = baseAppBarRight + bars.right
            )
            description.updatePadding(
                left = baseDescriptionLeft + bars.left,
                right = baseDescriptionRight + bars.right
            )
            list.updatePadding(
                left = baseListLeft + bars.left,
                right = baseListRight + bars.right
            )
            footer.updatePadding(
                left = baseFooterLeft + bars.left,
                right = baseFooterRight + bars.right,
                bottom = baseFooterBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    // Inserts a section header before the first item whose header title differs from the previous row's.
    // Items arrive already ordered by section from the inventory, and OCR + Translation map to the same
    // combined title, so they collapse into one "Translation & OCR" group while Media playback stays apart.
    private fun buildRows(items: List<ExtensionItem>): List<ExtensionRow> {
        val rows = mutableListOf<ExtensionRow>()
        var lastTitleRes: Int? = null
        for (item in items) {
            val titleRes = sectionTitleRes(item.section)
            if (titleRes != lastTitleRes) {
                rows.add(ExtensionRow.Header(titleRes))
                lastTitleRes = titleRes
            }
            rows.add(ExtensionRow.Entry(item))
        }
        return rows
    }

    @StringRes
    private fun sectionTitleRes(section: ExtensionSection): Int = when (section) {
        ExtensionSection.OCR, ExtensionSection.TRANSLATION -> R.string.ext_section_ocr_translation
        ExtensionSection.MEDIA_PLAYBACK -> R.string.ext_section_media_playback
        ExtensionSection.STREAMS -> R.string.ext_section_streams
    }

    // Explicit confirmation before deleting an installed extension (Phase 08 step 08.3). The delete
    // affordance is only shown while a set is Installed, so a download in flight cannot reach here.
    private fun confirmUninstall(item: ExtensionItem) {
        MaterialAlertDialogBuilder(
            requireContext(),
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive
        )
            .setTitle(R.string.ext_delete_confirm_title)
            .setMessage(
                getString(R.string.ext_delete_confirm_message, item.displayName ?: getString(item.displayNameRes))
            )
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ocr_best_model_delete) { _, _ -> viewModel.uninstall(item) }
            .showBoundTo(this@ExtensionsManagerFragment)
    }

    // Bulk delete is destructive across every installed extension, so it gets its own confirmation.
    private fun confirmUninstallAll() {
        MaterialAlertDialogBuilder(
            requireContext(),
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive
        )
            .setTitle(R.string.ext_uninstall_all_confirm_title)
            .setMessage(R.string.ext_uninstall_all_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ocr_best_model_delete) { _, _ -> viewModel.uninstallAll() }
            .showBoundTo(this@ExtensionsManagerFragment)
    }

    override fun onDestroyView() {
        OverlayFocusTrap.restore(hiddenSiblings)
        hiddenSiblings = emptyList()
        hostLightStatusBars?.let { light ->
            activity?.window?.let { window ->
                WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = light
            }
        }
        hostLightStatusBars = null
        super.onDestroyView()
        _binding = null
    }
}

/** A row in the grouped Extensions list: either a section header or a downloadable entry. */
sealed class ExtensionRow {
    data class Header(@StringRes val titleRes: Int) : ExtensionRow()
    data class Entry(val item: ExtensionItem) : ExtensionRow()
}

class ExtensionsAdapter(
    private val lifecycleOwner: LifecycleOwner,
    private val onDownloadClick: (ExtensionItem) -> Unit,
    private val onCancelClick: (ExtensionItem) -> Unit,
    private val onUninstallClick: (ExtensionItem) -> Unit
) : ListAdapter<ExtensionRow, RecyclerView.ViewHolder>(DiffCallback) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is ExtensionRow.Header -> VIEW_TYPE_HEADER
        is ExtensionRow.Entry -> VIEW_TYPE_ENTRY
    }

    class HeaderViewHolder(
        private val binding: ItemExtensionSectionHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(header: ExtensionRow.Header) {
            binding.tvSectionTitle.setText(header.titleRes)
        }
    }

    inner class EntryViewHolder(private val binding: ItemExtensionBinding) : RecyclerView.ViewHolder(binding.root) {
        private var job: Job? = null

        fun bind(item: ExtensionItem) {
            job?.cancel()
            binding.tvTitle.text = item.displayName ?: binding.root.context.getString(item.displayNameRes)
            binding.tvDesc.setText(item.descriptionRes)
            binding.tvSize.text = binding.root.context.getString(R.string.ext_estimated_size, item.sizeLabel)

            binding.btnDownload.setOnClickListener { onDownloadClick(item) }
            binding.btnCancel.setOnClickListener { onCancelClick(item) }
            binding.btnUninstall.setOnClickListener { onUninstallClick(item) }

            job = lifecycleOwner.lifecycleScope.launch {
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    // S2652: the measured size arrives after the row is already on screen, so the two
                    // flows are collected side by side rather than one after the other - awaiting the
                    // size probe first would hold the status (and the download button) behind a
                    // network request.
                    launch {
                        item.statusFlow.collect { status ->
                            updateStatus(status)
                        }
                    }
                    launch {
                        item.sizeLabelFlow.collect { label ->
                            binding.tvSize.text =
                                binding.root.context.getString(R.string.ext_estimated_size, label)
                        }
                    }
                }
            }
        }

        private fun updateStatus(status: ExtensionStatus) {
            val context = binding.root.context
            when (status) {
                ExtensionStatus.Installed -> {
                    binding.tvStatusTag.setText(R.string.ext_status_installed)
                    applyStatusColor(ContextCompat.getColor(context, R.color.success_color))
                    binding.btnDownload.visibility = View.GONE
                    binding.btnCancel.visibility = View.GONE
                    binding.btnUninstall.visibility = View.VISIBLE
                    binding.layoutProgress.visibility = View.GONE
                    binding.tvError.visibility = View.GONE
                }
                // S1200: the old payload still works, so this offers rather than warns - download is
                // actionable and uninstall stays available, unlike the not-installed row.
                ExtensionStatus.UpdateAvailable -> {
                    binding.tvStatusTag.setText(R.string.ext_status_update_available)
                    applyStatusColor(ContextCompat.getColor(context, R.color.ext_status_available))
                    binding.btnDownload.visibility = View.VISIBLE
                    binding.btnCancel.visibility = View.GONE
                    binding.btnUninstall.visibility = View.VISIBLE
                    binding.layoutProgress.visibility = View.GONE
                    binding.tvError.visibility = View.GONE
                }
                ExtensionStatus.NotInstalled -> {
                    binding.tvStatusTag.setText(R.string.ext_status_available)
                    applyStatusColor(ContextCompat.getColor(context, R.color.ext_status_available))
                    binding.btnDownload.visibility = View.VISIBLE
                    binding.btnCancel.visibility = View.GONE
                    binding.btnUninstall.visibility = View.GONE
                    binding.layoutProgress.visibility = View.GONE
                    binding.tvError.visibility = View.GONE
                }
                is ExtensionStatus.Downloading -> {
                    val label = if (status.waitingForNetwork) {
                        R.string.ext_status_waiting_for_network
                    } else {
                        R.string.ext_status_downloading
                    }
                    binding.tvStatusTag.setText(label)
                    applyStatusColor(ContextCompat.getColor(context, R.color.ext_status_downloading))
                    binding.btnDownload.visibility = View.GONE
                    binding.btnCancel.visibility = View.VISIBLE
                    binding.btnUninstall.visibility = View.GONE
                    binding.layoutProgress.isVisible = !status.waitingForNetwork
                    binding.tvError.visibility = View.GONE
                    binding.progressDownload.progress = status.percent
                    binding.tvProgressPercent.text =
                        context.getString(R.string.ext_downloading_progress, status.percent)
                }
                is ExtensionStatus.Failed -> {
                    binding.tvStatusTag.setText(R.string.ext_status_failed)
                    applyStatusColor(ContextCompat.getColor(context, R.color.error_color))
                    binding.btnDownload.visibility = View.VISIBLE
                    binding.btnCancel.visibility = View.GONE
                    binding.btnUninstall.visibility = View.GONE
                    binding.layoutProgress.visibility = View.GONE
                    binding.tvError.text = status.error
                    binding.tvError.visibility = if (status.error.isNotBlank()) View.VISIBLE else View.GONE
                }
            }
        }

        // Tints the status chip text and derives a translucent chip background from the same hue
        // (alpha 26/255 ~= 10%), so status colors live in resources, not inline hex.
        private fun applyStatusColor(color: Int) {
            binding.tvStatusTag.setTextColor(color)
            binding.tvStatusTag.backgroundTintList =
                ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, 26))
        }

        fun onViewRecycled() {
            job?.cancel()
            job = null
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_HEADER) {
            HeaderViewHolder(ItemExtensionSectionHeaderBinding.inflate(inflater, parent, false))
        } else {
            EntryViewHolder(ItemExtensionBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is ExtensionRow.Header -> (holder as HeaderViewHolder).bind(row)
            is ExtensionRow.Entry -> (holder as EntryViewHolder).bind(row.item)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder is EntryViewHolder) holder.onViewRecycled()
    }

    companion object {
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_ENTRY = 1

        private val DiffCallback = object : DiffUtil.ItemCallback<ExtensionRow>() {
            override fun areItemsTheSame(oldItem: ExtensionRow, newItem: ExtensionRow): Boolean =
                when {
                    oldItem is ExtensionRow.Header && newItem is ExtensionRow.Header ->
                        oldItem.titleRes == newItem.titleRes
                    oldItem is ExtensionRow.Entry && newItem is ExtensionRow.Entry ->
                        oldItem.item.id == newItem.item.id
                    else -> false
                }

            override fun areContentsTheSame(oldItem: ExtensionRow, newItem: ExtensionRow): Boolean =
                areItemsTheSame(oldItem, newItem)
        }
    }
}
