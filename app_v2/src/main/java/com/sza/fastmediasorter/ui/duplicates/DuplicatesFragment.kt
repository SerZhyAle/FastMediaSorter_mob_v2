package com.sza.fastmediasorter.ui.duplicates

import android.app.Activity
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.security.SourcePinProofs
import com.sza.fastmediasorter.databinding.FragmentDuplicatesBinding
import com.sza.fastmediasorter.domain.compare.ComparePhotoPolicy
import com.sza.fastmediasorter.domain.model.DuplicateGroup
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.ui.common.registerConsentGate
import com.sza.fastmediasorter.ui.compare.PhotoCompareActivity
import com.sza.fastmediasorter.ui.main.FilterResourceDialog
import com.sza.fastmediasorter.ui.main.helpers.ResourcePasswordManager
import com.sza.fastmediasorter.util.deleteFilesConfirmText
import com.sza.fastmediasorter.util.deleteGoesToTrash
import com.sza.fastmediasorter.util.showBoundTo
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@AndroidEntryPoint
class DuplicatesFragment : Fragment() {

    private var _binding: FragmentDuplicatesBinding? = null
    private val binding get() = _binding!!

    private val viewModel: DuplicatesViewModel by viewModels()
    private lateinit var adapter: DuplicateGroupAdapter

    private val openConsent = registerConsentGate { viewModel.consentGate }

    private val comparePhotoLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val removed = result.data
                ?.getStringArrayListExtra(PhotoCompareActivity.EXTRA_RESULT_REMOVED_PATHS)
                .orEmpty()
            if (removed.isNotEmpty()) {
                viewModel.onFilesRemovedExternally(removed)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDuplicatesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupRecyclerView()
        setupListeners()
        applyEdgeToEdgeInsets()
        observeViewModel()

        // Применяем параметры запуска (только при первом создании)
        if (savedInstanceState == null) {
            val resourceId = arguments?.getLong(DuplicatesActivity.EXTRA_RESOURCE_ID, -1L) ?: -1L
            val autoDelete = arguments?.getBoolean(DuplicatesActivity.EXTRA_AUTO_DELETE, false) ?: false
            val launchProof = arguments?.getString(SourcePinProofs.EXTRA_PROOF)
            if (resourceId != -1L) {
                viewModel.initWithResource(resourceId, autoDelete, launchProof)
            }
        }
    }

