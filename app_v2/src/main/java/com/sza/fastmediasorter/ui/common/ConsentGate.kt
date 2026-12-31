package com.sza.fastmediasorter.ui.common

import android.app.Activity
import android.app.PendingIntent
import androidx.activity.result.ActivityResultCaller
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Lets a ViewModel wait for Android's consent window, which only its screen can open. The screen collects
 * [requests] into the opener from [registerConsentGate].
 */
class ConsentGate {
    private val _requests = Channel<PendingIntent>(Channel.CONFLATED)
    val requests: Flow<PendingIntent> = _requests.receiveAsFlow()

    @Volatile
    private var waiting: CompletableDeferred<Boolean>? = null

    suspend fun ask(request: PendingIntent): Boolean {
        waiting?.complete(false)
        val answer = CompletableDeferred<Boolean>()
        waiting = answer
        _requests.send(request)
        return answer.await()
    }

    fun answer(granted: Boolean) {
        waiting?.complete(granted)
        waiting = null
    }
}

/**
 * Registers the launcher that answers [gate] and returns the opener. A registered launcher, unlike a one-off
 * one, still receives the answer after the screen was recreated. Call before the host is started.
 */
internal fun ActivityResultCaller.registerConsentGate(gate: () -> ConsentGate): (PendingIntent) -> Unit {
    val launcher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        gate().answer(result.resultCode == Activity.RESULT_OK)
    }
    return { request -> launcher.launch(IntentSenderRequest.Builder(request.intentSender).build()) }
}
