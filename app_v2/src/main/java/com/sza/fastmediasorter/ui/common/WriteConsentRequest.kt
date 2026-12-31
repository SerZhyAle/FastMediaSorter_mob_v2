package com.sza.fastmediasorter.ui.common

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.executeWithConsent
import com.sza.fastmediasorter.util.findLifecycleOwner
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Runs [operation]; when Android first wants the user's word for a file another app wrote, shows that
 * system window and finishes the operation after a yes. Call on the main thread. A batch passes [mayAsk] =
 * false after the first refusal, so one "no" is not followed by the same window for every other file.
 */
internal suspend fun FileOperationUseCase.executeAskingForAccess(
    context: Context,
    operation: FileOperation,
    mayAsk: Boolean = true,
): FileOperationResult = executeWithConsent(operation) { mayAsk && context.awaitWriteConsent(it) }

internal suspend fun Context.awaitWriteConsent(request: PendingIntent): Boolean {
    val registry = (findLifecycleOwner() as? ActivityResultRegistryOwner)?.activityResultRegistry ?: return false
    var launcher: ActivityResultLauncher<IntentSenderRequest>? = null
    return try {
        suspendCancellableCoroutine { waiting ->
            launcher = registry.register(
                "write_consent_${UUID.randomUUID()}",
                ActivityResultContracts.StartIntentSenderForResult(),
            ) { result -> if (waiting.isActive) waiting.resume(result.resultCode == Activity.RESULT_OK) }
            launcher?.launch(IntentSenderRequest.Builder(request.intentSender).build())
        }
    } finally {
        launcher?.unregister()
    }
}
