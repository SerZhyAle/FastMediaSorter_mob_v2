package com.sza.fastmediasorter.ui.settings.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.activityViewModels
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.letterbox.LetterboxFillMath
import com.sza.fastmediasorter.databinding.FragmentSettingsImagesBinding
import com.sza.fastmediasorter.domain.model.LetterboxHaloSettings
import com.sza.fastmediasorter.ui.settings.SettingsOptionLabels
import com.sza.fastmediasorter.ui.settings.SettingsViewModel
import com.sza.fastmediasorter.ui.settings.exitAllFilesForManualSupportToggle
import com.sza.fastmediasorter.ui.settings.helpers.DefaultPlayerHelper
import com.sza.fastmediasorter.utils.collectOnLifecycle

@android.annotation.SuppressLint("SetTextI18n")
class ImagesSettingsFragment : BaseSettingsFragment() {

    private var _binding: FragmentSettingsImagesBinding? = null
    private val binding get() = _binding!!

    private val viewModel: SettingsViewModel by activityViewModels()

    companion object {
        private const val KB_TO_BYTES = 1024L

        // Index-aligned with SettingsOptionLabels.letterboxHaloSpeed.
        private val HALO_SPEEDS = listOf(
            LetterboxFillMath.SPEED_SLOW,
            LetterboxFillMath.SPEED_MEDIUM,
            LetterboxFillMath.SPEED_FAST,
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsImagesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupViews()
        observeData()
    }

    private fun setupViews() {
        // Support Images - help payload folded into the row
        bindSwitch(binding.rowSupportImages) { isChecked ->
            viewModel.updateSettings { current ->
                current
                    .exitAllFilesForManualSupportToggle(isChecked)
                    .copy(supportImages = isChecked)
            }
        }

        // Support GIFs
        bindSwitch(binding.rowSupportGifs) { isChecked ->
            viewModel.updateSettings { current ->
                current
                    .exitAllFilesForManualSupportToggle(isChecked)
                    .copy(supportGifs = isChecked)
            }
        }

        // Load Full Size Images - help payload folded into the row
        bindSwitch(binding.rowLoadFullSizeImages) { isChecked ->
            viewModel.updateSettings { it.copy(loadFullSizeImages = isChecked) }
        }

        // Crop Images to Fullscreen - help payload folded into the row
        bindSwitch(binding.rowCropImagesToFullscreen) { isChecked ->
            viewModel.updateSettings { it.copy(cropImagesToFullscreen = isChecked) }
        }

        // Dynamic Background Extension - help payload folded into the row
        bindSwitch(binding.rowDynamicBackground) { isChecked ->
            viewModel.updateSettings { it.copy(dynamicBackgroundExtension = isChecked) }
        }

        // S3702: LETTERBOX-HALO rows, nested under the bars switch
        bindSwitch(binding.rowLetterboxHalo) { isChecked ->
            updateLetterboxHalo { copy(enabled = isChecked) }
        }
        bindSwitch(binding.rowLetterboxHaloGrowth) { isChecked ->
            updateLetterboxHalo { copy(growth = isChecked) }
        }
        binding.rowLetterboxHaloSpeed.setEntries(
            SettingsOptionLabels.letterboxHaloSpeed.map { getString(it) }
        )
        bindDropdown(binding.rowLetterboxHaloSpeed) { index ->
            val speed = HALO_SPEEDS.getOrNull(index) ?: return@bindDropdown
            updateLetterboxHalo { copy(speed = speed) }
        }

        // Image Size Min
        binding.etImageSizeMin.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (!isUpdatingFromSettings && !s.isNullOrBlank()) {
                    val minKb = s.toString().toLongOrNull() ?: 0L
                    viewModel.updateSettings { it.copy(imageSizeMin = minKb * KB_TO_BYTES) }
                }
            }
        })

        // Image Size Max
        binding.etImageSizeMax.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (!isUpdatingFromSettings && !s.isNullOrBlank()) {
                    val maxKb = s.toString().toLongOrNull() ?: 0L
                    viewModel.updateSettings { it.copy(imageSizeMax = maxKb * KB_TO_BYTES) }
                }
            }
        })

        setupDefaultPlayerButton()
    }

    override fun onResume() {
        super.onResume()
        _binding?.let {
            DefaultPlayerHelper.applyButtonState(
                it.btnSetDefaultImageViewer,
                requireContext(),
                R.string.settings_set_default_image_viewer
            )
        }
    }

    private fun setupDefaultPlayerButton() {
        DefaultPlayerHelper.applyButtonState(
            binding.btnSetDefaultImageViewer,
            requireContext(),
            R.string.settings_set_default_image_viewer
        )
        binding.btnSetDefaultImageViewer.setOnClickListener {
            val current = viewModel.settings.value
            if (!current.isPrimaryMediaPlayer) {
                viewModel.updateSettings { it.copy(isPrimaryMediaPlayer = true) }
            }
            DefaultPlayerHelper.showSetDefaultDialogForType(this, "image/*")
        }
    }

    private fun observeData() {
        collectOnLifecycle(viewModel.settings) { settings ->
            withSettingsUpdate {
                val isAllFilesEnabled = settings.allFiles

                setSwitchChecked(binding.rowSupportImages, isAllFilesEnabled || settings.supportImages)
                setSwitchChecked(binding.rowSupportGifs, isAllFilesEnabled || settings.supportGifs)
                setSwitchChecked(binding.rowLoadFullSizeImages, settings.loadFullSizeImages)
                setSwitchChecked(binding.rowCropImagesToFullscreen, settings.cropImagesToFullscreen)
                setSwitchChecked(binding.rowDynamicBackground, settings.dynamicBackgroundExtension)
                renderLetterboxHalo(settings.dynamicBackgroundExtension, settings.letterboxHalo)

                val minKb = settings.imageSizeMin / KB_TO_BYTES
                val maxKb = settings.imageSizeMax / KB_TO_BYTES

                if (binding.etImageSizeMin.text.toString() != minKb.toString()) {
                    binding.etImageSizeMin.setText(
                        getString(com.sza.fastmediasorter.R.string.string_format, minKb.toString())
                    )
                }
                if (binding.etImageSizeMax.text.toString() != maxKb.toString()) {
                    binding.etImageSizeMax.setText(
                        getString(com.sza.fastmediasorter.R.string.string_format, maxKb.toString())
                    )
                }
            }
        }
    }

    private fun updateLetterboxHalo(transform: LetterboxHaloSettings.() -> LetterboxHaloSettings) {
        viewModel.updateSettings { it.copy(letterboxHalo = it.letterboxHalo.transform()) }
    }

    /** Each row is greyed by the one above it: bars > halo > growth > speed. */
    private fun renderLetterboxHalo(barsEnabled: Boolean, halo: LetterboxHaloSettings) {
        setSwitchChecked(binding.rowLetterboxHalo, halo.enabled)
        setSwitchChecked(binding.rowLetterboxHaloGrowth, halo.growth)
        setDropdownSelection(
            binding.rowLetterboxHaloSpeed,
            HALO_SPEEDS.indexOf(LetterboxFillMath.normalizeSpeed(halo.speed))
        )
        binding.rowLetterboxHalo.isEnabled = barsEnabled
        binding.rowLetterboxHaloGrowth.isEnabled = barsEnabled && halo.enabled
        binding.rowLetterboxHaloSpeed.isEnabled = barsEnabled && halo.enabled && halo.growth
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
