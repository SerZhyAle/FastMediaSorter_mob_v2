package com.sza.fastmediasorter.ui.duplicates

import android.os.Bundle
import android.view.KeyEvent
import android.view.Menu
import android.view.View
import androidx.core.view.children
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.security.SourcePinProofs
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityDuplicatesBinding
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class DuplicatesActivity : BaseActivity<ActivityDuplicatesBinding>() {

    companion object {
        const val EXTRA_RESOURCE_ID = "extra_resource_id"
        const val EXTRA_AUTO_DELETE = "extra_auto_delete"
    }

    override fun getViewBinding(): ActivityDuplicatesBinding =
        ActivityDuplicatesBinding.inflate(layoutInflater)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val fragment = DuplicatesFragment().apply {
                arguments = Bundle().apply {
                    putLong(EXTRA_RESOURCE_ID, intent.getLongExtra(EXTRA_RESOURCE_ID, -1L))
                    putBoolean(EXTRA_AUTO_DELETE, intent.getBooleanExtra(EXTRA_AUTO_DELETE, false))
                    intent.getStringExtra(SourcePinProofs.EXTRA_PROOF)
                        ?.let { putString(SourcePinProofs.EXTRA_PROOF, it) }
                }
            }
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragmentContainer, fragment)
                .commit()
        }
    }

    // S4328: the "?" help action rides the support action bar; BaseActivity routes its click.
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_help_action, menu)
        HelpToolbarEntryManager.tintHelpAction(binding.toolbar, menu)
        return true
    }

    override fun setupViews() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setUpNavigation(this)
        // In landscape a three-button bar stands at a side, over the back arrow or the help action.
        // The app bar itself keeps clear of the status bar.
        binding.toolbar.applySystemBarInsetPadding(applyTop = false, applyBottom = false)
    }

    override fun observeData() {}

    override fun getInitialFocusView(): View? {
        val duplicatesList = binding.fragmentContainer.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvDuplicates)
        val firstDuplicateItem = duplicatesList?.findViewHolderForAdapterPosition(0)?.itemView
        val startScanButton = binding.fragmentContainer.findViewById<View>(R.id.btnStartScan)
        val cancelScanButton = binding.fragmentContainer.findViewById<View>(R.id.btnCancelScan)
        return firstDuplicateItem
            ?: startScanButton
            ?: cancelScanButton
            ?: binding.toolbar.children.firstOrNull { it.isClickable }
            ?: duplicatesList
            ?: binding.toolbar
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> { finish(); return true }
            KeyEvent.KEYCODE_F1 -> {
                HelpOpenManager.open(this, DuplicatesActivity::class.java.simpleName, UiSurface.DUPLICATES)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
