package com.sza.fastmediasorter.ui.dialog

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.usecase.FileOperationProgress
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferProgressSnapshot
import com.sza.fastmediasorter.ui.browse.transfer.transferBytePercentOrNull
import com.sza.fastmediasorter.ui.browse.transfer.transferOverallPercent
import com.sza.fastmediasorter.util.findLifecycleOwner
import timber.log.Timber
import java.text.DecimalFormat

/**
 * Progress dialog for file operations (copy, move, delete)
 * Shows current file being processed, progress percentage, and transfer speed
 * Supports cancellation via callback
 */
@android.annotation.SuppressLint("SetTextI18n")
class FileOperationProgressDialog(
    context: Context,
    private val operationType: String, // "Copying", "Moving", "Deleting"
    private val onCancel: (() -> Unit)? = null, // Callback when user clicks cancel
    private val onBackground: (() -> Unit)? = null,
) : Dialog(context) {

    private lateinit var tvTitle: TextView
    private lateinit var tvCurrentFile: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var tvOverallPercent: TextView
    private lateinit var tvEta: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnCancel: android.widget.Button
    private lateinit var btnBackground: android.widget.Button

    private var totalOperationBytes: Long = 0L

    private val sizeFormatter = DecimalFormat("#,##0.##")

    private var startTime: Long = 0
    private var lastUpdateTime: Long = 0
    private var isStarted: Boolean = false

    // S1027: only log Processing when the file changes, not on every byte-progress tick.
    private var lastLoggedIndex: Int = -1
    private val SHOW_DELAY_MS = 2000L
    private val UPDATE_INTERVAL_MS = 3000L

    private val showHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var hostObserver: DefaultLifecycleObserver? = null

    private val showRunnable = Runnable {
        if (context.isDialogHostGone()) {
            Timber.w("FileOperationProgressDialog: host gone before the delayed show, skipping it")
        } else if (!isShowing) {
            try {
                super.show()
                android.widget.Toast.makeText(
                    context,
                    context.getString(R.string.please_wait),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            } catch (e: Exception) {
                Timber.e(e, "Error showing progress dialog")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Timber.d("S5256: landscape copy progress dialog onCreate")
        val dialogRoot = android.widget.FrameLayout(context)
        val view = LayoutInflater.from(context).inflate(
            R.layout.dialog_file_operation_progress,
            dialogRoot,
            false
        )

        tvTitle = view.findViewById(R.id.tvProgressTitle)
        tvCurrentFile = view.findViewById(R.id.tvCurrentFile)
        tvProgress = view.findViewById(R.id.tvProgressText)
        tvSpeed = view.findViewById(R.id.tvSpeed)
        tvOverallPercent = view.findViewById(R.id.tvOverallPercent)
        tvEta = view.findViewById(R.id.tvEta)
        progressBar = view.findViewById(R.id.progressBar)
        btnCancel = view.findViewById(R.id.btnCancel)
        btnBackground = view.findViewById(R.id.btnBackground)
        btnBackground.visibility = if (onBackground != null) android.view.View.VISIBLE else android.view.View.GONE

        // S0266: initialise visible fields with "Preparing.." so cloud downloads (which only emit
        // their first Processing event after seconds of warm-up) never show layout-tool placeholders.
        tvCurrentFile.text = context.getString(R.string.file_operation_progress_preparing)
        tvProgress.text = ""
        tvSpeed.text = ""
        tvOverallPercent.text = ""
        tvEta.text = ""

        tvTitle.text = operationType

        btnCancel.setOnClickListener {
            onCancel?.invoke()
            dismiss()
        }
        btnBackground.setOnClickListener {
            onBackground?.invoke()
            dismiss()
        }

        setContentView(view)
        setCancelable(false)
        setCanceledOnTouchOutside(false)
    }

    fun startShowTimer(showImmediately: Boolean = false) {
        if (showImmediately) {
            showRunnable.run()
        } else {
            showHandler.postDelayed(showRunnable, SHOW_DELAY_MS)
            bindPendingShowToHost()
        }
    }

    // A caller that never dismisses, or whose host dies inside the delay, must not get a late show.
    private fun bindPendingShowToHost() {
        val host = context.findLifecycleOwner() ?: return
        if (hostObserver != null) return
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                showHandler.removeCallbacks(showRunnable)
                detachHostObserver()
            }
        }
        hostObserver = observer
        host.lifecycle.addObserver(observer)
    }

    private fun detachHostObserver() {
        val observer = hostObserver ?: return
        hostObserver = null
        // LifecycleRegistry refuses an off-main-thread removal, and dismiss() is callable from any thread.
        showHandler.post { context.findLifecycleOwner()?.lifecycle?.removeObserver(observer) }
    }

    override fun dismiss() {
        showHandler.removeCallbacks(showRunnable)
        detachHostObserver()
        super.dismiss()
    }

    // Cache last received progress so we can apply it when dialog finally shows
    private var pendingProgress: FileOperationProgress.Processing? = null

    // Delayed show means progress callbacks can arrive before onCreate inflates the layout.
    private fun hasSummaryViews(): Boolean =
        ::tvOverallPercent.isInitialized && ::tvEta.isInitialized

    fun updateProgress(progress: FileOperationProgress) {
        when (progress) {
            is FileOperationProgress.Starting -> {
                Timber.d("FileOperationProgressDialog: Starting - ${progress.totalFiles} files")
                startTime = System.currentTimeMillis()
                isStarted = true
                totalOperationBytes = progress.totalOperationBytes
                lastUpdateTime = 0L
                if (hasSummaryViews()) {
                    tvOverallPercent.text = ""
                    tvEta.text = ""
                }
            }
            is FileOperationProgress.Processing -> {
                if (!isStarted) {
                    startTime = System.currentTimeMillis()
                    isStarted = true
                }

                val currentTime = System.currentTimeMillis()

                // Always cache latest state so dialog shows correct data when it appears
                pendingProgress = progress

                // Apply to UI: always update when file changes (speedBytesPerSecond == 0 means onFileStarted),
                // throttle byte-level updates to avoid flooding the UI
                val isFileChange = progress.speedBytesPerSecond == 0L && progress.bytesTransferred == 0L
                if (isShowing && (isFileChange || currentTime - lastUpdateTime > UPDATE_INTERVAL_MS)) {
                    lastUpdateTime = currentTime
                    applyProgressToUI(progress)
                }
            }
            is FileOperationProgress.Completed -> {
                Timber.d("FileOperationProgressDialog: Completed")
                if (isShowing && hasSummaryViews()) {
                    progressBar.progress = 100
                    tvOverallPercent.text = "100%"
                    tvEta.text = ""
                }
                dismiss()
            }
        }
    }

    fun updateSnapshot(snapshot: BrowseFileTransferProgressSnapshot) {
        totalOperationBytes = snapshot.totalOperationBytes
        val processing = FileOperationProgress.Processing(
            currentFile = snapshot.currentFile,
            currentIndex = snapshot.currentIndex,
            totalFiles = snapshot.totalFiles,
            bytesTransferred = snapshot.bytesTransferred,
            totalBytes = snapshot.totalBytes,
            speedBytesPerSecond = snapshot.speedBytesPerSecond,
            completedOperationBytes = snapshot.completedOperationBytes,
        )
        pendingProgress = processing
        if (!isStarted) {
            isStarted = true
            startTime = System.currentTimeMillis()
        }
        if (isShowing) {
            applyProgressToUI(processing)
        }
    }

    private fun applyProgressToUI(progress: FileOperationProgress.Processing) {
        if (progress.currentIndex != lastLoggedIndex) {
            lastLoggedIndex = progress.currentIndex
            val fileNo = progress.currentIndex + 1
            Timber.d("FileOpProgress: Processing ${progress.currentFile} ($fileNo/${progress.totalFiles})")
        }

        val overallPercent = transferBytePercentOrNull(progress.completedOperationBytes, totalOperationBytes)

        val remainingBytes = if (totalOperationBytes > 0L) totalOperationBytes - progress.completedOperationBytes else 0L
        val etaSeconds = if (progress.speedBytesPerSecond > 0L && remainingBytes > 0L) {
            remainingBytes / progress.speedBytesPerSecond
        } else {
            -1L
        }

        progressBar.isIndeterminate = false
        progressBar.max = 100
        progressBar.progress = transferOverallPercent(
            completedOperationBytes = progress.completedOperationBytes,
            totalOperationBytes = totalOperationBytes,
            currentIndex = progress.currentIndex,
            totalFiles = progress.totalFiles,
        )

        tvProgress.text = "${progress.currentIndex + 1} / ${progress.totalFiles}"
        tvCurrentFile.text = progress.currentFile
        tvOverallPercent.text = if (overallPercent != null) "$overallPercent%" else ""
        tvEta.text = if (etaSeconds > 0L && overallPercent != null) formatEta(etaSeconds) else ""
        tvOverallPercent.contentDescription = "${overallPercent ?: "-"}%"

        if (progress.speedBytesPerSecond > 0) {
            tvSpeed.text = formatSpeed(progress.speedBytesPerSecond)
        } else {
            tvSpeed.text = ""
        }
    }

    private fun formatEta(etaSeconds: Long): String {
        return when {
            etaSeconds < 60L -> "< 1 min"
            etaSeconds < 3600L -> "~${etaSeconds / 60}m ${etaSeconds % 60}s"
            else -> "~${etaSeconds / 3600}h ${(etaSeconds % 3600) / 60}m"
        }
    }

    override fun onStart() {
        super.onStart()
        // Set dialog width to 90% of screen width - default Dialog window is too narrow
        window?.setLayout(
            (context.resources.displayMetrics.widthPixels * 0.90).toInt(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT
        )
        // Apply any progress that arrived before the dialog was shown
        pendingProgress?.let { applyProgressToUI(it) }
    }

    private fun formatSpeed(bytesPerSecond: Long): String {
        return when {
            bytesPerSecond < 1024 -> "${sizeFormatter.format(bytesPerSecond)} B/s"
            bytesPerSecond < 1024 * 1024 -> "${sizeFormatter.format(bytesPerSecond / 1024.0)} KB/s"
            bytesPerSecond < 1024 * 1024 * 1024 -> "${sizeFormatter.format(bytesPerSecond / (1024.0 * 1024.0))} MB/s"
            else -> "${sizeFormatter.format(bytesPerSecond / (1024.0 * 1024.0 * 1024.0))} GB/s"
        }
    }

    companion object {
        fun show(
            context: Context,
            operationType: String,
            onCancel: (() -> Unit)? = null,
            onBackground: (() -> Unit)? = null,
            showImmediately: Boolean = false,
        ): FileOperationProgressDialog {
            val dialog = FileOperationProgressDialog(context, operationType, onCancel, onBackground)
            dialog.startShowTimer(showImmediately = showImmediately)
            return dialog
        }
    }
}

/**
 * True when the activity behind this context is finishing or destroyed, or its lifecycle owner is
 * destroyed: a window shown against such a host leaks it or throws `BadTokenException`.
 */
internal fun Context.isDialogHostGone(): Boolean {
    val ownerDestroyed = findLifecycleOwner()?.lifecycle?.currentState == Lifecycle.State.DESTROYED
    val activity = generateSequence(this) { (it as? ContextWrapper)?.baseContext }
        .filterIsInstance<Activity>()
        .firstOrNull()
    return ownerDestroyed || activity?.isFinishing == true || activity?.isDestroyed == true
}
