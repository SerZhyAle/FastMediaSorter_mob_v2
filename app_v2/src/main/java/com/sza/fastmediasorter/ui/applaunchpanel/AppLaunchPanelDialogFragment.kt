package com.sza.fastmediasorter.ui.applaunchpanel

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.core.ui.DialogAccessibilityHelper
import com.sza.fastmediasorter.databinding.DialogAppLaunchPanelBinding
import com.sza.fastmediasorter.domain.model.AppLaunchPanelTileUi
import com.sza.fastmediasorter.ui.applaunchpanel.edit.EditAppLaunchPanelActivity
import com.sza.fastmediasorter.ui.applaunchpanel.helpers.AppLaunchDensityHelper
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * Large quick-launch grid shown over the foreground app. Tapping a filled tile launches its target
 * and closes the host; the Edit affordance opens [EditAppLaunchPanelActivity], and an empty slot
 * opens it with the add chooser for that slot.
 * Mirrors DeviceProfilePickerDialogFragment (programmatic window sizing in [onStart]). No business
 * logic here - launch / route decisions come from [AppLaunchPanelViewModel] (Rule 3).
 */
@AndroidEntryPoint
class AppLaunchPanelDialogFragment : DialogFragment() {

    private val viewModel: AppLaunchPanelViewModel by activityViewModels()

    private var _binding: DialogAppLaunchPanelBinding? = null
    private val binding get() = _binding!!

    private lateinit var tileAdapter: AppLaunchPanelTileAdapter
    private var launchInFlight = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, 0)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = DialogAppLaunchPanelBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        tileAdapter = AppLaunchPanelTileAdapter(onTileClick = ::onTileClicked)
        val isWide = resources.configuration.isWideLayout()
        val preferredSpan = if (isWide) SPAN_LANDSCAPE else SPAN_PORTRAIT
        val spanCount = AppLaunchDensityHelper.calculateSpanCount(resources.displayMetrics, preferredSpan)
        binding.rvPanelTiles.layoutManager = GridLayoutManager(requireContext(), spanCount)
        binding.rvPanelTiles.adapter = tileAdapter
        binding.btnEditPanel.setOnClickListener { openEditPanel() }
        binding.btnHelpHeader.setOnClickListener { openPanelHelp() }
        binding.btnClosePanel.setOnClickListener {
            dismiss()
        }

        collectOnLifecycle(viewModel.tiles) { tiles -> tileAdapter.submit(tiles) }
    }

    override fun onStart() {
        super.onStart()
        val metrics = resources.displayMetrics
        val width = minOf((metrics.widthPixels * 0.94f).toInt(), (metrics.density * 720f).toInt())
        dialog?.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
        }
        dialog?.let { DialogAccessibilityHelper.applyInitialFocus(it) }
        DialogKeyboardDelegate.applyToDialogFragment(dialog, onHelp = ::openPanelHelp, onConfirm = {})
    }

    // The transparent host never sees a key while this dialog holds focus, so F1 is answered here.
    private fun openPanelHelp(): Boolean {
        val host = activity ?: return false
        return HelpOpenManager.openIfPresent(host, HELP_SURFACE_ID, UiSurface.DIALOG)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun onTileClicked(tile: AppLaunchPanelTileUi) {
        when (viewModel.onTileSelected(tile)) {
            PanelResult.LAUNCH -> launchAndCloseHost(tile)
            PanelResult.EDIT -> openEditPanel(addToSlot = tile.slotIndex)
        }
    }

    /**
     * Route and OS-shortcut launches suspend before `startActivity`, so the host is finished only
     * after the launch returned; the host's scope outlives this dialog's view. Finishing the host
     * tears the dialog down with it, so no separate dismiss is needed.
     */
    private fun launchAndCloseHost(tile: AppLaunchPanelTileUi) {
        if (launchInFlight) return
        launchInFlight = true
        val host = requireActivity()
        host.lifecycleScope.launch {
            try {
                viewModel.launch(tile)
            } finally {
                host.finish()
            }
        }
    }

    private fun openEditPanel(addToSlot: Int? = null) {
        startActivity(EditAppLaunchPanelActivity.createIntent(requireContext(), addToSlot))
    }

    companion object {
        const val TAG = "AppLaunchPanelDialog"
        private const val HELP_SURFACE_ID = "AppLaunchPanelActivity"
        private const val SPAN_PORTRAIT = 3
        private const val SPAN_LANDSCAPE = 5
    }
}