    private fun applyEdgeToEdgeInsets() {
        val setupBaseLeft = binding.layoutSetup.paddingLeft
        val setupBaseRight = binding.layoutSetup.paddingRight
        val setupBaseBottom = binding.layoutSetup.paddingBottom
        val progressBaseLeft = binding.layoutProgress.paddingLeft
        val progressBaseRight = binding.layoutProgress.paddingRight
        val progressBaseBottom = binding.layoutProgress.paddingBottom
        val summaryBaseLeft = binding.layoutSummary.paddingLeft
        val summaryBaseRight = binding.layoutSummary.paddingRight
        val rvBaseLeft = binding.rvDuplicates.paddingLeft
        val rvBaseRight = binding.rvDuplicates.paddingRight
        val rvBaseBottom = binding.rvDuplicates.paddingBottom
        val fabParams = binding.fabDeleteSelected.layoutParams as? ViewGroup.MarginLayoutParams
        val fabBaseLeftMargin = fabParams?.leftMargin ?: 0
        val fabBaseRightMargin = fabParams?.rightMargin ?: 0
        val fabBaseBottomMargin = fabParams?.bottomMargin ?: 0
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val safeBounds = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.layoutSetup.updatePadding(
                left = setupBaseLeft + safeBounds.left,
                right = setupBaseRight + safeBounds.right,
                bottom = setupBaseBottom + safeBounds.bottom,
            )
            binding.layoutProgress.updatePadding(
                left = progressBaseLeft + safeBounds.left,
                right = progressBaseRight + safeBounds.right,
                bottom = progressBaseBottom + safeBounds.bottom,
            )
            binding.layoutSummary.updatePadding(
                left = summaryBaseLeft + safeBounds.left,
                right = summaryBaseRight + safeBounds.right,
            )
            binding.rvDuplicates.updatePadding(
                left = rvBaseLeft + safeBounds.left,
                right = rvBaseRight + safeBounds.right,
                bottom = rvBaseBottom + safeBounds.bottom,
            )
            binding.fabDeleteSelected.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = fabBaseLeftMargin + safeBounds.left
                rightMargin = fabBaseRightMargin + safeBounds.right
                bottomMargin = fabBaseBottomMargin + safeBounds.bottom
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun setupRecyclerView() {
        adapter = DuplicateGroupAdapter(
            onToggleSelection = { file -> viewModel.toggleFileSelection(file.path) },
            onSelectRange = { paths -> viewModel.selectFileRange(paths) },
            onCompareGroup = { group -> launchCompareForGroup(group) },
        )
        binding.rvDuplicates.adapter = adapter
    }

    private fun launchCompareForGroup(group: DuplicateGroup) {
        val state = viewModel.state.value
        val pair = ComparePhotoPolicy.selectDuplicatePair(group.files, state.selectedFilePaths)
        if (pair == null) {
            Toast.makeText(requireContext(), R.string.compare_requires_two_images, Toast.LENGTH_SHORT).show()
            return
        }
        val intent = PhotoCompareActivity.createIntent(
            context = requireContext(),
            first = pair.first,
            second = pair.second,
            fallbackResourceId = state.pinnedResourceId,
        )
        comparePhotoLauncher.launch(intent)
    }

    private fun setupListeners() {
        binding.btnStartScan.setOnClickListener {
            viewModel.startScan()
        }
        binding.btnCancelScan.setOnClickListener {
            viewModel.cancelScan()
        }
        binding.btnToggleSelection.setOnClickListener {
            viewModel.toggleExtraCopiesSelection()
        }
        binding.fabDeleteSelected.setOnClickListener {
            val state = viewModel.state.value
            val selectedPaths = state.selectedFilePaths.toList()
            val count = selectedPaths.size
            if (count > 0 && isAdded) {
                val toTrash = deleteGoesToTrash(state.useTrash, selectedPaths)
                val singleFileName = if (count == 1) {
                    state.result?.groups
                        ?.asSequence()
                        ?.flatMap { it.files.asSequence() }
                        ?.firstOrNull { it.path == selectedPaths.first() }
                        ?.name
                } else {
                    null
                }
                val message = resources.deleteFilesConfirmText(count, toTrash, singleFileName)
                MaterialAlertDialogBuilder(
                    requireContext(),
                    R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive
                )
                    .setTitle(R.string.duplicate_delete_title)
                    .setMessage(message)
                    .setPositiveButton(R.string.delete) { _, _ -> viewModel.deleteSelectedFiles() }
                    .setNegativeButton(R.string.cancel, null)
                    .showBoundTo(this@DuplicatesFragment)
            }
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.state.collectLatest { state ->
                        updateUi(state)
                    }
                }
                launch {
                    viewModel.events.collectLatest { event ->
                        handleEvent(event)
                    }
                }
                launch {
                    viewModel.consentGate.requests.collect { openConsent(it) }
                }
            }
        }
    }

    private fun updateUi(state: DuplicatesState) {
        if (binding.cgResources.childCount == 0 && state.availableResources.isNotEmpty()) {
            buildResourceChips(state.availableResources, state.selectedResourceIds, state.pinnedResourceId)
        } else {
            for (i in 0 until binding.cgResources.childCount) {
                val chip = binding.cgResources.getChildAt(i) as? Chip
                if (chip != null) {
                    val resourceId = chip.tag as Long
                    chip.isChecked = state.selectedResourceIds.contains(resourceId)
                }
            }
        }

        binding.btnStartScan.isEnabled = state.selectedResourceIds.isNotEmpty()

        binding.layoutSetup.visibility = View.GONE
        binding.layoutProgress.visibility = View.GONE
        binding.layoutResults.visibility = View.GONE
        binding.tvEmpty.visibility = View.GONE

        if (state.result != null) {
            val result = state.result
            if (result.groups.isEmpty() && state.scanState !is ScanState.Running) {
                binding.tvEmpty.visibility = View.VISIBLE
            } else if (result.groups.isNotEmpty()) {
                binding.layoutResults.visibility = View.VISIBLE
                adapter.selectedFilePaths = state.selectedFilePaths
                adapter.submitList(result.groups)

                val wastedText = getString(
                    R.string.duplicate_wasted_bytes,
                    formatNonBreakingFileSize(requireContext(), result.totalWastedBytes)
                )
                binding.tvSummary.text = resources.getQuantityString(
                    R.plurals.duplicate_groups_summary_plural,
                    result.groups.size,
                    result.groups.size,
                    wastedText,
                )

                val selectedCount = state.selectedFilePaths.size
                binding.btnToggleSelection.setText(
                    if (selectedCount > 0) R.string.clear_selection else R.string.duplicate_select_extra_copies
                )
                if (selectedCount > 0) {
                    binding.fabDeleteSelected.visibility = View.VISIBLE
                    val selectedSize = result.groups.flatMap { it.files }
                        .filter { it.path in state.selectedFilePaths }
                        .sumOf { it.size }
                    binding.fabDeleteSelected.text = getString(
                        R.string.duplicate_fab_delete,
                        selectedCount,
                        formatNonBreakingFileSize(requireContext(), selectedSize)
                    )
                } else {
                    binding.fabDeleteSelected.visibility = View.GONE
                }
            }
        }
        if (state.scanState !is ScanState.Idle) {
            when (state.scanState) {
                is ScanState.Running -> {
                    binding.layoutProgress.visibility = View.VISIBLE
                    val progress = state.scanState.progress
                    binding.tvScanPhase.text = progress.phase.name
                    binding.tvScanFiles.text = getString(R.string.scan_files_progress, progress.filesProcessed, progress.totalFiles)
                }
                is ScanState.Error -> binding.layoutSetup.visibility = View.VISIBLE
                ScanState.Idle -> Unit
            }
        } else if (state.result == null) {
            binding.layoutSetup.visibility = View.VISIBLE
        }
    }

    private fun buildResourceChips(
        resources: List<MediaResource>,
        selectedIds: Set<Long>,
        pinnedId: Long? = null
    ) {
        binding.cgResources.removeAllViews()
        // Прикреплённый ресурс (из которого открыли меню) выводим первым
        val sorted = if (pinnedId != null) {
            resources.sortedByDescending { it.id == pinnedId }
        } else {
            resources
        }
        sorted.forEach { resource ->
            val typeLabel = getString(FilterResourceDialog.resourceTypeLabelRes(resource.type))
            val chipLabel = "${resource.name} ($typeLabel)"
            val chip = Chip(requireContext()).apply {
                text = chipLabel
                isCheckable = true
                isChecked = selectedIds.contains(resource.id)
                tag = resource.id
                if (resource.isPinProtected) {
                    chipIcon = ContextCompat.getDrawable(requireContext(), R.drawable.ic_lock)
                    isChipIconVisible = true
                    contentDescription =
                        "$chipLabel, ${getString(R.string.cd_resource_pin_protected)}"
                }
                setOnClickListener {
                    viewModel.toggleResourceSelection(resource.id)
                }
            }
            binding.cgResources.addView(chip)
        }
    }

    private fun handleEvent(event: DuplicatesEvent) {
        when (event) {
            is DuplicatesEvent.ShowNetworkWarning -> {
                if (!isAdded) return
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.duplicate_scan_start)
                    .setMessage(R.string.duplicate_scan_network_warning)
                    .setPositiveButton(
                        R.string.ok
                    ) { dialog: android.content.DialogInterface, _: Int -> viewModel.startScanConfirmed() }
                    .setNegativeButton(R.string.cancel, null)
                    .showBoundTo(this@DuplicatesFragment)
            }
            is DuplicatesEvent.RequestResourcePin -> {
                if (!isAdded) return
                ResourcePasswordManager(requireContext(), layoutInflater).checkResourcePin(
                    resource = event.resource,
                    onDismissedWithoutPin = { viewModel.onResourcePinCancelled() },
                    onPasswordValidated = { viewModel.onResourcePinValidated(event.resource.id) },
                )
            }
            is DuplicatesEvent.ShowError -> Toast.makeText(requireContext(), event.message, Toast.LENGTH_SHORT).show()
            is DuplicatesEvent.FileDeleted -> Toast.makeText(
                requireContext(),
                if (event.inSystemTrash) {
                    R.string.delete_moved_to_system_trash
                } else {
                    R.string.friendly_copy_success_generic
                },
                Toast.LENGTH_SHORT
            ).show()
            is DuplicatesEvent.ScanComplete -> {
                // Режим «Найти и удалить»: автоматически запускаем удаление без дополнительного подтверждения
                if (viewModel.autoDeleteMode && viewModel.state.value.selectedFilePaths.isNotEmpty()) {
                    viewModel.deleteSelectedFiles()
                }
            }
            is DuplicatesEvent.BatchDeletionComplete -> {
                val message = if (event.inSystemTrash) {
                    R.string.delete_moved_to_system_trash
                } else {
                    R.string.duplicates_deleted_short
                }
                Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
                requireActivity().finish()
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
