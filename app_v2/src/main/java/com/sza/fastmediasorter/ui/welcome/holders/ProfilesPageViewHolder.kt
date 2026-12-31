package com.sza.fastmediasorter.ui.welcome.holders

import android.content.res.Configuration
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.compat.DesktopPlatformProbe
import com.sza.fastmediasorter.core.launcher.HomeRoleOfferability
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.databinding.PageWelcomeProfilesBinding
import com.sza.fastmediasorter.domain.launcher.LauncherPrimaryWindow
import com.sza.fastmediasorter.ui.profile.DeviceProfileTileAdapter
import com.sza.fastmediasorter.ui.welcome.WelcomePage
import com.sza.fastmediasorter.ui.welcome.WelcomePrimaryWindowChoiceAdapter

private const val PROFILE_GRID_SCREEN_SHARE = 4

/**
 * The profile grid's floor. It grows with the font, or the primary-window block, whose height also grows,
 * squeezes the grid to half a tile; it never takes more than a quarter of the screen.
 */
internal fun profileGridMinHeightPx(basePx: Int, fontScale: Float, screenHeightPx: Int): Int =
    (basePx * fontScale.coerceAtLeast(1f)).toInt()
        .coerceAtMost(maxOf(basePx, screenHeightPx / PROFILE_GRID_SCREEN_SHARE))

/**
 * Device-profile and primary-window onboarding page (S0399 / S3024).
 * Renders the full profile tiles in an adaptive grid with the recommended profile pre-selected,
 * and a consolidated three-way primary-window selection list when launcher mode is available.
 */
