package com.sza.fastmediasorter.ui.exchange.helpers

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ViewExchangeFailurePanelBinding
import com.sza.fastmediasorter.domain.model.ExchangeCheckStep
import com.sza.fastmediasorter.domain.model.ExchangeDiagnosis
import com.sza.fastmediasorter.ui.diagnostics.LogReviewActivity
import timber.log.Timber

/**
 * The status area of an exchange dialog (contract DEVICE-EXCHANGE 25 item DA): a plain progress line, an input
 * refusal notice, or a failure shown as what happened and what to try, a button for the next step of the ladder,
 * the code behind "Details" and the log export. The code is never the headline; one language is shown at a time.
 */
class ExchangeFailurePanel(
    private val binding: ViewExchangeFailurePanelBinding,
    private val activity: AppCompatActivity,
    private val showHeader: Boolean = true,
    private val isOperatorSurface: Boolean = false,
) {

    private var diagnosis: ExchangeDiagnosis? = null
    private var stepIndex = 0

    init {
        binding.btnExchangeFailureNext.setOnClickListener { showNextStep() }
        binding.btnExchangeFailureDetails.setOnClickListener { toggleCode() }
        binding.btnExchangeFailureSendLog.setOnClickListener { sendLog() }
    }

    fun showProgress(text: CharSequence) {
        showNotice(text, title = null)
    }

    fun showNotice(text: CharSequence, @StringRes title: Int? = null) {
        diagnosis = null
        binding.root.isVisible = true
        applyHeader(title)
        setLiveText(binding.textExchangeFailureWhat, text)
        binding.textExchangeFailureAdvice.isVisible = false
        binding.textExchangeFailureAdvice.text = null
        binding.textExchangeFailureCode.isVisible = false
        binding.layoutExchangeFailureActions.isVisible = false
        bringIntoView()
    }

    fun showFailure(failure: ExchangeDiagnosis) {
        if (failure == diagnosis) return
        diagnosis = failure
        stepIndex = 0
        Timber.i("Exchange failure shown: code=%s steps=%d", failure.code, failure.steps.size)
        binding.root.isVisible = true
        applyHeader(ExchangeMessageText.title(failure.message))
        setLiveText(binding.textExchangeFailureWhat, activity.getString(ExchangeMessageText.what(failure.message)))
        binding.textExchangeFailureCode.text = formatDetails(activity, failure)
        binding.textExchangeFailureCode.isVisible = false
        binding.layoutExchangeFailureActions.isVisible = true
        renderStep()
        bringIntoView()
    }

    fun hide() {
        diagnosis = null
        binding.root.isVisible = false
        binding.headerExchangeFailure.isVisible = false
        binding.textExchangeFailureWhat.text = null
        binding.textExchangeFailureAdvice.text = null
    }

    private fun applyHeader(@StringRes title: Int?) {
        binding.headerExchangeFailure.isVisible = showHeader && title != null
        if (showHeader && title != null) binding.textExchangeFailureTitle.setText(title)
    }

    private fun renderStep() {
        val steps = diagnosis?.steps.orEmpty()
        val step = steps.getOrNull(stepIndex)
        binding.textExchangeFailureAdvice.isVisible = step != null
        if (step != null) {
            val adviceRes = if (isOperatorSurface && step == ExchangeCheckStep.OPERATOR) {
                R.string.exchange_step_operator_self
            } else {
                ExchangeMessageText.advice(step)
            }
            setLiveText(binding.textExchangeFailureAdvice, activity.getString(adviceRes))
        } else {
            binding.textExchangeFailureAdvice.text = null
        }
        binding.btnExchangeFailureNext.isVisible = stepIndex + 1 < steps.size
    }

    private fun showNextStep() {
        stepIndex++
        renderStep()
    }

    private fun toggleCode() {
        binding.textExchangeFailureCode.isVisible = !binding.textExchangeFailureCode.isVisible
    }

    /** S5133: the log goes out through the review screen like every other send of the archive. */
    private fun sendLog() {
        activity.startActivity(
            LogReviewActivity.createIntent(
                activity,
                subject = activity.getString(R.string.export_logs_subject),
                body = activity.getString(R.string.crash_report_email_body_intro),
            )
        )
    }

    private fun setLiveText(target: TextView, text: CharSequence) {
        val unchanged = target.text?.toString() == text.toString()
        target.text = text
        if (unchanged) target.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    private fun bringIntoView() {
        val panel = binding.root
        panel.post {
            if (!panel.isVisible) return@post
            val scroller = findScrollParent(panel)
            val rect = Rect(0, 0, panel.width, panel.height)
            if (scroller != null) {
                // Release focus from lower form inputs so ScrollView layout does not snap back down.
                scroller.findFocus()?.clearFocus()
                scroller.offsetDescendantRectToMyCoords(panel, rect)
                val targetY = (rect.top + scroller.scrollY - scroller.paddingTop).coerceAtLeast(0)
                scroller.scrollTo(0, targetY)
            } else {
                panel.requestRectangleOnScreen(rect, true)
            }
        }
    }

    private fun findScrollParent(view: View): ViewGroup? {
        var current = view.parent
        while (current is ViewGroup) {
            if (current is ScrollView || current is NestedScrollView) return current
            current = current.parent
        }
        return null
    }

    companion object {
        fun formatDetails(context: Context, failure: ExchangeDiagnosis): String {
            val codeLine = context.getString(R.string.exchange_failure_details_code, failure.code)
            val pinned = failure.pinnedFingerprint?.takeIf { it.isNotBlank() }
            val presented = failure.presentedFingerprint?.takeIf { it.isNotBlank() }
            val fingerprintsLine = if (pinned != null && presented != null) {
                context.getString(R.string.exchange_failure_certificate_fingerprints, pinned, presented)
            } else {
                null
            }
            return formatDetails(codeLine, fingerprintsLine, presentedOnly = presented.takeIf { pinned == null })
        }

        internal fun formatDetails(
            codeLine: String,
            fingerprintsLine: String?,
            presentedOnly: String?,
        ): String = when {
            !fingerprintsLine.isNullOrBlank() -> "$codeLine\n$fingerprintsLine"
            !presentedOnly.isNullOrBlank() -> "$codeLine\n$presentedOnly"
            else -> codeLine
        }
    }
}
