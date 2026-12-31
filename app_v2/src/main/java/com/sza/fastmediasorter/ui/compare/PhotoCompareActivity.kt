package com.sza.fastmediasorter.ui.compare

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.view.Menu
import android.view.View
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityPhotoCompareBinding
import com.sza.fastmediasorter.domain.compare.ComparePhotoItem
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.common.registerConsentGate
import com.sza.fastmediasorter.ui.compare.helpers.CompareSyncZoomController
import com.sza.fastmediasorter.ui.compare.helpers.PhotoCompareActionsManager
import com.sza.fastmediasorter.ui.compare.helpers.PhotoCompareImageLoader
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class PhotoCompareActivity : BaseActivity<ActivityPhotoCompareBinding>() {

    private val viewModel: PhotoCompareViewModel by viewModels()
    private val openConsent = registerConsentGate { viewModel.consentGate }
    private var actionsManager: PhotoCompareActionsManager? = null

    override fun getViewBinding(): ActivityPhotoCompareBinding =
        ActivityPhotoCompareBinding.inflate(layoutInflater)

    override fun setupViews() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setUpNavigation(this)

        applySafeBoundsInsets()

        val first = readItemFromIntent(PREFIX_FIRST)
        val second = readItemFromIntent(PREFIX_SECOND)
        if (first == null || second == null) {
            finish()
            return
        }

        val syncZoomController = CompareSyncZoomController(
            firstView = binding.paneFirst.photoView,
            secondView = binding.paneSecond.photoView,
        )
        val imageLoader = PhotoCompareImageLoader(this)
        actionsManager = PhotoCompareActionsManager(
            activity = this,
            binding = binding,
            viewModel = viewModel,
            imageLoader = imageLoader,
            syncZoomController = syncZoomController,
        ).also { it.setupListeners() }

        viewModel.initialize(first, second)
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.state) { state ->
            actionsManager?.render(state)
        }
        collectOnLifecycle(viewModel.events) { event ->
            actionsManager?.handleEvent(event)
        }
        collectOnLifecycle(viewModel.consentGate.requests) { openConsent(it) }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_help_action, menu)
        HelpToolbarEntryManager.tintHelpAction(binding.toolbar, menu)
        return true
    }

    override fun getInitialFocusView(): View? = binding.btnSyncZoom

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_ESCAPE -> {
            finish()
            true
        }
        KeyEvent.KEYCODE_F1 -> {
            HelpOpenManager.open(this, PhotoCompareActivity::class.java.simpleName, UiSurface.PLAYER)
            true
        }
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        actionsManager?.release()
        actionsManager = null
        super.onDestroy()
    }

    internal fun finishWithComparisonResult(winnerPath: String?, removedPaths: List<String>) {
        val data = Intent().apply {
            if (winnerPath != null) {
                putExtra(EXTRA_RESULT_WINNER_PATH, winnerPath)
            }
            if (removedPaths.isNotEmpty()) {
                putStringArrayListExtra(EXTRA_RESULT_REMOVED_PATHS, ArrayList(removedPaths))
            }
        }
        setResult(Activity.RESULT_OK, data)
        finish()
    }

    private fun applySafeBoundsInsets() {
        val baseTop = binding.topBar.paddingTop
        val baseLeft = binding.rootCompare.paddingLeft
        val baseRight = binding.rootCompare.paddingRight
        val baseBottom = binding.layoutPanes.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCompare) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.updatePadding(top = baseTop + safe.top)
            binding.rootCompare.updatePadding(left = baseLeft + safe.left, right = baseRight + safe.right)
            binding.layoutPanes.updatePadding(bottom = baseBottom + safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.rootCompare)
    }

    private fun readItemFromIntent(prefix: String): ComparePhotoItem? {
        val path = intent.getStringExtra("${prefix}_path") ?: return null
        val name = intent.getStringExtra("${prefix}_name") ?: path.substringAfterLast('/')
        val typeName = intent.getStringExtra("${prefix}_type") ?: MediaType.IMAGE.name
        val type = runCatching { MediaType.valueOf(typeName) }.getOrDefault(MediaType.IMAGE)
        val width = intent.getIntExtra("${prefix}_width", NO_DIMENSION).takeIf { it > 0 }
        val height = intent.getIntExtra("${prefix}_height", NO_DIMENSION).takeIf { it > 0 }
        val exifDate = intent.getLongExtra("${prefix}_exif_date", NO_TIMESTAMP).takeIf { it > 0L }
        val resourceId = intent.getLongExtra("${prefix}_resource_id", NO_RESOURCE_ID).takeIf { it != NO_RESOURCE_ID }
        return ComparePhotoItem(
            path = path,
            name = name,
            type = type,
            size = intent.getLongExtra("${prefix}_size", 0L),
            createdDate = intent.getLongExtra("${prefix}_created_date", 0L),
            exifDateTime = exifDate,
            width = width,
            height = height,
            resourceId = resourceId,
            thumbnailUrl = intent.getStringExtra("${prefix}_thumb_url"),
            isFavorite = intent.getBooleanExtra("${prefix}_favorite", false),
        )
    }

    companion object {
        const val EXTRA_RESULT_WINNER_PATH = "extra_compare_winner_path"
        const val EXTRA_RESULT_REMOVED_PATHS = "extra_compare_removed_paths"

        private const val PREFIX_FIRST = "compare_first"
        private const val PREFIX_SECOND = "compare_second"
        private const val NO_DIMENSION = -1
        private const val NO_TIMESTAMP = -1L
        private const val NO_RESOURCE_ID = Long.MIN_VALUE

        fun createIntent(
            context: Context,
            first: MediaFile,
            second: MediaFile,
            fallbackResourceId: Long? = null,
        ): Intent = Intent(context, PhotoCompareActivity::class.java).apply {
            putItemExtras(PREFIX_FIRST, ComparePhotoItem.fromMediaFile(first, fallbackResourceId))
            putItemExtras(PREFIX_SECOND, ComparePhotoItem.fromMediaFile(second, fallbackResourceId))
        }

        private fun Intent.putItemExtras(prefix: String, item: ComparePhotoItem) {
            putExtra("${prefix}_path", item.path)
            putExtra("${prefix}_name", item.name)
            putExtra("${prefix}_type", item.type.name)
            putExtra("${prefix}_size", item.size)
            putExtra("${prefix}_created_date", item.createdDate)
            putExtra("${prefix}_exif_date", item.exifDateTime ?: NO_TIMESTAMP)
            putExtra("${prefix}_width", item.width ?: NO_DIMENSION)
            putExtra("${prefix}_height", item.height ?: NO_DIMENSION)
            putExtra("${prefix}_resource_id", item.resourceId ?: NO_RESOURCE_ID)
            putExtra("${prefix}_thumb_url", item.thumbnailUrl)
            putExtra("${prefix}_favorite", item.isFavorite)
        }
    }
}