class ProfilesPageViewHolder(
    private val binding: PageWelcomeProfilesBinding
) : RecyclerView.ViewHolder(binding.root) {

    private var tileAdapter: DeviceProfileTileAdapter? = null
    private var primaryWindowAdapter: WelcomePrimaryWindowChoiceAdapter? = null
    private var orderedProfiles: List<DeviceProfileType> = emptyList()
    private var onProfileSelected: ((DeviceProfileType) -> Unit)? = null
    private var onProfileConfirmed: ((DeviceProfileType) -> Unit)? = null
    private var onPrimaryWindowSelected: ((LauncherPrimaryWindow) -> Unit)? = null

    private var renderedRecommended: DeviceProfileType? = null
    private var renderedSelected: DeviceProfileType? = null
    private var hasRecommendedValue = false
    private var autoScrolled = false

    private var showPrimaryWindowChoice = false
    private var renderedPrimaryWindowSelected: LauncherPrimaryWindow? = null
    private var renderedPrimaryWindowRecommended: LauncherPrimaryWindow? = null
    private val homeOfferable = HomeRoleOfferability.isOfferable(binding.root.context)
    private val desktopPlatform = DesktopPlatformProbe.isPcFormFactor(binding.root.context)

    fun bind(page: WelcomePage) {
        orderedProfiles = orderSmallScreenFirst(page.selectableProfiles)
        onProfileSelected = page.onProfileSelected
        onProfileConfirmed = page.onProfileConfirmed
        onPrimaryWindowSelected = page.onPrimaryWindowSelected
        showPrimaryWindowChoice = page.showPrimaryWindowChoice

        renderedRecommended = null
        renderedSelected = null
        hasRecommendedValue = false
        autoScrolled = false

        reserveProfileGridHeight()
        renderGrid(page.recommendedProfileType, page.selectedProfileType)
        renderPrimaryWindowChoices(page.selectedPrimaryWindow, page.recommendedPrimaryWindow)
    }

    /**
     * Refresh after async detection or user selection.
     */
    fun updateSelection(
        recommendedType: DeviceProfileType?,
        selectedType: DeviceProfileType?,
        selectedPrimaryWindow: LauncherPrimaryWindow? = null,
        recommendedPrimaryWindow: LauncherPrimaryWindow? = null
    ) {
        if (recommendedType != renderedRecommended || !hasRecommendedValue) {
            renderGrid(recommendedType, selectedType)
        } else {
            val target = selectedType ?: recommendedType ?: return
            if (target != renderedSelected) {
                renderedSelected = target
                tileAdapter?.setSelected(target)
                revealTile(target)
            }
        }
        updatePrimaryWindowSelection(selectedPrimaryWindow, recommendedPrimaryWindow)
    }

    /** Portrait only: there the grid and the primary-window block share one column's height. */
    private fun reserveProfileGridHeight() {
        val resources = binding.root.resources
        val config = resources.configuration
        if (config.orientation != Configuration.ORIENTATION_PORTRAIT) return
        val params = binding.rvProfiles.layoutParams as ConstraintLayout.LayoutParams
        params.matchConstraintMinHeight = profileGridMinHeightPx(
            basePx = resources.getDimensionPixelSize(R.dimen.welcome_profiles_grid_min_height),
            fontScale = config.fontScale,
            screenHeightPx = resources.displayMetrics.heightPixels,
        )
        binding.rvProfiles.layoutParams = params
    }

    private fun renderPrimaryWindowChoices(
        selected: LauncherPrimaryWindow?,
        recommended: LauncherPrimaryWindow?
    ) {
        if (!showPrimaryWindowChoice) {
            binding.layoutPrimaryWindow.isVisible = false
            return
        }
        binding.layoutPrimaryWindow.isVisible = true

        val rec = recommended
            ?: LauncherPrimaryWindow.recommendedFor(
                renderedSelected ?: renderedRecommended,
                homeRoleOfferable = homeOfferable,
                desktopPlatform = desktopPlatform,
            )
        val sel = selected ?: rec

        renderedPrimaryWindowSelected = sel
        renderedPrimaryWindowRecommended = rec

        if (primaryWindowAdapter == null) {
            val choices = LauncherPrimaryWindow.choicesFor(homeOfferable)
            val adapter = WelcomePrimaryWindowChoiceAdapter(
                choices = choices,
                selectedChoice = sel,
                recommendedChoice = rec,
                onChoiceSelected = { choice ->
                    renderedPrimaryWindowSelected = choice
                    onPrimaryWindowSelected?.invoke(choice)
                }
            )
            primaryWindowAdapter = adapter
            binding.rvPrimaryWindowChoices.layoutManager = if (isWideTabletLandscape()) {
                GridLayoutManager(binding.root.context, choices.size.coerceAtLeast(1))
            } else {
                LinearLayoutManager(binding.root.context)
            }
            binding.rvPrimaryWindowChoices.adapter = adapter
        } else {
            primaryWindowAdapter?.updateSelection(sel, rec)
        }
    }

    fun updatePrimaryWindowSelection(
        selected: LauncherPrimaryWindow?,
        recommended: LauncherPrimaryWindow?
    ) {
        if (!showPrimaryWindowChoice) return
        val rec = recommended
            ?: LauncherPrimaryWindow.recommendedFor(
                renderedSelected ?: renderedRecommended,
                homeRoleOfferable = homeOfferable,
                desktopPlatform = desktopPlatform,
            )
        val sel = selected ?: renderedPrimaryWindowSelected ?: rec
        renderedPrimaryWindowSelected = sel
        renderedPrimaryWindowRecommended = rec
        primaryWindowAdapter?.updateSelection(sel, rec)
    }

    private fun revealTile(type: DeviceProfileType) {
        val index = orderedProfiles.indexOf(type)
        if (index < 0) return
        binding.rvProfiles.post { binding.rvProfiles.smoothScrollToPosition(index) }
    }

    private fun renderGrid(recommended: DeviceProfileType?, selected: DeviceProfileType?) {
        renderedRecommended = recommended
        hasRecommendedValue = true
        val context = binding.root.context

        val initialSelected = selected
            ?: recommended
            ?: orderedProfiles.firstOrNull()
            ?: DeviceProfileType.PERSONAL_SMARTPHONE
        renderedSelected = initialSelected

        val tabletLandscape = isWideTabletLandscape()
        val adapter = DeviceProfileTileAdapter(
            profiles = orderedProfiles,
            recommended = recommended,
            selected = initialSelected,
            onClick = { type -> onProfileSelected?.invoke(type) },
            onReselect = { type -> onProfileConfirmed?.invoke(type) },
        )
        tileAdapter = adapter

        if (binding.rvProfiles.layoutManager == null) {
            binding.rvProfiles.layoutManager =
                GridLayoutManager(context, resolveProfileGridColumns(context, tabletLandscape))
        }
        binding.rvProfiles.adapter = adapter
        maybeScrollInitialProfile(recommended, selected)
    }

    private fun resolveProfileGridColumns(context: android.content.Context, tabletLandscape: Boolean): Int {
        if (tabletLandscape) return TABLET_LANDSCAPE_PROFILE_COLUMNS
        val config = context.resources.configuration
        val swDp = config.smallestScreenWidthDp
        val columns = when {
            swDp >= WIDE_GRID_MIN_SW_DP -> WIDE_GRID_COLUMNS
            swDp >= MEDIUM_GRID_MIN_SW_DP -> MEDIUM_GRID_COLUMNS
            else -> NARROW_GRID_COLUMNS
        }
        // S4025: on compact landscape (< 600dp sw) the grid shares a row beside the primary-window
        // block; drop one column so tile titles do not truncate.
        val sharesRow = showPrimaryWindowChoice &&
            config.orientation == Configuration.ORIENTATION_LANDSCAPE
        return if (sharesRow) (columns - 1).coerceAtLeast(1) else columns
    }

    private fun maybeScrollInitialProfile(recommended: DeviceProfileType?, selected: DeviceProfileType?) {
        if (autoScrolled) return
        val target = recommended ?: selected
        val targetIndex = target?.let { orderedProfiles.indexOf(it) } ?: -1
        if (targetIndex <= 0) return
        binding.rvProfiles.post {
            val lm = binding.rvProfiles.layoutManager as? GridLayoutManager ?: return@post
            val firstVisible = lm.findFirstCompletelyVisibleItemPosition()
            val lastVisible = lm.findLastCompletelyVisibleItemPosition()
            val alreadyVisible = firstVisible != RecyclerView.NO_POSITION &&
                targetIndex in firstVisible..lastVisible
            if (!alreadyVisible) {
                lm.scrollToPosition(targetIndex)
            }
        }
        autoScrolled = true
    }

    private fun isWideTabletLandscape(): Boolean {
        val config = binding.root.context.resources.configuration
        return config.smallestScreenWidthDp >= TABLET_LANDSCAPE_MIN_SW_DP &&
            config.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    private fun orderSmallScreenFirst(profiles: List<DeviceProfileType>): List<DeviceProfileType> {
        val present = profiles.toSet()
        val ranked = smallScreenFirstOrder.filter { it in present }
        val rest = profiles.filter { it !in smallScreenFirstOrder }
        return ranked + rest
    }

    private companion object {
        const val TABLET_LANDSCAPE_MIN_SW_DP = 600
        const val WIDE_GRID_MIN_SW_DP = 720
        const val MEDIUM_GRID_MIN_SW_DP = 480
        const val WIDE_GRID_COLUMNS = 3
        const val MEDIUM_GRID_COLUMNS = 2
        const val NARROW_GRID_COLUMNS = 1
        const val TABLET_LANDSCAPE_PROFILE_COLUMNS = 3

        val smallScreenFirstOrder = listOf(
            DeviceProfileType.PERSONAL_SMARTPHONE,
            DeviceProfileType.PHOTO_FRAME,
            DeviceProfileType.EBOOK_READER,
            DeviceProfileType.AUDIO_PLAYER,
            DeviceProfileType.VIDEO_PLAYER,
            DeviceProfileType.MEDIA_PLAYER,
            DeviceProfileType.HOME_TABLET,
            DeviceProfileType.TV_MEDIA_BOX,
            DeviceProfileType.CAR_HEAD_UNIT,
            DeviceProfileType.VR_HEADSET,
            DeviceProfileType.OTHER,
        )
    }
}
