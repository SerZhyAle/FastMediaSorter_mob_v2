package com.sza.fastmediasorter.ui.trim

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityClipTrimBinding
import com.sza.fastmediasorter.domain.model.ClipMediaKind
import com.sza.fastmediasorter.domain.model.ClipTrimDefaults
import com.sza.fastmediasorter.domain.model.ClipTrimMode
import com.sza.fastmediasorter.domain.model.ClipTrimProgress
import com.sza.fastmediasorter.domain.model.ClipTrimSource
import com.sza.fastmediasorter.domain.model.ClipUnavailableReason
import com.sza.fastmediasorter.ui.common.registerConsentGate
import com.sza.fastmediasorter.ui.dialog.DestinationPickerDialog
import com.sza.fastmediasorter.ui.trim.helpers.ClipTrimPreviewPlayerManager
import com.sza.fastmediasorter.ui.trim.views.ClipTimelineView
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint

/** Activity hosting the video/audio clip trimmer screen. */
@AndroidEntryPoint
class ClipTrimActivity : BaseActivity<ActivityClipTrimBinding>() {

    private val viewModel: ClipTrimViewModel by viewModels()
    private val openConsent = registerConsentGate { viewModel.consentGate }

    private lateinit var previewManager: ClipTrimPreviewPlayerManager
    private var configuredTimelineDurationMs: Long = -1L

