package com.sza.fastmediasorter.ui.welcome

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemWelcomePrimaryWindowChoiceBinding
import com.sza.fastmediasorter.domain.launcher.LauncherPrimaryWindow

/**
 * Adapter for selecting the primary window mode during onboarding. The caller supplies the choices,
 * so a device that cannot offer the HOME role never lists it.
 */
class WelcomePrimaryWindowChoiceAdapter(
    private val choices: List<LauncherPrimaryWindow>,
    private var selectedChoice: LauncherPrimaryWindow,
    private var recommendedChoice: LauncherPrimaryWindow,
    private val onChoiceSelected: (LauncherPrimaryWindow) -> Unit
) : RecyclerView.Adapter<WelcomePrimaryWindowChoiceAdapter.ChoiceViewHolder>() {

    fun updateSelection(selected: LauncherPrimaryWindow, recommended: LauncherPrimaryWindow) {
        val oldSelected = selectedChoice
        val oldRecommended = recommendedChoice
        selectedChoice = selected
        recommendedChoice = recommended
        if (oldSelected != selected || oldRecommended != recommended) {
            notifyItemRangeChanged(0, choices.size)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChoiceViewHolder {
        val binding = ItemWelcomePrimaryWindowChoiceBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ChoiceViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ChoiceViewHolder, position: Int) {
        holder.bind(choices[position])
    }

    override fun getItemCount(): Int = choices.size

    inner class ChoiceViewHolder(
        private val binding: ItemWelcomePrimaryWindowChoiceBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private val defaultCardBackground = binding.cardChoice.cardBackgroundColor

        fun bind(choice: LauncherPrimaryWindow) {
            val context = binding.root.context
            val (titleRes, descRes) = when (choice) {
                LauncherPrimaryWindow.HOME_SCREEN ->
                    R.string.launcher_primary_window_home_title to R.string.launcher_primary_window_home_desc
                LauncherPrimaryWindow.DESKTOP ->
                    R.string.launcher_primary_window_desktop_title to R.string.launcher_primary_window_desktop_desc
                LauncherPrimaryWindow.RESOURCE_MANAGER ->
                    R.string.launcher_primary_window_resource_manager_title to
                        R.string.launcher_primary_window_resource_manager_desc
            }

            val isSelected = choice == selectedChoice
            val isRecommended = choice == recommendedChoice

            binding.tvChoiceTitle.setText(titleRes)
            binding.tvChoiceDescription.setText(descRes)
            binding.rbChoice.isChecked = isSelected
            binding.tvChoiceRecommended.isVisible = isRecommended

            val density = context.resources.displayMetrics.density
            if (isSelected) {
                val primaryColor = MaterialColors.getColor(
                    binding.cardChoice,
                    androidx.appcompat.R.attr.colorPrimary,
                )
                binding.cardChoice.setCardBackgroundColor(
                    ColorUtils.blendARGB(defaultCardBackground.defaultColor, primaryColor, SELECTED_FILL_RATIO)
                )
                binding.cardChoice.strokeColor = ColorUtils.setAlphaComponent(primaryColor, SELECTED_STROKE_ALPHA)
                binding.cardChoice.strokeWidth = (SELECTED_STROKE_DP * density).toInt().coerceAtLeast(1)
            } else {
                binding.cardChoice.setCardBackgroundColor(defaultCardBackground)
                binding.cardChoice.strokeWidth = 0
            }

            val title = context.getString(titleRes)
            val desc = context.getString(descRes)
            val recText = if (isRecommended) {
                " (${context.getString(R.string.launcher_primary_window_recommended)})"
            } else {
                ""
            }
            binding.cardChoice.contentDescription = "$title$recText. $desc"

            binding.cardChoice.setOnClickListener {
                if (choice != selectedChoice) {
                    selectedChoice = choice
                    notifyItemRangeChanged(0, choices.size)
                    onChoiceSelected(choice)
                }
            }
        }
    }

    private companion object {
        const val SELECTED_STROKE_DP = 1
        const val SELECTED_STROKE_ALPHA = 115
        const val SELECTED_FILL_RATIO = 0.14f
    }
}
