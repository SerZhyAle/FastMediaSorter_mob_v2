package com.sza.fastmediasorter.domain.remotecontrol

import kotlinx.coroutines.flow.Flow

/** Terminal outcome of one `device ask` (REMOTE-CONTROL rule 30); [wire] is the `outcome` data member. */
enum class DeviceQuestionOutcome(val wire: String) {
    ANSWERED("answered"),
    NO_REPLY("no-reply"),
    WITHDRAWN("withdrawn"),
    NOT_PERMITTED("not-permitted"),
}

/** One question on screen; [token] names it in notification actions and never leaves the phone. */
data class DeviceQuestion(
    val token: String,
    val controllerKey: RemoteControllerKey,
    val requestId: String,
    val questionId: String,
    val senderName: String,
    val senderProduct: String?,
    val question: String,
    val options: List<String>,
)

/** One line of the local answered-questions history (WINDOW section 4 T5, `t5-asks`). */
data class DeviceQuestionRecord(
    val timeMillis: Long,
    val senderName: String,
    val senderProduct: String?,
    val question: String,
    val outcome: DeviceQuestionOutcome,
    val answer: String?,
)

/** What a tap on an option came to; a refused tap leaves the question waiting. */
enum class DeviceQuestionChoice {
    ACCEPTED,
    NEEDS_UNLOCK,
    GONE,
    NOT_PERMITTED,
}

/** Shows and removes question notifications on the platform side. */
interface DeviceQuestionPresenter {
    /** False when the person turned notifications or their channel off, so no question can be seen. */
    fun canShow(): Boolean

    /** False when posting failed; the question then ends at once instead of holding a slot. */
    fun show(question: DeviceQuestion, allowLockScreen: Boolean): Boolean

    fun remove(question: DeviceQuestion)
}

/** The local-only lock-screen toggle and history of rule 30, kept out of settings interchange and backup. */
interface DeviceQuestionRepository {
    val allowLockScreen: Flow<Boolean>
    val history: Flow<List<DeviceQuestionRecord>>

    suspend fun setAllowLockScreen(allowed: Boolean)

    suspend fun append(record: DeviceQuestionRecord)

    /** Account deletion and reset: the toggle goes back to off and the history is emptied. */
    suspend fun clear()
}
