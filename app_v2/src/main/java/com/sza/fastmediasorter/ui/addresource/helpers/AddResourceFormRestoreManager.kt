package com.sza.fastmediasorter.ui.addresource.helpers

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.RadioButton
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.ui.addresource.AddResourceActivity
import com.sza.fastmediasorter.ui.addresource.AddResourceViewModel
import com.sza.fastmediasorter.ui.common.widget.FormCheckboxRow

/**
 * Carries the open Add Resource form across a recreation of the screen after process death. The
 * framework cannot do it: which form is open is not view state, the forms are ViewStubs inflated by
 * the deferred setup after view state was already restored, and every [FormCheckboxRow] shares one
 * inner checkbox id.
 */
internal class AddResourceFormRestoreManager(
    private val activity: AddResourceActivity,
    private val viewModel: AddResourceViewModel,
) {

    private enum class Section { LOCAL, SMB, SFTP, CLOUD }

    /** The saved form until its values are back on screen. */
    private var pending: Bundle? = null
    private val queuedActions = ArrayDeque<() -> Unit>()

    /** True for the whole life of a recreated screen that had a form open, also after the restore. */
    var hasSavedForm = false
        private set

    fun readSavedState(savedInstanceState: Bundle?) {
        pending = savedInstanceState?.getBundle(KEY_FORM)
        hasSavedForm = pending != null
    }

    fun writeState(outState: Bundle) {
        // A second save can arrive before the values were written back; the views hold defaults then.
        val form = pending ?: captureOpenForm() ?: return
        outState.putBundle(KEY_FORM, form)
    }

    /** Opens the saved form and fills it. Call once the screen's managers exist. */
    fun restore() {
        val saved = pending ?: return
        when (Section.entries.firstOrNull { it.name == saved.getString(KEY_SECTION) }) {
            Section.LOCAL -> {
                activity.showLocalFolderOptions()
                finishRestore(activity.forms.local.root, saved)
            }
            // The section's defaults land asynchronously, so the saved values are written after them.
            Section.SMB -> activity.showSmbFolderOptions(
                afterDefaults = { finishRestore(activity.forms.smb.root, saved) }
            )
            Section.SFTP -> activity.showSftpFolderOptions(
                afterDefaults = { finishRestore(activity.forms.sftp.root, saved) }
            )
            Section.CLOUD -> {
                activity.showCloudStorageOptions()
                finishRestore(activity.forms.cloud.root, saved)
            }
            null -> finishRestore(null, saved)
        }
    }

    /** Runs [action] after the saved values are back, so they cannot overwrite what it writes. */
    fun runWhenRestored(action: () -> Unit) {
        if (pending == null) action() else queuedActions.addLast(action)
    }

    private fun finishRestore(form: View?, saved: Bundle) {
        val values = saved.getBundle(KEY_VALUES)
        if (form != null && values != null) {
            inputsOf(form).forEach { applyValue(it, values) }
        }
        saved.getString(KEY_TUNNEL_HOST)?.let { host ->
            viewModel.setSftpPairingTunnel(HostPort(host, saved.getInt(KEY_TUNNEL_PORT)))
        }
        pending = null
        while (queuedActions.isNotEmpty()) queuedActions.removeFirst().invoke()
    }

    private fun captureOpenForm(): Bundle? {
        val forms = activity.forms
        val (section, form) = listOf<Pair<Section, View?>>(
            Section.LOCAL to forms.localOrNull?.root,
            Section.SMB to forms.smbOrNull?.root,
            Section.SFTP to forms.sftpOrNull?.root,
            Section.CLOUD to forms.cloudOrNull?.root,
        ).firstOrNull { it.second?.isVisible == true } ?: return null

        val values = Bundle()
        form?.let { root -> inputsOf(root).forEach { captureValue(it, values) } }
        return Bundle().apply {
            putString(KEY_SECTION, section.name)
            putBundle(KEY_VALUES, values)
            viewModel.state.value.sftpPairingTunnel?.let {
                putString(KEY_TUNNEL_HOST, it.host)
                putInt(KEY_TUNNEL_PORT, it.port)
            }
        }
    }

    /** The form's inputs in layout order. The staged-folder list is skipped: its rows reuse ids. */
    private fun inputsOf(view: View): Sequence<View> = sequence {
        val isInput = view is FormCheckboxRow || view is CompoundButton || view is EditText
        if (isInput) {
            if (view.id != View.NO_ID) yield(view)
        } else if (view is ViewGroup && view !is RecyclerView) {
            view.children.forEach { yieldAll(inputsOf(it)) }
        }
    }

    private fun captureValue(view: View, values: Bundle) {
        val key = view.id.toString()
        when (view) {
            is FormCheckboxRow -> values.putBoolean(key, view.isChecked)
            is CompoundButton -> values.putBoolean(key, view.isChecked)
            is EditText -> values.putString(key, view.text?.toString().orEmpty())
        }
    }

    private fun applyValue(view: View, values: Bundle) {
        val key = view.id.toString()
        if (!values.containsKey(key)) return
        when (view) {
            is FormCheckboxRow -> view.isChecked = values.getBoolean(key)
            // Unchecking a radio button makes its group report it as selected, so only check.
            is RadioButton -> if (values.getBoolean(key)) view.isChecked = true
            is CompoundButton -> view.isChecked = values.getBoolean(key)
            is EditText -> view.setText(values.getString(key))
        }
    }

    private companion object {
        const val KEY_FORM = "add_resource_form"
        const val KEY_SECTION = "section"
        const val KEY_VALUES = "values"
        const val KEY_TUNNEL_HOST = "tunnel_host"
        const val KEY_TUNNEL_PORT = "tunnel_port"
    }
}
