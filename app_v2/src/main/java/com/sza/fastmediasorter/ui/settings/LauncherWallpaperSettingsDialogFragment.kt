package com.sza.fastmediasorter.ui.settings

import android.Manifest
import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogLauncherWallpaperSettingsBinding
import com.sza.fastmediasorter.domain.launcher.LauncherModeContract
import com.sza.fastmediasorter.domain.usecase.launcher.IsCameraWallpaperAvailableUseCase
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.settings.helpers.LauncherWallpaperScreenCallbacks
import com.sza.fastmediasorter.ui.settings.helpers.LauncherWallpaperScreenManager
import com.sza.fastmediasorter.ui.settings.helpers.LauncherWallpaperSettingsManager
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.matchSystemBarIconsToBackground
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * S2730: the desktop wallpaper's own screen, split out of the single row it used to occupy inside
 * [LauncherSettingsDialogFragment].
 *
 * A full-screen dialog rather than a section of `SettingsActivity`: that activity is shared with every
 * build variant, while the wallpaper exists only where the launcher source set is mounted, and the
 * neighbouring launcher dialog already holds that seam through [LauncherModeContract.isAvailableInBuild].
 *
 * Every control applies immediately, as the launcher settings dialog does - the confirm button only
 * dismisses.
 */
@AndroidEntryPoint
class LauncherWallpaperSettingsDialogFragment : DialogFragment() {

    private var _binding: DialogLauncherWallpaperSettingsBinding? = null
    private val binding get() = requireNotNull(_binding)

    private val viewModel: SettingsViewModel by activityViewModels()

    @Inject
    lateinit var launcherModeContract: LauncherModeContract

    @Inject
    lateinit var isCameraWallpaperAvailable: IsCameraWallpaperAvailableUseCase

    // Holds the binding, so it is released with the view rather than with the fragment.
    private var screenManager: LauncherWallpaperScreenManager? = null
    private var sourceManager: LauncherWallpaperSettingsManager? = null

    // Guards render() writes so a slider or a radio never bounces back into a settings update.
    private var isUpdatingFromSettings = false

    private val pickWallpaperImage =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) {
                screenManager?.render(viewModel.settings.value)
                return@registerForActivityResult
            }
            viewModel.applyLauncherWallpaperImage(uri)
        }

    // The camera kind awaiting the CAMERA grant; saved state, so a recreation behind the dialog keeps it.
    private var pendingInstantPhoto = false

    private val requestCameraForWallpaper =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            sourceManager?.onCameraPermissionResult(granted, pendingInstantPhoto)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, R.style.ThemeOverlay_FastMediaSorter_Dialog_FullScreen)
        pendingInstantPhoto = savedInstanceState?.getBoolean(STATE_PENDING_INSTANT_PHOTO) ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PENDING_INSTANT_PHOTO, pendingInstantPhoto)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        return dialog
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = DialogLauncherWallpaperSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Defensive: never leave a functional launcher surface reachable on a build without the launcher.
        if (!launcherModeContract.isAvailableInBuild) {
            dismiss()
            return
        }
        // Keeps the layout padding: the insets are added on top of it instead of replacing it.
        binding.root.applySystemBarInsetPadding()
        binding.btnClose.setOnClickListener { dismiss() }
        val source = LauncherWallpaperSettingsManager(
            host = this,
            hasCamera = isCameraWallpaperAvailable::hasHardware,
            launchImagePicker = { pickWallpaperImage.launch(WALLPAPER_MIME_TYPES) },
            requestCameraPermission = { isInstantPhoto ->
                pendingInstantPhoto = isInstantPhoto
                requestCameraForWallpaper.launch(Manifest.permission.CAMERA)
            },
            applyCameraLens = { lensId, isInstantPhoto ->
                if (isInstantPhoto) {
                    viewModel.applyLauncherWallpaperInstantPhoto(lensId)
                } else {
                    viewModel.applyLauncherWallpaperCamera(lensId)
                }
            },
            onSelectionAbandoned = { screenManager?.render(viewModel.settings.value) },
        )
        sourceManager = source
        screenManager = LauncherWallpaperScreenManager(
            host = this,
            binding = binding,
            sourceManager = source,
            currentSettings = { viewModel.settings.value },
            isUpdating = { isUpdatingFromSettings },
            callbacks = object : LauncherWallpaperScreenCallbacks {
                override fun applyMode(mode: String) {
                    viewModel.applyLauncherWallpaperMode(mode)
                }

                override fun applyTuning(intensity: Float?, speed: Float?, density: Float?) {
                    this@LauncherWallpaperSettingsDialogFragment.applyTuning(intensity, speed, density)
                }

                override fun applyPalette(palette: String) {
                    viewModel.updateSettings { it.withLauncher { copy(animationPalette = palette) } }
                }

                override fun applyScreens(count: Int?, showNumber: Boolean?) {
                    this@LauncherWallpaperSettingsDialogFragment.applyScreens(count, showNumber)
                }

                override fun applyDimClock(enabled: Boolean) {
                    viewModel.updateSettings { it.copy(dimClockOverlayEnabled = enabled) }
                }
            },
        ).also { it.setup() }
        viewLifecycleOwner.collectOnLifecycle(viewModel.settings) { settings ->
            isUpdatingFromSettings = true
            screenManager?.render(settings)
            isUpdatingFromSettings = false
        }
        viewLifecycleOwner.collectOnLifecycle(viewModel.launcherWallpaperImportFailed) {
            // The stored mode never changed, so the chosen row has to be walked back off "My image".
            screenManager?.render(viewModel.settings.value)
            Snackbar.make(
                binding.root,
                R.string.launcher_settings_wallpaper_import_failed,
                Snackbar.LENGTH_LONG,
            ).show()
        }
    }

    /**
     * One write per edit: a slider moves one value and the other two are read back from the latest stored
     * settings inside the write, so two sliders dragged in quick succession cannot overwrite each other.
     */
    private fun applyTuning(intensity: Float?, speed: Float?, density: Float?) {
        viewModel.updateSettings { settings ->
            settings.withLauncher {
                copy(
                    wallpaperIntensity = intensity ?: wallpaperIntensity,
                    wallpaperAnimationSpeed = speed ?: wallpaperAnimationSpeed,
                    wallpaperParticleDensity = density ?: wallpaperParticleDensity,
                )
            }
        }
    }

    /** One write per edit, for the same reason as [applyTuning] - the untouched setting is read back. */
    private fun applyScreens(count: Int?, showNumber: Boolean?) {
        viewModel.updateSettings { settings ->
            settings.withLauncher {
                copy(
                    screenCount = count ?: screenCount,
                    showScreenNumber = showNumber ?: showScreenNumber,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // Full-screen dialog windows do not inherit the host activity's system-bar icon shade (S4962).
            matchSystemBarIconsToBackground(com.google.android.material.R.attr.colorSurface)
        }
        // The close button only dismisses, so Enter on an unfocused surface dismisses too; focused
        // controls consume Enter before the delegate sees it.
        DialogKeyboardDelegate.applyToDialogFragment(dialog, onConfirm = { dismiss() })
    }

    override fun onDestroyView() {
        screenManager?.release()
        screenManager = null
        sourceManager = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "LauncherWallpaperSettingsDialog"

        private val WALLPAPER_MIME_TYPES = arrayOf("image/*")
        private const val STATE_PENDING_INSTANT_PHOTO = "pending_instant_photo"

        fun newInstance(): LauncherWallpaperSettingsDialogFragment =
            LauncherWallpaperSettingsDialogFragment()
    }
}
