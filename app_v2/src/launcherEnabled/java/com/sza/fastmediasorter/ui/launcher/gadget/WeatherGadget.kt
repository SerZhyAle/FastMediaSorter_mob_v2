package com.sza.fastmediasorter.ui.launcher.gadget

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.format.QuantityFormatter
import com.sza.fastmediasorter.databinding.GadgetLauncherWeatherBinding
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.model.weather.WeatherLocation
import com.sza.fastmediasorter.domain.model.weather.WeatherSnapshot
import com.sza.fastmediasorter.domain.model.weather.WeatherUnit
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.WeatherResult
import com.sza.fastmediasorter.domain.usecase.weather.GetLauncherWeatherUseCase
import com.sza.fastmediasorter.util.resolveActivityCompat
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * S0426: current conditions for one place on the launcher desktop, on keyless Open-Meteo data.
 */
class WeatherGadget @Inject constructor(
    private val getWeather: Lazy<GetLauncherWeatherUseCase>,
    private val settingsRepository: Lazy<SettingsRepository>,
    private val quantityFormatter: Lazy<QuantityFormatter>,
) : LauncherGadget {

    override val key: String = LauncherGadgetRegistry.KEY_WEATHER
    override val defaultSpanW: Int = 2
    override val defaultSpanH: Int = 1
    override val minSpanW: Int = 1
    override val minSpanH: Int = 1
    override val labelRes: Int = R.string.launcher_gadget_weather
    override val iconRes: Int = R.drawable.ic_weather_partly_cloudy
    override val requiresResourceParam: Boolean = false

    override fun createView(container: FrameLayout, host: LauncherGadgetHost, param: String?): View =
        WeatherGadgetView(
            container.context,
            param,
            getWeather.get(),
            settingsRepository.get(),
            quantityFormatter.get(),
        )
}

