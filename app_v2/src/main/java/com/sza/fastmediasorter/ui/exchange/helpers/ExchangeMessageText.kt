package com.sza.fastmediasorter.ui.exchange.helpers

import android.content.Context
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ExchangeAdminReplyCode
import com.sza.fastmediasorter.domain.model.ExchangeCheckStep
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.WearExchangeHandoverReasons

/**
 * The words of the shared table of contract DEVICE-EXCHANGE section 25: one string per row of item CZ and one per
 * step of item CY, in the language shown. Every surface of this program that shows a failed exchange connection
 * takes its words from here, so two surfaces showing one failure show the same text.
 */
object ExchangeMessageText {

    private val WHAT: Map<ExchangeMessage, Int> = mapOf(
        ExchangeMessage.BAD_CREDENTIALS to R.string.exchange_failure_bad_credentials,
        ExchangeMessage.BAD_CREDENTIALS_ONE_TIME_CODE to R.string.exchange_failure_bad_credentials_one_time_code,
        ExchangeMessage.DEVICE_REVOKED to R.string.exchange_failure_device_revoked,
        ExchangeMessage.SIGNED_OUT to R.string.exchange_failure_signed_out,
        ExchangeMessage.VERSION_UNSUPPORTED to R.string.exchange_failure_version_unsupported,
        ExchangeMessage.TLS_REQUIRED to R.string.exchange_failure_tls_required,
        ExchangeMessage.ID_COLLISION to R.string.exchange_failure_id_collision,
        ExchangeMessage.CAPACITY to R.string.exchange_failure_capacity,
        ExchangeMessage.PORT_UNAVAILABLE to R.string.exchange_failure_port_unavailable,
        ExchangeMessage.UNAVAILABLE to R.string.exchange_failure_unavailable,
        ExchangeMessage.RATE_LIMITED to R.string.exchange_failure_rate_limited,
        ExchangeMessage.PROTECTION_UNSUPPORTED to R.string.exchange_failure_protection_unsupported,
        ExchangeMessage.INVITATION_INVALID to R.string.exchange_failure_invitation_invalid,
        ExchangeMessage.LOGIN_TAKEN to R.string.exchange_failure_login_taken,
        ExchangeMessage.PASSWORD_POLICY to R.string.exchange_failure_password_policy,
        ExchangeMessage.LIMIT_REACHED to R.string.exchange_failure_limit_reached,
        ExchangeMessage.LIMIT_REACHED_CLIPBOARD to R.string.exchange_failure_limit_reached_clipboard,
        ExchangeMessage.NOT_PERMITTED to R.string.exchange_failure_not_permitted,
        ExchangeMessage.DECLINED to R.string.exchange_failure_declined,
        ExchangeMessage.TIMEOUT to R.string.exchange_failure_timeout,
        ExchangeMessage.UNSUPPORTED to R.string.exchange_failure_unsupported,
        ExchangeMessage.UNREACHABLE_SERVER to R.string.exchange_failure_unreachable_server,
        ExchangeMessage.UNREACHABLE_DEVICE to R.string.exchange_failure_unreachable_device,
        ExchangeMessage.UNANSWERED to R.string.exchange_failure_unanswered,
        ExchangeMessage.TLS_FAILED to R.string.exchange_failure_tls_failed,
        ExchangeMessage.CERTIFICATE_CHANGED to R.string.exchange_failure_certificate_changed,
        ExchangeMessage.CERTIFICATE_NOT_NAMED to R.string.exchange_failure_certificate_not_named,
        ExchangeMessage.EMPTY_CREDENTIAL to R.string.exchange_failure_empty_credential,
        ExchangeMessage.SERVER_OFFLINE to R.string.exchange_failure_server_offline,
        ExchangeMessage.SESSION_REPLACED to R.string.exchange_session_replaced,
        ExchangeMessage.RESOURCE_LOCKED to R.string.exchange_failure_resource_locked,
        ExchangeMessage.CLIPBOARD_EMPTY to R.string.exchange_failure_clipboard_empty,
        ExchangeMessage.E2E_MISSING to R.string.exchange_failure_e2e_missing,
        ExchangeMessage.KEY_CHANGED to R.string.exchange_failure_key_changed,
        ExchangeMessage.SERVER_NO_E2E to R.string.exchange_failure_server_no_e2e,
        ExchangeMessage.SEALED_FAILED to R.string.exchange_failure_sealed_failed,
        ExchangeMessage.FORMAT_UNSUPPORTED to R.string.exchange_format_unsupported,
        ExchangeMessage.REFUSED to R.string.exchange_failure_refused,
        ExchangeMessage.TOKEN_NOT_STORED to R.string.exchange_failure_token_not_stored,
        ExchangeMessage.ADMIN_DISABLED to R.string.exchange_failure_admin_disabled,
        ExchangeMessage.BAD_CREDENTIALS_ADMIN to R.string.exchange_failure_bad_credentials_admin,
        ExchangeMessage.ADMIN_SESSION_ENDED to R.string.exchange_failure_admin_session_ended,
        ExchangeMessage.E2E_MISSING_PEER to R.string.exchange_failure_e2e_missing_peer,
        ExchangeMessage.SETTINGS_NOT_FOUND to R.string.exchange_failure_not_found,
        ExchangeMessage.SETTINGS_INVALID_PAYLOAD to R.string.exchange_failure_invalid_payload,
        ExchangeMessage.SETTINGS_APP_ID_MISMATCH to R.string.exchange_failure_app_id_mismatch,
        ExchangeMessage.SETTINGS_VERSION_INCOMPATIBLE to R.string.exchange_failure_version_incompatible,
        ExchangeMessage.SETTINGS_NOT_ADDRESSED to R.string.exchange_failure_settings_not_addressed,
        ExchangeMessage.COMMAND_UNAVAILABLE to R.string.exchange_failure_unavailable_command,
        ExchangeMessage.COMMAND_UNSUPPORTED to R.string.exchange_failure_unsupported_command,
        ExchangeMessage.COMMAND_NOT_PERMITTED to R.string.exchange_failure_not_permitted_command,
        ExchangeMessage.COMMAND_DECLINED to R.string.exchange_failure_declined_command,
        ExchangeMessage.COMMAND_EXPIRED to R.string.exchange_failure_expired_command,
        ExchangeMessage.COMMAND_TIMEOUT to R.string.exchange_failure_timeout_command,
        ExchangeMessage.SCHEDULE_UNAVAILABLE to R.string.exchange_failure_unavailable_schedule,
        ExchangeMessage.SCHEDULE_NOT_PERMITTED to R.string.exchange_failure_not_permitted_schedule,
        ExchangeMessage.SCHEDULE_UNSUPPORTED to R.string.exchange_failure_unsupported_schedule,
        ExchangeMessage.SCHEDULE_DECLINED to R.string.exchange_failure_declined_schedule,
        ExchangeMessage.SCHEDULE_INVALID_PAYLOAD to R.string.exchange_failure_invalid_payload_schedule,
        ExchangeMessage.SCHEDULE_NOT_FOUND to R.string.exchange_failure_not_found_schedule,
        ExchangeMessage.SCHEDULE_PIN_REQUIRED to R.string.exchange_failure_pin_required_schedule,
        ExchangeMessage.SCHEDULE_TIMEOUT to R.string.exchange_failure_timeout_schedule,
        ExchangeMessage.NO_RECEIVER_FILE to R.string.exchange_failure_no_receiver_file,
        ExchangeMessage.LIMIT_REACHED_FILE to R.string.exchange_failure_limit_reached_file,
        ExchangeMessage.CAPACITY_FILE to R.string.exchange_failure_capacity_file,
        ExchangeMessage.NO_OTHER_DEVICE to R.string.exchange_failure_no_other_device,
    )

