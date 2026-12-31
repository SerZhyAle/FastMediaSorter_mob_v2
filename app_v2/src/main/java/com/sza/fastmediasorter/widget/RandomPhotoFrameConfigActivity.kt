package com.sza.fastmediasorter.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.data.local.db.AppDatabase
import com.sza.fastmediasorter.data.local.db.ResourceEntity
import com.sza.fastmediasorter.databinding.ActivityResourceLaunchWidgetConfigBinding
import com.sza.fastmediasorter.ui.common.compose.FastMediaSorterComposeTheme
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@AndroidEntryPoint
class RandomPhotoFrameConfigActivity : BaseActivity<ActivityResourceLaunchWidgetConfigBinding>() {

    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    @dagger.hilt.EntryPoint
    @dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
    interface RandomPhotoFrameConfigEntryPoint {
        fun database(): AppDatabase
    }

    override fun getViewBinding(): ActivityResourceLaunchWidgetConfigBinding =
        ActivityResourceLaunchWidgetConfigBinding.inflate(layoutInflater)

    @Suppress("unused")
    private val multimodalInputSurface: UiSurface = UiSurface.WIDGET_CONFIG

    override fun getInitialFocusView(): View? = binding.widgetConfigComposeView

    override fun getMouseScrollTargetView(): View? = binding.widgetConfigComposeView

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun forwardBeforeContent(savedInstanceState: Bundle?): Boolean {
        setResult(RESULT_CANCELED)

        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        // Launcher desktop cells reuse this screen with reserved negative tokens from LauncherWidgetToken.
        val isValidId = appWidgetId > AppWidgetManager.INVALID_APPWIDGET_ID ||
            LauncherWidgetToken.isLauncherToken(appWidgetId)
        if (!isValidId) {
            finish()
            return true
        }
        return false
    }

    override fun setupViews() {
        // Rule 17: keep the picker inside system-bar + cutout safe bounds in both orientations.
        // Same ComposeView host + Scaffold pattern as ResourceLaunchWidgetConfigActivity, so the
        // host must consume the window insets here too.
        binding.widgetConfigComposeView.applySystemBarInsetPadding()
        binding.widgetConfigComposeView.setContent {
            FastMediaSorterComposeTheme {
                val entryPoint = EntryPointAccessors.fromApplication(
                    applicationContext,
                    RandomPhotoFrameConfigEntryPoint::class.java
                )
                val database = entryPoint.database()
                val resourcesFlow = remember(database) { database.resourceDao().getAllResources() }
                // Reuse the existing generic resource picker so widget config stays behaviorally aligned.
                key(resourcesFlow) {
                    ResourceSelectionScreen(
                        database = database,
                        requestInitialFocus = shouldRequestInitialFocus(),
                        onResourceSelected = { resource ->
                            triggerInitialRefresh(resource)
                        },
                        onCancel = { finish() }
                    )
                }
            }
        }
    }

    override fun observeData() = Unit

    private fun saveWidgetConfig(resource: ResourceEntity) {
        RandomPhotoFrameSnapshotStore.write(
            this,
            appWidgetId,
            RandomPhotoFrameSnapshotStore.Snapshot(
                resourceId = resource.id,
                resourceName = resource.name,
                fallbackMessage = getString(R.string.widget_random_photo_frame_cache_empty)
            ),
            notifyWidgets = false
        )
    }

    private fun triggerInitialRefresh(resource: ResourceEntity) {
        lifecycleScope.launch(Dispatchers.IO) {
            saveWidgetConfig(resource)
            // S0870: refresh() is a runBlocking Room+gzip+Gson round-trip - keep it on IO and switch
            // to Main only for the Activity result/teardown.
            // S1930: the launcher runs this same screen for a desktop cell, which has no widget to
            // push to; the refreshed snapshot is all it needs, and Phase 03 owns the redraw.
            // S3848: a real widget's updateAppWidget already refreshes a configured snapshot, so an
            // explicit refresh before it would pick a photo only to discard it.
            if (LauncherWidgetToken.isLauncherToken(appWidgetId)) {
                RandomPhotoFrameWidgetRefresher.refresh(applicationContext, appWidgetId)
            } else {
                val appWidgetManager = AppWidgetManager.getInstance(applicationContext)
                RandomPhotoFrameWidgetProvider.updateAppWidget(applicationContext, appWidgetManager, appWidgetId)
            }
            withContext(Dispatchers.Main) {
                finishWithResult()
            }
        }
    }

    private fun finishWithResult() {
        val resultValue = Intent().apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        }
        setResult(RESULT_OK, resultValue)
        finish()
    }
}