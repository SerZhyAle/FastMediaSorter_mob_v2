package com.sza.fastmediasorter.ui.player

import android.app.Dialog
import android.content.DialogInterface
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.databinding.DialogSlideshowSettingsBinding
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.dialog.ResourcePickerDialog
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class SlideshowSettingsDialogFragment : DialogFragment() {

    private var _binding: DialogSlideshowSettingsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: PlayerViewModel by activityViewModels()

    @Inject
    lateinit var mediaCapabilities: MediaCapabilities

    // One lookup at a time: an older one finishing late would overwrite the label with a stale name.
    private var musicLabelJob: Job? = null
    private var shownMusicResourceId: Long? = null
    private var musicLabelResolved = false

    private var inflatedOrientation = Configuration.ORIENTATION_UNDEFINED
    private var isSourcePickerOpen = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogSlideshowSettingsBinding.inflate(inflater, container, false)
        inflatedOrientation = resources.configuration.orientation
        return binding.root
    }

    // The player absorbs rotation without a recreate, so this dialog would keep the layout variant
    // of the old orientation and could leave its Close button off screen.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isSourcePickerOpen) reopenIfRotated(newConfig.orientation)
    }

    private fun reopenIfRotated(orientation: Int) {
        val isStale = _binding != null && orientation != inflatedOrientation
        if (isStale && !parentFragmentManager.isStateSaved) {
            val manager = parentFragmentManager
            val shownTag = tag
            dismiss()
            SlideshowSettingsDialogFragment().show(manager, shownTag)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupUI()
        observeViewModel()
    }

    private fun setupUI() {
        binding.btnClose.setOnClickListener {
            dismiss()
        }

        binding.sliderInterval.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                binding.tvIntervalValue.text = getString(R.string.slideshow_interval_seconds_value, value.toInt())
            }
        }

        binding.sliderInterval.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) = Unit

            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                viewModel.setSlideShowInterval(slider.value.toLong() * 1000L)
            }
        })

        binding.cbPlayToEnd.setOnCheckedChangeListener { isChecked ->
            viewModel.setPlayToEndInSlideshow(isChecked)
        }

        binding.rowDialogSkipVideos.isVisible = mediaCapabilities.supportsVideo
        binding.rowDialogSkipVideos.setOnCheckedChangeListener { isChecked ->
            viewModel.setSkipVideosInSlideshow(isChecked)
        }

        binding.rowDialogSlideshowMusic.isVisible = mediaCapabilities.supportsAudio
        binding.rowDialogSlideshowMusic.setOnCheckedChangeListener { isChecked ->
            viewModel.setSlideshowMusicEnabled(isChecked)
        }
        binding.rowDialogMusicSource.setOnRowClickListener {
            val picker = ResourcePickerDialog(
                context = requireContext(),
                lifecycleOwner = viewLifecycleOwner,
                getResourcesUseCase = viewModel.getResourcesUseCase,
                currentSelection = viewModel.state.value.slideshowMusicResourceId,
                title = getString(R.string.select_music_source),
                allowClear = true,
                filter = { it.supportsAudio() },
                onResourceSelected = { resource -> viewModel.setSlideshowMusicResourceId(resource?.id) }
            )
            // Hide this dialog surface while the picker is open so stacked edges never peek behind it.
            val parentDecor = dialog?.window?.decorView
            parentDecor?.isVisible = false
            picker.setOnDismissListener {
                isSourcePickerOpen = false
                if (isAdded) {
                    parentDecor?.isVisible = true
                    // A rotation made under the picker is applied only now, so the picker is not orphaned.
                    reopenIfRotated(resources.configuration.orientation)
                }
            }
            isSourcePickerOpen = true
            picker.show()
        }
    }

    private fun observeViewModel() {
        collectOnLifecycle(viewModel.state) { state ->
            val intervalSec = (state.slideShowInterval / 1000L).toFloat()
            binding.sliderInterval.value = intervalSec.coerceIn(1f, 60f)
            binding.tvIntervalValue.text = getString(R.string.slideshow_interval_seconds_value, intervalSec.toInt())

            binding.cbPlayToEnd.isChecked = state.playToEndInSlideshow
            binding.rowDialogSkipVideos.setCheckedSilently(state.skipVideosInSlideshow)

            binding.rowDialogSlideshowMusic.setCheckedSilently(state.enableSlideshowBackgroundMusic)
            binding.rowDialogMusicSource.isVisible =
                mediaCapabilities.supportsAudio && state.enableSlideshowBackgroundMusic
            showMusicSourceLabel(state.slideshowMusicResourceId)
        }
    }

    private fun showMusicSourceLabel(resourceId: Long?) {
        if (musicLabelResolved && resourceId == shownMusicResourceId) return
        musicLabelResolved = true
        shownMusicResourceId = resourceId
        musicLabelJob?.cancel()
        if (resourceId == null) {
            binding.rowDialogMusicSource.setValue(getString(R.string.no_music_source_selected))
            return
        }
        musicLabelJob = viewLifecycleOwner.lifecycleScope.launch {
            val name = viewModel.resourceNameById(resourceId)
            _binding?.rowDialogMusicSource?.setValue(name ?: getString(R.string.resource_not_found))
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        musicLabelJob = null
        musicLabelResolved = false
        _binding = null
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setBackgroundDrawableResource(android.R.color.transparent)
        val width = (resources.displayMetrics.widthPixels * DIALOG_WIDTH_RATIO).toInt()
        dialog?.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        // Settings panel: all controls apply immediately, so there is no positive action - no-op
        // confirm keeps Esc-dismiss and focus traversal without a false Enter-confirm.
        DialogKeyboardDelegate.applyToDialogFragment(dialog, onConfirm = {})
        binding.btnClose.requestFocus()
        // A running show waits while its settings are open, so a slide does not change under the dialog.
        (activity as? PlayerActivity)?.photoSlideshowControlManager?.pauseForDialog()
    }

    override fun onDismiss(dialog: DialogInterface) {
        (activity as? PlayerActivity)?.photoSlideshowControlManager?.resumeAfterDialog()
        super.onDismiss(dialog)
    }

    private companion object {
        const val DIALOG_WIDTH_RATIO = 0.85f
    }
}
