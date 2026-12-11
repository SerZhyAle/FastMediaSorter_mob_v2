package com.sza.fastmediasorter.core.share.handlers

import android.app.Activity
import android.widget.Toast
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.share.SharePayload
import com.sza.fastmediasorter.core.share.ShareTargetHandler
import com.sza.fastmediasorter.core.share.ShareTargetOutcome
import com.sza.fastmediasorter.core.share.ShareableContent
import com.sza.fastmediasorter.core.share.SystemShareInvoker
import com.sza.fastmediasorter.core.share.asLaunchOutcome
import com.sza.fastmediasorter.domain.notes.NoteKeepExportFormatter
import com.sza.fastmediasorter.util.GoogleKeepAvailabilityChecker
import javax.inject.Inject

/**
 * Google Keep (text) receiver (S0459, S5285): send the current note text or formatted checklist to
 * a resolved Keep client; returns false when no text or no Keep.
 */
class KeepTextShareTargetHandler @Inject constructor() : ShareTargetHandler {

    override val targetId: String = ID

    override suspend fun send(activity: Activity, content: ShareableContent): ShareTargetOutcome {
        val text = content.text
        // Resolved through the text check so an absent note still costs no package lookup.
        val keepPackage = text?.let { GoogleKeepAvailabilityChecker(activity).resolveTargetPackage() }
        return if (text == null || keepPackage == null) {
            ShareTargetOutcome.Failed()
        } else {
            val formatted = NoteKeepExportFormatter.format(
                text = text,
                displayName = content.displayName,
                explicitChecklistMode = content.noteIsChecklist,
            )
            val launched = SystemShareInvoker.invoke(
                context = activity,
                payload = SharePayload.Text(
                    content = formatted.body,
                    subject = formatted.subject,
                ),
                preferredPackage = keepPackage,
            )
            if (launched && formatted.exportedAsChecklist) {
                Toast.makeText(activity, R.string.note_keep_list_export_hint, Toast.LENGTH_LONG).show()
            }
            launched.asLaunchOutcome()
        }
    }

    companion object {
        const val ID = "keep_text"
    }
}
