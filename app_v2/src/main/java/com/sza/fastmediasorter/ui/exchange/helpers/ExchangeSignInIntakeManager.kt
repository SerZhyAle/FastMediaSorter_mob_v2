package com.sza.fastmediasorter.ui.exchange.helpers

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.addTextChangedListener
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogExchangeSignInBinding
import com.sza.fastmediasorter.domain.model.ExchangeConnectionString
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringResult
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.ui.common.support.MediaExchangePortalLinks
import com.sza.fastmediasorter.ui.exchange.ExchangeIntakeOutcome
import com.sza.fastmediasorter.ui.exchange.MyDevicesViewModel

/**
 * S4155: the intake half of the quick sign-in dialog - the paste field, the three actions and the summary of the
 * server a string named. It fills address and login, never the password, and applies nothing by itself: the
 * user still presses "Sign in". The string's fingerprint travels only as the pin of the address it came with,
 * so editing the address drops it.
 *
 * S4223: it also owns the form's mode. An invitation string, or the "invitation password" row, turns sign-in into
 * registration (19 items AQ and AR): the pairing-code row hides, the password is asked twice, and
 * [onRegisterModeChanged] lets the dialog relabel its button. The invitation lives only in [filled].
 */
class ExchangeSignInIntakeManager(
    private val activity: AppCompatActivity,
    private val binding: DialogExchangeSignInBinding,
    private val viewModel: MyDevicesViewModel,
    private val launchers: ExchangeIntakeLaunchers,
    private val status: ExchangeFailurePanel,
    private val onRegisterModeChanged: (Boolean) -> Unit = {},
) {

    private var filled: ExchangeConnectionString? = null

    private var intakeWatcher: TextWatcher? = null

    /** The one-time invitation of the filled invitation string, null for any other string. */
    val invitation: String? get() = filled?.invitation

    /** True when the user asked to register with the server's shared invitation password. */
    val usesInvitationPassword: Boolean
        get() = invitation == null && binding.checkExchangeSignInUseInvitationPassword.isChecked

    val registers: Boolean get() = invitation != null || usesInvitationPassword

    fun bind() {
        binding.checkExchangeSignInUseCode.setOnCheckedChangeListener { code ->
            if (code) binding.checkExchangeSignInUseInvitationPassword.setCheckedSilently(false)
            renderMode()
        }
        binding.checkExchangeSignInUseInvitationPassword.setOnCheckedChangeListener { shared ->
            if (shared) binding.checkExchangeSignInUseCode.setCheckedSilently(false)
            renderMode()
            if (shared && usesInvitationPassword) revealInvitationPasswordField()
        }
        binding.btnExchangeSignInPaste.setOnClickListener { applyText(clipboardText()) }
        binding.btnExchangeSignInScan.setOnClickListener { launchers.scanQr() }
        binding.btnExchangeSignInFile.setOnClickListener { launchers.chooseFile() }
        binding.btnExchangeSignInPinDetails.setOnClickListener {
            binding.textExchangeSignInPinValue.isVisible = !binding.textExchangeSignInPinValue.isVisible
        }
        binding.btnExchangePortalSignIn.setOnClickListener {
            MediaExchangePortalLinks.open(activity, MediaExchangePortalLinks.Page.MY_DEVICES)
        }
        watchIntakePaste()
        binding.etExchangeSignInIntake.setOnEditorActionListener { view, actionId, event ->
            val isSubmitAction = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_SEND ||
                actionId == EditorInfo.IME_ACTION_NEXT
            val isHardwareEnter = actionId == EditorInfo.IME_NULL && (
                event == null || (
                    event.action == KeyEvent.ACTION_DOWN &&
                        (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
                    )
                )
            if (!isSubmitAction && !isHardwareEnter) return@setOnEditorActionListener false
            applyText(view.text?.toString().orEmpty())
            true
        }
    }

    fun unbind() {
        intakeWatcher?.let(binding.etExchangeSignInIntake::removeTextChangedListener)
        intakeWatcher = null
    }

    fun applyText(text: String) = show(viewModel.intakeText(text))

    fun applyFile(result: ExchangeConnectionStringResult) = show(viewModel.intakeFile(result))

    /** The pin the filled string carries for [endpoint]; null once the user edited the address to another one. */
    fun pinFor(endpoint: ExchangeEndpoint): String? = filled?.takeIf { it.endpoint == endpoint }?.fingerprint

    /**
     * A string pasted whole fills the form at once, without Go. The decision is taken in onTextChanged, where the
     * size of the edit is known, and acted on in afterTextChanged, the only callback allowed to clear the field.
     */
    private fun watchIntakePaste() {
        var bulk = false
        intakeWatcher = binding.etExchangeSignInIntake.addTextChangedListener(
            onTextChanged = { _, _, before, count -> bulk = isBulkInsertion(before, count) },
            afterTextChanged = { editable ->
                val raw = editable?.toString()
                if (bulk && !raw.isNullOrBlank()) {
                    val outcome = viewModel.intakeText(raw)
                    if (outcome is ExchangeIntakeOutcome.Filled) fill(outcome.value)
                }
            },
        )
    }

    private fun show(outcome: ExchangeIntakeOutcome) {
        when (outcome) {
            is ExchangeIntakeOutcome.Filled -> fill(outcome.value)
            is ExchangeIntakeOutcome.Refused -> refuse(outcome.text)
        }
    }

    private fun fill(value: ExchangeConnectionString) {
        filled = value
        binding.etExchangeSignInAddress.setText(value.endpoint.toString())
        value.loginHint?.let { binding.etExchangeSignInLogin.setText(it) }
        binding.etExchangeSignInSecret.text = null
        binding.etExchangeSignInIntake.text = null
        val serverName = value.name?.takeIf { it.isNotBlank() }
        if (serverName != null) {
            binding.textExchangeSignInServer.text =
                activity.getString(R.string.exchange_signin_server_summary, serverName)
            binding.textExchangeSignInServer.isVisible = true
        } else {
            binding.textExchangeSignInServer.text = null
            binding.textExchangeSignInServer.isVisible = false
        }
        binding.textExchangeSignInPin.setText(
            if (value.fingerprint != null) {
                R.string.exchange_signin_fingerprint_present
            } else {
                R.string.exchange_signin_fingerprint_absent
            }
        )
        binding.textExchangeSignInPinValue.text = value.fingerprint.orEmpty()
        binding.textExchangeSignInPinValue.isVisible = false
        binding.btnExchangeSignInPinDetails.isVisible = value.fingerprint != null
        binding.textExchangeSignInPin.isVisible = true
        status.hide()
        renderMode()
        // An invitation names no account yet: the login is the person's choice, filled from `u` when present.
        val focus = if (value.isInvitation && value.loginHint == null) {
            binding.etExchangeSignInLogin
        } else {
            binding.etExchangeSignInSecret
        }
        focus.requestFocus()
    }

    private fun refuse(@StringRes text: Int) {
        filled = null
        binding.textExchangeSignInServer.isVisible = false
        binding.textExchangeSignInPin.isVisible = false
        binding.btnExchangeSignInPinDetails.isVisible = false
        binding.textExchangeSignInPinValue.isVisible = false
        status.showNotice(activity.getString(text), refuseTitle(text))
        renderMode()
    }

    private fun revealInvitationPasswordField() {
        val fieldLayout = binding.tilExchangeSignInInvitationPassword
        val input = binding.etExchangeSignInInvitationPassword
        binding.root.post {
            if (!fieldLayout.isVisible) return@post
            input.requestFocus()
            val rect = Rect(0, 0, fieldLayout.width, fieldLayout.height)
            fieldLayout.requestRectangleOnScreen(rect, true)
        }
    }

    private fun renderMode() {
        val hasPrefill = filled != null
        val fromString = invitation != null
        val code = !fromString && binding.checkExchangeSignInUseCode.isChecked
        // Collapse the intake controls after any valid prefill so the fields and options fit in portrait.
        binding.tilExchangeSignInIntake.isVisible = !hasPrefill
        binding.layoutExchangeSignInIntakeActions.isVisible = !hasPrefill
        binding.textExchangeSignInInvitation.isVisible = fromString
        binding.checkExchangeSignInUseCode.isVisible = !fromString
        binding.checkExchangeSignInUseInvitationPassword.isVisible = !fromString
        binding.tilExchangeSignInInvitationPassword.isVisible = usesInvitationPassword
        binding.tilExchangeSignInPasswordRepeat.isVisible = registers
        binding.tilExchangeSignInSecret.hint = activity.getString(
            if (code) R.string.exchange_devices_signin_pairing_code else R.string.exchange_devices_signin_password
        )
        onRegisterModeChanged(registers)
    }

    private fun clipboardText(): String {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString()
            .orEmpty()
    }

    companion object {
        private const val BULK_INSERTION_MIN_CHARS = 2

        /**
         * True when one edit grew the text by a run of characters: a paste, the keyboard's clipboard chip, autofill.
         * Typing grows it by one character per edit, composing or not, and a half-typed string is often already
         * valid with its port cut (`host:2` of `host:24443`), so typing must wait for Go.
         */
        internal fun isBulkInsertion(before: Int, count: Int): Boolean = count - before >= BULK_INSERTION_MIN_CHARS

        @StringRes
        internal fun refuseTitle(@StringRes text: Int): Int? =
            if (text == R.string.exchange_signin_refused) R.string.exchange_failure_input_title else null
    }
}
