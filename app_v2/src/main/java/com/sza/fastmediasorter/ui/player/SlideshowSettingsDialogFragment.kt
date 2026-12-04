package com.sza.fastmediasorter.ui.player

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import com.sza.fastmediasorter.databinding.DialogSlideshowSettingsBinding
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
@android.annotation.SuppressLint("SetTextI18n")
class SlideshowSettingsDialogFragment : DialogFragment() {

    private var _binding: DialogSlideshowSettingsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: PlayerViewModel by activityViewModels()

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
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupUI()
        observeViewModel()
    }

    private fun setupUI() {
        // Close button
        binding.btnClose.setOnClickListener {
            dismiss()
        }

        // Interval Slider
        binding.sliderInterval.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                binding.tvIntervalValue.text = "${value.toInt()}s"
            }
        }

        binding.sliderInterval.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {
                // No-op
            }

            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                // Commit value to ViewModel
                viewModel.setSlideShowInterval(slider.value.toLong() * 1000L)
            }
        })

        // Play to End toggle
        binding.cbPlayToEnd.setOnCheckedChangeListener { isChecked ->
            viewModel.setPlayToEndInSlideshow(isChecked)
        }
    }

    private fun observeViewModel() {
        collectOnLifecycle(viewModel.state) { state ->
            val intervalSec = (state.slideShowInterval / 1000L).toFloat()
            binding.sliderInterval.value = intervalSec.coerceIn(1f, 60f)
            binding.tvIntervalValue.text = "${intervalSec.toInt()}s"

            // Update Play to End
            binding.cbPlayToEnd.isChecked = state.playToEndInSlideshow
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        // Settings panel: all controls apply immediately, so there is no positive action - no-op
        // confirm keeps Esc-dismiss and focus traversal without a false Enter-confirm.
        DialogKeyboardDelegate.applyToDialogFragment(dialog, onConfirm = {})
        binding.btnClose.requestFocus()
    }
}