private class WeatherGadgetView(
    context: Context,
    param: String?,
    private val getWeather: GetLauncherWeatherUseCase,
    private val settingsRepository: SettingsRepository,
    private val quantityFormatter: QuantityFormatter,
) : LauncherGadgetView(context) {

    private val binding = GadgetLauncherWeatherBinding.inflate(LayoutInflater.from(context), this)

    private val location: WeatherLocation? = WeatherLocation.decode(param)

    // S2795: what the "updated at" stamp is printed with. Held as state rather than passed down because
    // a tap refresh renders outside the settings collection that supplies it; the default is only ever
    // read by a tap landing before the first emission, which the collection replaces at once.
    private var unitSystem: UnitSystem = UnitSystem.DEFAULT

    /**
     * The base class's scope while attached and STARTED, so a tap refresh dies with the cell rather than
     * outliving it on the host's scope.
     */
    private var activeScope: CoroutineScope? = null

    /** Kept so a newer tap cancels the older refresh instead of racing it to render last. */
    private var tapRefreshJob: Job? = null

    init {
        contentDescription = context.getString(R.string.launcher_gadget_weather_actions)
        setOnClickListener {
            openWeatherApp(context)
            refreshWeatherOnTap()
        }
    }

    private fun refreshWeatherOnTap() {
        val place = location ?: return
        val scope = activeScope ?: return
        tapRefreshJob?.cancel()
        tapRefreshJob = scope.launch {
            when (val result = getWeather(place, forceRefresh = true)) {
                is WeatherResult.Fresh -> showSnapshot(result.snapshot, stale = false)
                is WeatherResult.Stale -> showSnapshot(result.snapshot, stale = true)
                WeatherResult.Unavailable -> showMessage(R.string.launcher_gadget_weather_unavailable)
            }
        }
    }

    override suspend fun CoroutineScope.onActive() {
        val place = location
        if (place == null) {
            showMessage(R.string.launcher_gadget_weather_no_location)
            return
        }
        activeScope = this
        try {
            // S2716: the refresh loop is restarted by a unit-system change, so a switch made in settings
            // reaches the card at once instead of waiting out the rest of the twenty-minute tick.
            settingsRepository.getSettings()
                .map { it.unitSystem }
                .distinctUntilChanged()
                .collectLatest { system ->
                    unitSystem = system
                    while (currentCoroutineContext().isActive) {
                        when (val result = getWeather(place)) {
                            is WeatherResult.Fresh -> showSnapshot(result.snapshot, stale = false)
                            is WeatherResult.Stale -> showSnapshot(result.snapshot, stale = true)
                            WeatherResult.Unavailable ->
                                showMessage(R.string.launcher_gadget_weather_unavailable)
                        }
                        delay(REFRESH_INTERVAL_MS)
                    }
                }
        } finally {
            activeScope = null
            tapRefreshJob = null
        }
    }

    private fun showSnapshot(snapshot: WeatherSnapshot, stale: Boolean) {
        binding.gadgetWeatherIcon.setImageResource(iconFor(snapshot.condition, snapshot.isDay))
        binding.gadgetWeatherIcon.setPadding(0, 0, 0, 0)
        binding.gadgetWeatherIcon.alpha = FULL_ICON_ALPHA
        binding.gadgetWeatherIcon.isVisible = true
        binding.gadgetWeatherCaption.isVisible = false
        binding.gadgetWeatherTemperature.isVisible = true
        binding.gadgetWeatherTemperature.text = formatTemperature(snapshot)
        binding.gadgetWeatherPlace.text = snapshot.location.label
        binding.gadgetWeatherPlace.isVisible = true
        val formattedTime = quantityFormatter.format(Quantity.Instant(snapshot.observedAtMs), unitSystem)
        binding.gadgetWeatherUpdatedAt.text =
            context.getString(R.string.launcher_gadget_weather_updated_at, formattedTime)
        binding.gadgetWeatherUpdatedAt.isVisible = true
        binding.gadgetWeatherMessage.isVisible = stale
        if (stale) {
            binding.gadgetWeatherMessage.setText(R.string.launcher_gadget_weather_stale)
        }
    }

    /** Keeps whatever value is already on screen - an outage must not blank a readable block. */
    private fun showMessage(messageRes: Int) {
        binding.gadgetWeatherMessage.setText(messageRes)
        binding.gadgetWeatherMessage.isVisible = true
        val hasReading = binding.gadgetWeatherTemperature.text.isNotEmpty()
        binding.gadgetWeatherTemperature.isVisible = hasReading
        binding.gadgetWeatherPlace.isVisible = hasReading
        // Show a location pin when unconfigured and hide the icon on outage so no fake forecast appears.
        if (!hasReading) {
            if (location == null) {
                val padPx = resources.getDimensionPixelSize(R.dimen.margin_medium)
                binding.gadgetWeatherIcon.setImageResource(R.drawable.ic_location)
                binding.gadgetWeatherIcon.setPadding(padPx, padPx, padPx, padPx)
                binding.gadgetWeatherIcon.alpha = UNCONFIGURED_ICON_ALPHA
                binding.gadgetWeatherIcon.isVisible = true
            } else {
                binding.gadgetWeatherIcon.isVisible = false
            }
        } else {
            binding.gadgetWeatherIcon.setPadding(0, 0, 0, 0)
            binding.gadgetWeatherIcon.alpha = FULL_ICON_ALPHA
            binding.gadgetWeatherIcon.isVisible = true
        }
        binding.gadgetWeatherCaption.isVisible = !hasReading
    }

    private fun formatTemperature(snapshot: WeatherSnapshot): String {
        val suffix = if (snapshot.unit == WeatherUnit.FAHRENHEIT) FAHRENHEIT_SUFFIX else CELSIUS_SUFFIX
        return String.format(Locale.getDefault(), TEMPERATURE_FORMAT, snapshot.temperature) + suffix
    }

    /**
     * Opens whichever weather app the device has; a stock weather app is not guaranteed, so a web
     * search for the same place is the fallback and "nothing resolves" is a silent no-op rather than a
     * crash on the home screen (same contract as the clock gadget).
     */
    private fun openWeatherApp(context: Context) {
        val packageManager = context.packageManager
        val installed = WEATHER_PACKAGES
            .firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
        val intent = installed ?: Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(SearchManager.QUERY, searchQuery(context))
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (installed == null && packageManager.resolveActivityCompat(intent) == null) {
            Timber.i("Launcher weather gadget: no weather app and no search app to open")
            return
        }
        runCatching { context.startActivity(intent) }
            .onFailure { Timber.w(it, "Launcher weather gadget: weather app refused to open") }
    }

    private fun searchQuery(context: Context): String {
        val label = location?.label.orEmpty()
        val weatherWord = context.getString(R.string.launcher_gadget_weather)
        return if (label.isEmpty()) weatherWord else "$weatherWord $label"
    }

    private companion object {
        val REFRESH_INTERVAL_MS = TimeUnit.MINUTES.toMillis(20)
        const val FULL_ICON_ALPHA = 1.0f
        const val UNCONFIGURED_ICON_ALPHA = 0.55f
        const val TEMPERATURE_FORMAT = "%.0f"
        const val CELSIUS_SUFFIX = "°"
        const val FAHRENHEIT_SUFFIX = "°F"

        /** Stock weather apps, most common first; all are optional and usually absent on AOSP. */
        val WEATHER_PACKAGES = listOf(
            "com.google.android.apps.weather",
            "com.sec.android.daemonapp",
            "com.miui.weather2",
            "com.oneplus.weather",
            "com.huawei.android.totemweather",
        )
    }
}
