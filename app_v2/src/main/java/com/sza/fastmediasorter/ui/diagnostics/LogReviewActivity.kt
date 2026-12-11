package com.sza.fastmediasorter.ui.diagnostics

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.theme.ColorThemePrefs
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.databinding.ActivityLogReviewBinding
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.diagnostics.helpers.LogHandoffManager
import com.sza.fastmediasorter.ui.diagnostics.helpers.LogHandoffOutcome
import com.sza.fastmediasorter.ui.diagnostics.helpers.LogHandoffRequest
import com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint

/**
 * S5133: the pre-send review every log send opens (DIAGNOSTIC-REPORT 0.16 items 1, 3 and 4). A screen rather
 * than a dialog because the watch-report notification starts it from a background service, and the last
 * rung of the ladder needs an activity result.
 */
@AndroidEntryPoint
class LogReviewActivity : AppCompatActivity() {

    // Not a BaseActivity, so the locale wrapper is applied directly, as in SystemInfoActivity.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    private val viewModel: LogReviewViewModel by viewModels()
    private lateinit var binding: ActivityLogReviewBinding
    private lateinit var handoff: LogHandoffManager
    private var initialFocusPending = false
    private val entryAdapter = LogReviewEntryAdapter(
        onEntryClick = { entry -> viewModel.onEntrySelected(entry.name) },
        onIncludedChange = { entry, included -> viewModel.onEntryIncludedChanged(entry.name, included) },
    )

    private val saveDocument = registerForActivityResult(
        ActivityResultContracts.CreateDocument(LogHandoffManager.ARCHIVE_MIME)
    ) { destination -> viewModel.onSaveDocumentChosen(destination) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ColorThemePrefs.applyThemeOverlay(this)
        binding = ActivityLogReviewBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsetPadding()
        binding.logReviewToolbar.setUpNavigation(this)
        handoff = LogHandoffManager(this)

        binding.rvLogReviewEntries.layoutManager = LinearLayoutManager(this)
        binding.rvLogReviewEntries.adapter = entryAdapter
        binding.etLogReviewDescription.doAfterTextChanged {
            viewModel.onDescriptionChanged(it?.toString().orEmpty())
        }
        binding.tvLogReviewMessageRow.setOnClickListener { showMessage() }
        binding.btnLogReviewSendToAuthor.setOnClickListener { send(handoff::sendToAuthor) }
        binding.btnLogReviewShare.setOnClickListener { send(handoff::share) }
        binding.btnLogReviewSaveToFile.setOnClickListener { startSave() }
        binding.btnLogReviewCancel.setOnClickListener { viewModel.onCancel() }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = viewModel.onCancel()
            }
        )

        initialFocusPending = savedInstanceState == null
        collectOnLifecycle(viewModel.state) { state -> render(state) }
        collectOnLifecycle(viewModel.events) { event -> handle(event) }
    }

    private fun render(state: LogReviewUiState) {
        val ready = state.ready
        binding.tvLogReviewArchiveName.text = when {
            state.loading -> getString(R.string.log_review_building)
            state.buildFailed -> getString(R.string.log_review_build_failed)
            else -> state.archiveName
        }
        binding.tvLogReviewArchiveSize.isVisible = state.archiveName != null
        binding.tvLogReviewArchiveSize.text =
            getString(R.string.log_review_size, Formatter.formatShortFileSize(this, state.archiveBytes))
        binding.btnLogReviewSendToAuthor.isEnabled = ready
        binding.btnLogReviewShare.isEnabled = ready
        // A failed build leaves no archive to save; the message text still goes by mail or share.
        binding.btnLogReviewSaveToFile.isEnabled = ready && !state.buildFailed
        entryAdapter.submitList(state.entries.map { LogReviewRow(it, included = it.name !in state.leftOut) })
        // The button is disabled while the archive builds and cannot take focus until then.
        if (ready && initialFocusPending) {
            initialFocusPending = false
            binding.btnLogReviewSendToAuthor.requestFocus()
        }
    }

    private fun handle(event: LogReviewEvent) {
        when (event) {
            LogReviewEvent.NoLogs -> {
                Toast.makeText(this, R.string.export_logs_no_files, Toast.LENGTH_SHORT).show()
                finish()
            }
            LogReviewEvent.Finish -> finish()
            is LogReviewEvent.ShowPreview -> showPreview(event)
            LogReviewEvent.PreviewUnavailable ->
                Toast.makeText(this, R.string.log_review_preview_unavailable, Toast.LENGTH_LONG).show()
            LogReviewEvent.SaveDone -> {
                Toast.makeText(this, R.string.save_logs_success, Toast.LENGTH_SHORT).show()
                finish()
            }
            LogReviewEvent.SaveFailed -> Toast.makeText(this, R.string.save_logs_failed, Toast.LENGTH_LONG).show()
            LogReviewEvent.SelectionFailed ->
                Toast.makeText(this, R.string.log_review_leave_out_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** After a mail or chooser launch the screen stays, so the user can come back and pick another way. */
    private fun send(rung: (LogHandoffRequest) -> LogHandoffOutcome) {
        val request = viewModel.handoffRequest() ?: return
        when (rung(request)) {
            LogHandoffOutcome.OPENED -> viewModel.onHandedOff()
            LogHandoffOutcome.NEEDS_SAVE -> startSave()
        }
    }

    private fun startSave() {
        val name = viewModel.archiveFileName()
        if (name != null && handoff.canSaveDocument()) {
            saveDocument.launch(name)
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.log_review_title)
                .setMessage(R.string.log_review_nothing_can_receive)
                .setPositiveButton(R.string.ok, null)
                .showBoundTo(this)
        }
    }

    private fun showMessage() {
        ScrollableTextDialog.show(
            context = this,
            title = getString(R.string.log_review_message_row),
            message = viewModel.outgoingMessage(),
            showShare = false,
            showSave = false,
        )
    }

    private fun showPreview(event: LogReviewEvent.ShowPreview) {
        val text = if (event.partial) {
            getString(R.string.log_review_preview_partial) + "\n\n" + event.text
        } else {
            event.text
        }
        ScrollableTextDialog.show(
            context = this,
            title = event.title,
            message = text,
            monospace = true,
            showShare = false,
            showSave = false,
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_F1 &&
            HelpOpenManager.openIfPresent(this, LogReviewActivity::class.java.simpleName, null)
        ) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        internal const val EXTRA_SUBJECT = "extra_log_review_subject"
        internal const val EXTRA_BODY = "extra_log_review_body"
        internal const val EXTRA_FALLBACK_TEXT = "extra_log_review_fallback_text"

        /** [fallbackText] travels in the message only when the archive cannot be built (a crash report). */
        fun createIntent(context: Context, subject: String, body: String, fallbackText: String? = null): Intent =
            Intent(context, LogReviewActivity::class.java).apply {
                putExtra(EXTRA_SUBJECT, subject)
                putExtra(EXTRA_BODY, body)
                if (fallbackText != null) putExtra(EXTRA_FALLBACK_TEXT, fallbackText)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}
