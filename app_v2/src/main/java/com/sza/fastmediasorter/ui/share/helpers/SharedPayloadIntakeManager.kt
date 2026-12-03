package com.sza.fastmediasorter.ui.share.helpers

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What the intake asks of the screen: keep the staged files, offer them a destination, or give up. */
class SharedPayloadScreen(
    val hold: (List<File>) -> Unit,
    val proceed: (List<File>) -> Unit,
    val decline: () -> Unit,
)

/**
 * S5123: turns the payload of an incoming share into staged files and says what it did not take.
 * [stagingDirectory] is read lazily, on the IO dispatcher, because creating it touches the disk.
 */
class SharedPayloadIntakeManager(
    private val activity: AppCompatActivity,
    dialogContext: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val stagingDirectory: () -> File,
    private val screen: SharedPayloadScreen,
) {

    private val stagingManager by lazy {
        SharedPayloadStagingManager(
            contentResolver = activity.contentResolver,
            stagingDirectory = stagingDirectory(),
            ioDispatcher = ioDispatcher,
            privateDirectories = listOfNotNull(
                ContextCompat.getDataDir(activity),
                ContextCompat.createDeviceProtectedStorageContext(activity)?.let { ContextCompat.getDataDir(it) },
            ),
        )
    }

    private val noticeManager = SharedPayloadNoticeManager(activity, dialogContext)

    @Suppress("DEPRECATION") // getParcelableExtra deprecated in API 33; minSdk 26 needs the old path
    fun streams(intent: Intent): List<Uri> = when {
        intent.action == Intent.ACTION_SEND_MULTIPLE ->
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.filterNotNull().orEmpty()
        intent.hasExtra(Intent.EXTRA_STREAM) -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
        else -> emptyList()
    }

    // S1195: suspend, not plain - it copies shared streams to disk and is only ever entered from
    // withContext(ioDispatcher). Declaring that makes the confinement checkable at this level
    // instead of one caller further out.
    suspend fun stage(intent: Intent, streams: List<Uri>, text: String?): ShareStagingResult =
        if (streams.isEmpty()) {
            ShareStagingResult(listOfNotNull(text?.let { stageText(intent, it) }), emptyMap())
        } else {
            stagingManager.stage(streams)
        }

    /**
     * A [message] sent with files is neither dropped nor added unasked. When no file survived staging it
     * is the whole payload, and the destination dialog is its confirmation.
     */
    fun offer(intent: Intent, staged: ShareStagingResult, message: String?) {
        noticeManager.reportSkipped(staged.skipped)
        val files = staged.files
        when {
            message != null && files.isEmpty() -> saveMessage(intent, message, files)
            message != null -> {
                // Held already, so that declining or leaving the screen deletes the staged copies.
                screen.hold(files)
                noticeManager.askAboutMessage(
                    message = message,
                    onSave = { saveMessage(intent, message, files) },
                    onFilesOnly = { screen.proceed(files) },
                    onDeclined = screen.decline,
                )
            }
            else -> {
                if (files.isEmpty() && staged.skipped.isEmpty()) {
                    Toast.makeText(activity, R.string.receive_share_no_content, Toast.LENGTH_SHORT).show()
                }
                screen.proceed(files)
            }
        }
    }

    /** The text that came with [links], or null when there is none worth keeping. */
    fun linkMessage(intent: Intent, text: String, links: List<String>): LinkMessage? =
        SharedPayloadText.besidesLinks(text, links)?.let { rest ->
            LinkMessage(
                preview = SharedPayloadNoticeManager.preview(rest),
                onSaveAsFile = { saveMessage(intent, text, emptyList()) },
            )
        }

    private fun saveMessage(intent: Intent, message: String, files: List<File>) {
        activity.lifecycleScope.launch {
            val note = runCatching { withContext(ioDispatcher) { stageText(intent, message) } }
                .onFailure { it.errorUnlessCancellation("SharedPayloadIntakeManager: failed to stage the message") }
                .getOrNull()
            if (note == null) {
                Toast.makeText(activity, R.string.receive_share_cache_failed, Toast.LENGTH_LONG).show()
            }
            screen.proceed(files + listOfNotNull(note))
        }
    }

    private suspend fun stageText(intent: Intent, text: String): File = stagingManager.stageText(
        text = text,
        name = SharedPayloadText.fileName(activity.referrer?.host, intent.getStringExtra(Intent.EXTRA_SUBJECT)),
    )
}