    private val ADMIN_REPLY: Map<ExchangeAdminReplyCode, Int> = mapOf(
        ExchangeAdminReplyCode.BAD_REQUEST to R.string.exchange_admin_reply_bad_request,
        ExchangeAdminReplyCode.NO_ACCOUNT to R.string.exchange_admin_reply_no_account,
        ExchangeAdminReplyCode.EXISTS to R.string.exchange_admin_reply_exists,
        ExchangeAdminReplyCode.BAD_LOGIN to R.string.exchange_admin_reply_bad_login,
        ExchangeAdminReplyCode.WEAK_PASSWORD to R.string.exchange_admin_reply_weak_password,
        ExchangeAdminReplyCode.NOT_FOUND to R.string.exchange_admin_reply_not_found,
        ExchangeAdminReplyCode.CAPACITY to R.string.exchange_admin_reply_capacity,
        ExchangeAdminReplyCode.BAD_KIND to R.string.exchange_admin_reply_bad_kind,
        ExchangeAdminReplyCode.BAD_LIMIT to R.string.exchange_admin_reply_bad_limit,
        ExchangeAdminReplyCode.INTERNAL to R.string.exchange_admin_reply_internal,
    )

    private val ADVICE: Map<ExchangeCheckStep, Int> = mapOf(
        ExchangeCheckStep.PC_ASLEEP to R.string.exchange_step_pc_asleep,
        ExchangeCheckStep.ADDRESS_LAN to R.string.exchange_step_address_lan,
        ExchangeCheckStep.GUEST_NETWORK to R.string.exchange_step_guest_network,
        ExchangeCheckStep.VPN to R.string.exchange_step_vpn,
        ExchangeCheckStep.WINDOWS_PUBLIC_NETWORK to R.string.exchange_step_windows_public_network,
        ExchangeCheckStep.IP_FAMILY to R.string.exchange_step_ip_family,
        ExchangeCheckStep.SERVER_INTERNET to R.string.exchange_step_server_internet,
        ExchangeCheckStep.PORT_FORWARD to R.string.exchange_step_port_forward,
        ExchangeCheckStep.DEVICE_CLOCK to R.string.exchange_step_device_clock,
        ExchangeCheckStep.CERTIFICATE to R.string.exchange_step_certificate,
        ExchangeCheckStep.CREDENTIALS to R.string.exchange_step_credentials,
        ExchangeCheckStep.SIGN_IN_RATE to R.string.exchange_step_sign_in_rate,
        ExchangeCheckStep.INVITATION to R.string.exchange_step_invitation,
        ExchangeCheckStep.DEVICE_REMOVED to R.string.exchange_step_device_removed,
        ExchangeCheckStep.OPERATOR to R.string.exchange_step_operator,
    )