    override fun getViewBinding(): ActivityClipTrimBinding = ActivityClipTrimBinding.inflate(layoutInflater)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val source = readSourceFromIntent()
        if (source == null) {
            finish()
            return
        }
        viewModel.load(source)
    }

    override fun setupViews() {
        applySafeSystemInsets()
        previewManager = ClipTrimPreviewPlayerManager(
            context = this,
            onPlayheadChanged = { pos -> binding.clipTimelineView.setPlayheadMs(pos) },
            onPlayingChanged = { playing ->
                val textRes = if (playing) R.string.clip_trim_pause_selection else R.string.clip_trim_play_selection
                val iconRes = if (playing) R.drawable.ic_pause else R.drawable.ic_play
                binding.btnPlaySelection.setText(textRes)
                binding.btnPlaySelection.setIconResource(iconRes)
            },
        )
        binding.btnTrimBack.setOnClickListener { handleCancelOrBack() }
        binding.btnTrimUnavailableClose.setOnClickListener { finish() }
        binding.btnTrimCancel.setOnClickListener { handleCancelOrBack() }
        binding.btnPlaySelection.setOnClickListener { previewManager.togglePlayback() }
        binding.btnTrimSave.setOnClickListener {
            previewManager.pause()
            viewModel.saveClip()
        }
        binding.btnPickDestination.setOnClickListener { showDestinationPicker() }
        binding.cbTrashOriginal.setOnCheckedChangeListener { _, isChecked ->
            viewModel.setMoveOriginalToTrash(isChecked)
        }
        binding.etTrimFileName.doAfterTextChanged { text ->
            viewModel.updateOutputFileName(text?.toString().orEmpty())
        }
        binding.clipTimelineView.setListener(
            object : ClipTimelineView.Listener {
                override fun onRangeChanged(startMs: Long, endMs: Long, isScrubbing: Boolean) {
                    val prevStart = viewModel.uiState.value.startMs
                    val scrubTarget = if (startMs != prevStart) startMs else endMs
                    viewModel.updateRange(startMs, endMs)
                    previewManager.updateRange(startMs, endMs, scrubTarget)
                }
            }
        )
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.uiState) { state ->
            renderState(state)
        }
        collectOnLifecycle(viewModel.consentGate.requests) { openConsent(it) }
        collectOnLifecycle(viewModel.events) { event ->
            when (event) {
                is ClipTrimViewModel.Event.ShowSavedAndFinish -> {
                    Toast.makeText(this, event.message, Toast.LENGTH_LONG).show()
                    if (event.replacementPath != null) {
                        setResult(
                            RESULT_OK,
                            Intent()
                                .putExtra(EXTRA_RESULT_ORIGINAL_PATH, event.originalPath)
                                .putExtra(EXTRA_RESULT_REPLACEMENT_PATH, event.replacementPath),
                        )
                    }
                    finish()
                }
                is ClipTrimViewModel.Event.ShowError -> {
                    Toast.makeText(this, event.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (::previewManager.isInitialized) {
            previewManager.pause()
        }
    }

    override fun onDestroy() {
        if (::previewManager.isInitialized) {
            previewManager.release()
        }
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val handled = when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> {
                if (binding.etTrimFileName.hasFocus()) {
                    false
                } else {
                    previewManager.togglePlayback()
                    true
                }
            }
            KeyEvent.KEYCODE_ESCAPE -> {
                handleCancelOrBack()
                true
            }
            else -> false
        }
        return handled || super.onKeyDown(keyCode, event)
    }

    private fun renderState(state: ClipTrimViewModel.UiState) {
        val unavailable = state.unavailableReason != null
        binding.trimUnavailableContainer.isVisible = unavailable
        binding.trimEditorControls.isVisible = !unavailable
        binding.btnPlaySelection.isEnabled = !state.isLoading && !unavailable && !state.isTrimming
        if (unavailable) {
            binding.clipPreviewPlayerView.isVisible = false
            binding.audioPreviewCard.isVisible = false
            binding.tvTrimUnavailableReason.text = unavailableText(state.unavailableReason)
            return
        }

        val isAudio = state.mediaKind == ClipMediaKind.AUDIO
        binding.clipPreviewPlayerView.isVisible = !isAudio
        binding.audioPreviewCard.isVisible = isAudio
        binding.tvAudioPreviewName.text = state.displayName

        val resolved = state.resolvedSource
        if (resolved != null && configuredTimelineDurationMs != state.totalDurationMs) {
            configuredTimelineDurationMs = state.totalDurationMs
            binding.clipTimelineView.configure(state.totalDurationMs, state.startMs, state.endMs)
            previewManager.attach(binding.clipPreviewPlayerView, resolved.localFile, state.startMs, state.endMs)
        }
        if (state.thumbnails.isNotEmpty()) {
            binding.clipTimelineView.setVideoThumbnails(state.thumbnails)
        } else if (state.amplitudes.isNotEmpty()) {
            binding.clipTimelineView.setAudioAmplitudes(state.amplitudes)
        }

        binding.tvTrimRange.text = getString(
            R.string.clip_trim_range_readout,
            ClipTrimDefaults.formatTrimDuration(state.startMs),
            ClipTrimDefaults.formatTrimDuration(state.endMs),
        )
        binding.tvTrimSelectedDuration.text = getString(
            R.string.clip_trim_selected_duration,
            ClipTrimDefaults.formatTrimDuration(state.endMs - state.startMs),
        )
        binding.tvTrimTotalDuration.text = getString(
            R.string.clip_trim_total_duration,
            ClipTrimDefaults.formatTrimDuration(state.totalDurationMs),
        )

        if (binding.etTrimFileName.text?.toString() != state.outputFileName && !binding.etTrimFileName.hasFocus()) {
            binding.etTrimFileName.setText(state.outputFileName)
        }
        binding.tvTrimDestinationValue.text = state.destination?.displayLabel.orEmpty()
        binding.cbTrashOriginal.isVisible = state.canTrashOriginal
        if (binding.cbTrashOriginal.isChecked != state.moveOriginalToTrash) {
            binding.cbTrashOriginal.isChecked = state.moveOriginalToTrash
        }
        binding.tvReencodeNotice.isVisible = state.willReencode && !state.isLoading
        binding.tvSubtitlesNotice.isVisible = resolved?.metadata?.hasSubtitleTracks == true

        renderProgress(state)
    }

    private fun renderProgress(state: ClipTrimViewModel.UiState) {
        val showProgress = state.isLoading || state.isTrimming
        binding.trimProgressContainer.isVisible = showProgress
        binding.btnTrimSave.isEnabled = !state.isLoading && !state.isTrimming
        binding.btnPickDestination.isEnabled = !state.isLoading && !state.isTrimming
        binding.cbTrashOriginal.isEnabled = !state.isLoading && !state.isTrimming
        binding.etTrimFileName.isEnabled = !state.isLoading && !state.isTrimming
        binding.clipTimelineView.isEnabled = !state.isLoading && !state.isTrimming

        when {
            state.isLoading -> {
                binding.trimProgressBar.isIndeterminate = state.downloadPercent <= 0
                binding.trimProgressBar.progress = state.downloadPercent
                binding.tvTrimProgressStatus.text = getString(
                    R.string.clip_trim_downloading_source,
                    state.downloadPercent,
                )
            }
            state.trimProgress is ClipTrimProgress.Trimming -> {
                val p = state.trimProgress
                binding.trimProgressBar.isIndeterminate = p.percent <= 0
                binding.trimProgressBar.progress = p.percent
                val msgRes = if (p.mode == ClipTrimMode.RE_ENCODE) {
                    R.string.clip_trim_cutting_reencode
                } else {
                    R.string.clip_trim_cutting_lossless
                }
                binding.tvTrimProgressStatus.text = getString(msgRes, p.percent)
                if (p.fallbackNotice) {
                    binding.tvReencodeNotice.isVisible = true
                }
            }
            state.trimProgress is ClipTrimProgress.Uploading -> {
                binding.trimProgressBar.isIndeterminate = true
                binding.tvTrimProgressStatus.text = getString(R.string.clip_trim_uploading_clip)
            }
        }
    }

    private fun unavailableText(reason: ClipUnavailableReason?): String = when (reason) {
        ClipUnavailableReason.LIVE_STREAM -> getString(R.string.clip_trim_error_live_stream)
        ClipUnavailableReason.TOO_SHORT -> getString(R.string.clip_trim_error_too_short)
        ClipUnavailableReason.UNREADABLE, null -> getString(R.string.clip_trim_error_unreadable)
    }

    private fun showDestinationPicker() {
        DestinationPickerDialog(
            context = this,
            lifecycleOwner = this,
            getDestinationsUseCase = viewModel.getDestinationsUseCase,
            currentSelection = viewModel.uiState.value.selectedResourceId,
            title = getString(R.string.clip_trim_destination_picker_title),
            allowClear = true,
            includeLocalFolder = false,
            onResourceSelected = { resource -> viewModel.selectDestination(resource) },
        ).show()
    }

    private fun handleCancelOrBack() {
        if (viewModel.uiState.value.isTrimming) {
            viewModel.cancelActiveTrim()
        } else {
            finish()
        }
    }

    private fun applySafeSystemInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.clipTrimRoot) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(
                left = safe.left,
                top = safe.top,
                right = safe.right,
                bottom = safe.bottom,
            )
            insets
        }
        // The insets pass may already have run before this listener was attached;
        // without an explicit request the bottom actions stay under the navigation bar.
        ViewCompat.requestApplyInsets(binding.clipTrimRoot)
    }

    private fun readSourceFromIntent(): ClipTrimSource? {
        val path = intent.getStringExtra(EXTRA_SOURCE_PATH) ?: return null
        val displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME).orEmpty().ifBlank { path }
        val kindName = intent.getStringExtra(EXTRA_MEDIA_KIND) ?: ClipMediaKind.VIDEO.name
        val kind = ClipMediaKind.entries.firstOrNull { it.name == kindName } ?: ClipMediaKind.VIDEO
        return ClipTrimSource(
            sourcePath = path,
            displayName = displayName,
            mediaKind = kind,
            fileSize = intent.getLongExtra(EXTRA_FILE_SIZE, 0L),
            isLiveStream = intent.getBooleanExtra(EXTRA_IS_LIVE_STREAM, false),
            resourceId = intent.takeIf { it.hasExtra(EXTRA_RESOURCE_ID) }?.getLongExtra(EXTRA_RESOURCE_ID, -1L),
            canTrashOriginal = intent.getBooleanExtra(EXTRA_CAN_TRASH_ORIGINAL, false),
        )
    }

    companion object {
        private const val EXTRA_SOURCE_PATH = "extra_source_path"
        private const val EXTRA_DISPLAY_NAME = "extra_display_name"
        private const val EXTRA_MEDIA_KIND = "extra_media_kind"
        private const val EXTRA_FILE_SIZE = "extra_file_size"
        private const val EXTRA_IS_LIVE_STREAM = "extra_is_live_stream"
        private const val EXTRA_RESOURCE_ID = "extra_resource_id"
        private const val EXTRA_CAN_TRASH_ORIGINAL = "extra_can_trash_original"
        const val EXTRA_RESULT_ORIGINAL_PATH = "extra_result_original_path"
        const val EXTRA_RESULT_REPLACEMENT_PATH = "extra_result_replacement_path"

        fun createIntent(
            context: Context,
            source: ClipTrimSource,
        ): Intent = Intent(context, ClipTrimActivity::class.java).apply {
            putExtra(EXTRA_SOURCE_PATH, source.sourcePath)
            putExtra(EXTRA_DISPLAY_NAME, source.displayName)
            putExtra(EXTRA_MEDIA_KIND, source.mediaKind.name)
            putExtra(EXTRA_FILE_SIZE, source.fileSize)
            putExtra(EXTRA_IS_LIVE_STREAM, source.isLiveStream)
            if (source.resourceId != null) putExtra(EXTRA_RESOURCE_ID, source.resourceId)
            putExtra(EXTRA_CAN_TRASH_ORIGINAL, source.canTrashOriginal)
        }
    }
}
