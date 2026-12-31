package com.sza.fastmediasorter.ui.feedback

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CameraDevicePresence
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.theme.ColorThemePrefs
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.databinding.ActivityFeedbackBinding
import com.sza.fastmediasorter.ui.common.helpers.DraftExitConfirmManager
import com.sza.fastmediasorter.ui.feedback.helpers.FeedbackFolderPanelManager
import com.sza.fastmediasorter.ui.feedback.helpers.FeedbackImageInputManager
import com.sza.fastmediasorter.ui.feedback.helpers.FeedbackLogPreviewManager
import com.sza.fastmediasorter.ui.feedback.helpers.FeedbackSendToManager
import com.sza.fastmediasorter.ui.settings.ticket.TicketRow
import com.sza.fastmediasorter.ui.settings.ticket.TicketRowAdapter
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketAttachmentPickerManager
import com.sza.fastmediasorter.ui.settings.ticket.helpers.TicketVoiceRecordManager
import com.sza.fastmediasorter.ui.settings.ticket.logArchiveSubtitle
import com.sza.fastmediasorter.ui.share.SendToMenuManager
import com.sza.fastmediasorter.utils.applySystemBarAndKeyboardInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/**
 * S4573: host of the Send feedback sub-program - text, pictures and a voice note in one form. The
 * state lives in [FeedbackComposerViewModel] and the picture sources in [FeedbackImageInputManager];
 * this class only wires views and activity results.
 */
@AndroidEntryPoint
class FeedbackActivity : AppCompatActivity() {

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject
    lateinit var sendToMenuManager: SendToMenuManager

    @Inject
    lateinit var voice: TicketVoiceRecordManager

    private val viewModel: FeedbackComposerViewModel by viewModels()
    private lateinit var binding: ActivityFeedbackBinding
    private lateinit var sendTo: FeedbackSendToManager
    private lateinit var images: FeedbackImageInputManager
    private var voiceJob: Job? = null
    private var pendingPhoto: File? = null

