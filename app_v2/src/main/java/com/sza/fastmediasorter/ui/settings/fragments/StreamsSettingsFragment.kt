package com.sza.fastmediasorter.ui.settings.fragments

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.FragmentSettingsStreamsBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.StreamDefaultSort
import com.sza.fastmediasorter.domain.model.StreamMediaTypeFilter
import com.sza.fastmediasorter.domain.model.StreamTrackLanguage
import com.sza.fastmediasorter.domain.model.StreamsCatalogRefreshPolicy
import com.sza.fastmediasorter.ui.settings.SettingsOptionLabels
import com.sza.fastmediasorter.ui.settings.SettingsViewModel
import com.sza.fastmediasorter.ui.settings.StreamsSettingsViewModel
import com.sza.fastmediasorter.ui.settings.helpers.StreamMarksSettingsManager
import com.sza.fastmediasorter.ui.streams.StreamsActivity
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
/**
 * S0575: Media-tab "Streams" section hosting the single feature master toggle. Mirrors
 * [OtherMediaSettingsFragment]'s toggle binding - shared [SettingsViewModel] via activityViewModels,
 * the BaseSettingsFragment bindSwitch helper, and a settings Flow collected on the view lifecycle.
 */
@AndroidEntryPoint
class StreamsSettingsFragment : BaseSettingsFragment() {

    private var _binding: FragmentSettingsStreamsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: SettingsViewModel by activityViewModels()
    private val streamsViewModel: StreamsSettingsViewModel by viewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsStreamsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bindSwitch(binding.rowEnableStreams) { isChecked ->
            viewModel.updateSettings { it.copy(enableStreams = isChecked) }
        }
        // S1148: opt-in resilient radio buffering profile (start-up cushion + silent reconnects).
        bindSwitch(binding.rowSmartBuffering) { isChecked ->
            viewModel.updateSettings { it.copy(streamsSmartBuffering = isChecked) }
        }
        // S1143: ON routes an audio channel to the full-screen visualizer player instead of the inline row.
        bindSwitch(binding.rowVisualizeAsMusic) { isChecked ->
            viewModel.updateSettings { it.copy(streamsVisualizeAsMusic = isChecked) }
        }
        // S4116: off keeps the receiver's default of asking before a cast plays (DEVICE-EXCHANGE 7.8).
        bindSwitch(binding.rowCastPlayAtOnce) { isChecked ->
            viewModel.updateSettings { it.copy(streamsCastPlayAtOnce = isChecked) }
        }
        // S4247: off keeps asking "Play" when a broadcast waited for since its link was opened starts (item CI).
        bindSwitch(binding.rowPendingPlayAtOnce) { isChecked ->
            viewModel.updateSettings { it.copy(streamsPendingPlayAtOnce = isChecked) }
        }

        // S2787: second entry point to the app-wide PiP flag, mirroring PlaybackSettingsFragment.
        // Same API 31+ gate as the original row; the shared settings Flow keeps the two copies in sync.
        binding.layoutStreamsPip.isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        bindSwitch(binding.rowStreamsEnablePip) { isChecked ->
            viewModel.updateSettings { it.copy(enablePictureInPicture = isChecked) }
        }

        // S0659: dropdown entries follow each enum's declaration order so the chosen index maps back to
        // the enum via `entries[index]`. Sort/filter reuse the existing list-screen labels; only the
        // catalog-refresh policy gets settings-specific entries.
        binding.rowDefaultSort.setEntries(SettingsOptionLabels.streamsSort.map { getString(it) })
        binding.rowDefaultMediaFilter.setEntries(SettingsOptionLabels.streamsMediaFilter.map { getString(it) })
        binding.rowCatalogRefresh.setEntries(SettingsOptionLabels.streamsCatalogRefresh.map { getString(it) })
        // S1144: same option list for both language rows; order must match StreamTrackLanguage.entries.
        val languageEntries = SettingsOptionLabels.streamsTrackLanguage.map { getString(it) }
        binding.rowDefaultAudioLanguage.setEntries(languageEntries)
        binding.rowDefaultSubtitleLanguage.setEntries(languageEntries)

