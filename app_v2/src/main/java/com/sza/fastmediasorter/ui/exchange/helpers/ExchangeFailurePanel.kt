package com.sza.fastmediasorter.ui.exchange.helpers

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
        binding.textExchangeFailureCode.text = activity.getString(R.string.exchange_failure_details_code, failure.code)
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
            setLiveText(binding.textExchangeFailureAdvice, activity.getString(ExchangeMessageText.advice(step)))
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
                scroller.offsetDescendantRectToMyCoords(panel, rect)
                val targetY = if (rect.top <= scroller.paddingTop) 0 else rect.top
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
}