    private val pickImages = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) lifecycleScope.launch { viewModel.addAttachments(images.fromPicker(uris)) }
    }

    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val file = pendingPhoto
        pendingPhoto = null
        if (file != null && saved) {
            lifecycleScope.launch { images.fromPhoto(file)?.let { viewModel.addAttachments(listOf(it)) } }
        }
    }

    private val askMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startVoice() else viewModel.notify(FeedbackNotice.VoiceFailed)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ColorThemePrefs.applyThemeOverlay(this)
        binding = ActivityFeedbackBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarAndKeyboardInsetPadding()
        images = FeedbackImageInputManager(this)
        // The camera result can arrive after a recreation that happened while the camera app was in front;
        // without the restored target that photo would be dropped.
        pendingPhoto = savedInstanceState?.getString(KEY_PENDING_PHOTO)?.let { File(it) }

        val inputs = binding.feedbackInputs
        val logPreview = FeedbackLogPreviewManager(this, ioDispatcher)
        val attachments = TicketRowAdapter(onOpen = { row -> logPreview.show(Uri.parse(row.id)) }) { row ->
            viewModel.removeAttachment(row.id)
        }
        inputs.feedbackAttachmentList.layoutManager = LinearLayoutManager(this)
        inputs.feedbackAttachmentList.adapter = attachments
        val exit = DraftExitConfirmManager(this, ::hasDraft)
        exit.interceptBack()
        binding.feedbackToolbar.setNavigationOnClickListener { exit.leave() }
        inputs.feedbackPasteButton.setOnClickListener { pasteImage() }
        inputs.feedbackPickButton.setOnClickListener {
            pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        val hasCamera = CameraDevicePresence.hasCameraDevice(this)
        inputs.feedbackPhotoButton.isEnabled = hasCamera
        if (!hasCamera) {
            val reason = getString(R.string.camera_capture_error_no_camera_app)
            TooltipCompat.setTooltipText(inputs.feedbackPhotoButton, reason)
        }
        inputs.feedbackPhotoButton.setOnClickListener { startPhoto() }
        val voiceAvailable = voice.isAvailable()
        inputs.feedbackVoiceButton.isEnabled = voiceAvailable
        inputs.feedbackVoiceUnavailableText.isVisible = !voiceAvailable
        if (!voiceAvailable) {
            val reason = getString(R.string.feedback_voice_unavailable)
            inputs.feedbackVoiceButton.contentDescription = reason
            TooltipCompat.setTooltipText(inputs.feedbackVoiceButton, reason)
        }
        inputs.feedbackVoiceButton.setOnClickListener { toggleVoice() }
        inputs.feedbackLogsButton.setOnClickListener { viewModel.attachLogs() }
        sendTo = FeedbackSendToManager(this, sendToMenuManager)
        val folders = FeedbackFolderPanelManager(inputs, viewModel::chooseFolder)
        inputs.feedbackSendButton.setOnClickListener {
            viewModel.send(binding.feedbackTextInput.text?.toString().orEmpty())
        }
        collectOnLifecycle(viewModel.folders, block = folders::render)

        collectOnLifecycle(viewModel.state) { state ->
            attachments.submitList(
                state.attachments.map { source ->
                    val logSubtitle = source.logArchiveSubtitle(this)
                    val openLabel = logSubtitle?.let { getString(R.string.feedback_logs_open) }
                    TicketRow(
                        id = source.uri,
                        title = source.displayName,
                        subtitle = logSubtitle?.let { "$it\n$openLabel" },
                        restoreLabel = openLabel,
                        removeLabel = getString(R.string.feedback_remove_attachment, source.displayName),
                    )
                },
            )
            inputs.feedbackAttachmentsEmpty.isVisible = state.attachments.isEmpty()
            inputs.feedbackSendButton.isEnabled = !state.busy
            inputs.feedbackLogsButton.isEnabled = !state.busy && !state.buildingLogs
            state.notice?.let { notice ->
                showNotice(notice)
                viewModel.consumeNotice()
            }
            state.handoff?.let { handoff ->
                viewModel.consumeHandoff()
                if (handoff.clearForm) binding.feedbackTextInput.text = null
                sendTo.show(handoff)
            }
        }
    }

    override fun onDestroy() {
        voiceJob?.cancel()
        if (::voice.isInitialized) voice.release()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingPhoto?.let { outState.putString(KEY_PENDING_PHOTO, it.absolutePath) }
    }

    private fun hasDraft(): Boolean =
        !binding.feedbackTextInput.text.isNullOrBlank() ||
            viewModel.state.value.attachments.isNotEmpty() ||
            voice.isRecording

    private fun pasteImage() {
        lifecycleScope.launch {
            val source = images.fromClipboard()
            if (source == null) {
                viewModel.notify(FeedbackNotice.NoImageInClipboard)
            } else {
                viewModel.addAttachments(listOf(source))
            }
        }
    }

    private fun startPhoto() {
        lifecycleScope.launch {
            val (file, uri) = images.newPhotoTarget()
            pendingPhoto = file
            try {
                takePhoto.launch(uri)
            } catch (error: ActivityNotFoundException) {
                Timber.w(error, "Feedback camera capture: no camera app handles the photo intent")
                pendingPhoto = null
                viewModel.notify(FeedbackNotice.NoCamera)
            }
        }
    }

    private fun startVoice() {
        if (voiceJob?.isActive == true) return
        voiceJob = lifecycleScope.launch {
            if (voice.start()) renderRecording(true) else viewModel.notify(FeedbackNotice.VoiceFailed)
        }
    }

    private fun toggleVoice() {
        if (!voice.isAvailable() || voiceJob?.isActive == true) return
        if (!voice.isRecording) {
            askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        voiceJob = lifecycleScope.launch {
            val file = voice.stop()
            renderRecording(false)
            if (file == null) {
                viewModel.notify(FeedbackNotice.VoiceFailed)
            } else {
                viewModel.addAttachments(listOf(TicketAttachmentPickerManager(this@FeedbackActivity).voiceNote(file)))
            }
        }
    }

    private fun renderRecording(recording: Boolean) {
        val inputs = binding.feedbackInputs
        inputs.feedbackRecordingText.isVisible = recording
        val label = getString(if (recording) R.string.feedback_stop_voice else R.string.feedback_record_voice)
        inputs.feedbackVoiceButton.setIconResource(if (recording) R.drawable.ic_stop else R.drawable.ic_microphone)
        inputs.feedbackVoiceButton.setText(if (recording) R.string.stop else R.string.ticket_inbox_voice_caption)
        inputs.feedbackVoiceButton.contentDescription = label
        TooltipCompat.setTooltipText(inputs.feedbackVoiceButton, label)
    }

    private fun showNotice(notice: FeedbackNotice) {
        val message = when (notice) {
            FeedbackNotice.NoImageInClipboard -> getString(R.string.feedback_no_image_in_clipboard)
            FeedbackNotice.VoiceFailed -> getString(R.string.feedback_voice_failed)
            FeedbackNotice.Empty -> getString(R.string.feedback_empty)
            FeedbackNotice.Queued -> getString(R.string.feedback_queued)
            FeedbackNotice.NoLogs -> getString(R.string.feedback_no_logs)
            FeedbackNotice.LogsFailed -> getString(R.string.feedback_logs_failed)
            FeedbackNotice.NoCamera -> getString(R.string.camera_capture_error_no_camera_app)
            is FeedbackNotice.PacketTooLarge ->
                getString(R.string.ticket_inbox_too_large, notice.maxMb, notice.excessMb)
            is FeedbackNotice.TooManyFiles ->
                getString(R.string.ticket_inbox_too_many_files, notice.maxFiles, notice.excessFiles)
            is FeedbackNotice.StageFailed -> getString(R.string.feedback_stage_failed, notice.reason)
        }
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
    }

    companion object {
        private const val KEY_PENDING_PHOTO = "feedback_pending_photo"

        fun createIntent(context: Context): Intent = Intent(context, FeedbackActivity::class.java)
    }
}