    private val CONNECTION_TITLE_MESSAGES: Set<ExchangeMessage> = setOf(
        ExchangeMessage.UNREACHABLE_SERVER,
        ExchangeMessage.UNREACHABLE_DEVICE,
        ExchangeMessage.UNANSWERED,
        ExchangeMessage.TLS_FAILED,
        ExchangeMessage.CERTIFICATE_CHANGED,
        ExchangeMessage.CERTIFICATE_NOT_NAMED,
        ExchangeMessage.SERVER_OFFLINE,
        ExchangeMessage.TLS_REQUIRED,
        ExchangeMessage.UNAVAILABLE,
        ExchangeMessage.PORT_UNAVAILABLE,
        ExchangeMessage.TIMEOUT,
        ExchangeMessage.COMMAND_UNAVAILABLE,
        ExchangeMessage.COMMAND_TIMEOUT,
        ExchangeMessage.SCHEDULE_UNAVAILABLE,
        ExchangeMessage.SCHEDULE_TIMEOUT,
        ExchangeMessage.VERSION_UNSUPPORTED,
    )

    private val INPUT_TITLE_MESSAGES: Set<ExchangeMessage> = setOf(
        ExchangeMessage.BAD_CREDENTIALS,
        ExchangeMessage.BAD_CREDENTIALS_ONE_TIME_CODE,
        ExchangeMessage.BAD_CREDENTIALS_ADMIN,
        ExchangeMessage.EMPTY_CREDENTIAL,
        ExchangeMessage.PASSWORD_POLICY,
        ExchangeMessage.LOGIN_TAKEN,
        ExchangeMessage.INVITATION_INVALID,
    )

    /** What happened, in the table's words. */
    @StringRes
    fun what(message: ExchangeMessage): Int = checkNotNull(WHAT[message]) { "no words for $message" }

    /**
     * Heading for [message]: connection failures show "The connection did not work", credential and input
     * refusals show "Check what you typed", and every other refusal omits the header so the sentence stands alone.
     */
    @StringRes
    fun title(message: ExchangeMessage): Int? = when (message) {
        in CONNECTION_TITLE_MESSAGES -> R.string.exchange_failure_dialog_title
        in INPUT_TITLE_MESSAGES -> R.string.exchange_failure_input_title
        else -> null
    }

    /** The words of a failed `admin-reply` (`REMOTE-ADMIN.md` `administration-reply-codes`). */
    @StringRes
    fun adminReply(code: ExchangeAdminReplyCode): Int = checkNotNull(ADMIN_REPLY[code]) { "no words for $code" }

    /** What to try for one step of the ladder. */
    @StringRes
    fun advice(step: ExchangeCheckStep): Int = checkNotNull(ADVICE[step]) { "no words for $step" }

    /** The row's words and, on the next line, the advice of its own step when it has one. */
    fun twoParts(context: Context, message: ExchangeMessage): String {
        val what = context.getString(what(message))
        val step = message.step ?: return what
        return what + "\n" + context.getString(advice(step))
    }

    /**
     * The row a watch's answer to the hand-over of an entry stands for: its own reasons first, then whatever the
     * server refused with.
     */
    fun ofHandoverReason(reason: String): ExchangeMessage = when (reason) {
        WearExchangeHandoverReasons.UNREACHABLE -> ExchangeMessage.UNREACHABLE_SERVER
        WearExchangeHandoverReasons.UNANSWERED -> ExchangeMessage.UNANSWERED
        WearExchangeHandoverReasons.TLS_FAILED -> ExchangeMessage.TLS_FAILED
        WearExchangeHandoverReasons.CERTIFICATE_CHANGED,
        WearExchangeHandoverReasons.CERTIFICATE_UNTRUSTED,
        -> ExchangeMessage.CERTIFICATE_CHANGED
        else -> ExchangeMessage.ofWire(reason)
    }
}