        bindDropdown(binding.rowDefaultSort) {
            viewModel.updateSettings { latest ->
                latest.copy(streamsDefaultSort = StreamDefaultSort.entries[it])
            }
        }
        bindDropdown(binding.rowDefaultMediaFilter) {
            viewModel.updateSettings { latest ->
                latest.copy(streamsDefaultMediaFilter = StreamMediaTypeFilter.entries[it])
            }
        }
        bindDropdown(binding.rowCatalogRefresh) {
            viewModel.updateSettings { latest ->
                latest.copy(streamsCatalogRefreshPolicy = StreamsCatalogRefreshPolicy.entries[it])
            }
        }
        bindDropdown(binding.rowDefaultAudioLanguage) {
            viewModel.updateSettings { latest ->
                latest.copy(streamsDefaultAudioLanguage = StreamTrackLanguage.entries[it])
            }
        }
        bindDropdown(binding.rowDefaultSubtitleLanguage) {
            viewModel.updateSettings { latest ->
                latest.copy(streamsDefaultSubtitleLanguage = StreamTrackLanguage.entries[it])
            }
        }

        StreamMarksSettingsManager(this, binding, streamsViewModel).bind()

        binding.btnClearPlayStatuses.setOnClickListener { confirmClearPlayStatuses() }
        binding.btnClearStreamsDatabase.setOnClickListener { confirmClearStreamsDatabase() }

        collectOnLifecycle(viewModel.settings) { settings: AppSettings ->
            setSwitchChecked(binding.rowEnableStreams, settings.enableStreams)
            setSwitchChecked(binding.rowSmartBuffering, settings.streamsSmartBuffering)
            setSwitchChecked(binding.rowVisualizeAsMusic, settings.streamsVisualizeAsMusic)
            setSwitchChecked(binding.rowCastPlayAtOnce, settings.streamsCastPlayAtOnce)
            setSwitchChecked(binding.rowPendingPlayAtOnce, settings.streamsPendingPlayAtOnce)
            setSwitchChecked(binding.rowStreamsEnablePip, settings.enablePictureInPicture)
            withSettingsUpdate {
                setDropdownSelection(binding.rowDefaultSort, settings.streamsDefaultSort.ordinal)
                setDropdownSelection(binding.rowDefaultMediaFilter, settings.streamsDefaultMediaFilter.ordinal)
                setDropdownSelection(binding.rowCatalogRefresh, settings.streamsCatalogRefreshPolicy.ordinal)
                setDropdownSelection(binding.rowDefaultAudioLanguage, settings.streamsDefaultAudioLanguage.ordinal)
                setDropdownSelection(
                    binding.rowDefaultSubtitleLanguage,
                    settings.streamsDefaultSubtitleLanguage.ordinal
                )
            }
            // S0578/S0659: the defaults group, clear action and shortcut all follow the master toggle -
            // hidden when Streams is off so the section stays compact while the feature is disabled.
            val sectionVisibility = if (settings.enableStreams) View.VISIBLE else View.GONE
            binding.streamsDefaultsGroup.visibility = sectionVisibility
            binding.btnClearPlayStatuses.visibility = sectionVisibility
            binding.btnStreams.visibility = sectionVisibility
            binding.btnClearStreamsDatabase.visibility = sectionVisibility
        }
        // Opens the Streams screen to manage sources when the feature is enabled.
        binding.btnStreams.setOnClickListener {
            startActivity(Intent(requireContext(), StreamsActivity::class.java))
        }
    }

    /**
     * S0659: confirm before wiping every channel's OK/FAIL play-status bullet (the channels stay). The
     * ViewModel owns the DB clear; the fragment only confirms and reports the result.
     */
    private fun confirmClearPlayStatuses() {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(R.string.settings_streams_clear_statuses_confirm)
            .setPositiveButton(R.string.ok) { _, _ ->
                viewModel.clearStreamPlayStatuses()
                Toast.makeText(
                    requireContext(),
                    R.string.settings_streams_clear_statuses_done,
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this@StreamsSettingsFragment)
    }

    private fun confirmClearStreamsDatabase() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.settings_streams_clear_database_confirm_title)
            .setMessage(R.string.settings_streams_clear_database_confirm_message)
            .setPositiveButton(R.string.settings_streams_clear_database) { _, _ ->
                val appContext = requireContext().applicationContext
                streamsViewModel.clearStreamsDatabase { removed ->
                    Toast.makeText(
                        appContext,
                        appContext.getString(R.string.settings_streams_clear_database_done, removed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this@StreamsSettingsFragment)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
