package com.sza.fastmediasorter.ui.tourist.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.weather.WeatherCondition
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter.Companion.NO_VALUE
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter.TileValue

/**
 * S4145: content of the sun and weather tiles.
 *
 * Every provider-fed tile carries the Open-Meteo credit while it shows a reading (CC BY 4.0, S4068) and
 * says why it is empty when it does not.
 */
class TouristWeatherTileContentBuilder(
    private val context: Context,
    private val formatter: TouristTileValueFormatter,
) {

    fun weather(state: TouristDashboardState): TouristTileContent = tileContent(
        context,
        conditionIcon(state.weatherCondition),
        R.string.tourist_tile_weather,
        formatter.temperature(state.temperatureCelsius),
        formatter.weatherCondition(state.weatherCondition) ?: weatherUnavailableDetail(state),
        R.color.tourist_tile_bg_weather,
    )

    fun dewPoint(state: TouristDashboardState): TouristTileContent {
        val reading = formatter.temperature(state.dewPointCelsius)
        return tileContent(
            context,
            R.drawable.ic_sun_dewpoint,
            R.string.tourist_tile_dew_point,
            reading,
            if (reading.value == NO_VALUE) {
                weatherUnavailableDetail(state)
            } else {
                string(R.string.launcher_gadget_weather_attribution)
            },
            R.color.tourist_tile_bg_dew_point,
        )
    }

    /** The arrow points where the wind blows to; the provider reports where it comes from. */
    fun wind(state: TouristDashboardState): TouristTileContent {
        val details = state.weatherDetails
        val direction = details.windDirectionDegrees?.toFloat()
        val speed = formatter.windSpeed(details.windSpeedKmh)
        val detail = if (speed.value == NO_VALUE) {
            weatherUnavailableDetail(state)
        } else {
            val gusts = formatter.windSpeed(details.windGustsKmh)
            context.getString(R.string.tourist_detail_wind, gusts.value, gusts.unit, formatter.cardinal(direction))
        }
        val visual = direction?.let { HeroVisual.Arrow((it + HALF_TURN) % FULL_TURN) } ?: HeroVisual.None
        return tileContent(
            context,
            R.drawable.ic_weather_wind,
            R.string.tourist_tile_wind,
            speed,
            detail,
            R.color.tourist_tile_bg_group_weather,
            visual,
        )
    }

    fun feelsLike(state: TouristDashboardState): TouristTileContent = providerTile(
        state,
        R.drawable.ic_weather_feels_like,
        R.string.tourist_tile_feels_like,
        formatter.temperature(state.weatherDetails.apparentTemperatureCelsius),
    )

    fun humidity(state: TouristDashboardState): TouristTileContent = providerTile(
        state,
        R.drawable.ic_weather_humidity,
        R.string.tourist_tile_humidity,
        formatter.percent(state.weatherDetails.humidityPercent),
    )

    fun uvIndex(state: TouristDashboardState): TouristTileContent = providerTile(
        state,
        R.drawable.ic_weather_clear,
        R.string.tourist_tile_uv_index,
        formatter.uvIndex(state.weatherDetails.uvIndex),
    )

    fun precipitation(state: TouristDashboardState): TouristTileContent = providerTile(
        state,
        R.drawable.ic_weather_rain,
        R.string.tourist_tile_precipitation,
        formatter.percent(state.weatherDetails.precipitationProbabilityPercent),
    )

    fun cloudCover(state: TouristDashboardState): TouristTileContent = providerTile(
        state,
        R.drawable.ic_cloud,
        R.string.tourist_tile_cloud_cover,
        formatter.percent(state.weatherDetails.cloudCoverPercent),
    )

    fun visibility(state: TouristDashboardState): TouristTileContent = providerTile(
        state,
        R.drawable.ic_weather_fog,
        R.string.tourist_tile_visibility,
        formatter.visibility(state.weatherDetails.visibilityMetres),
    )

    private fun providerTile(
        state: TouristDashboardState,
        iconRes: Int,
        labelRes: Int,
        reading: TileValue,
    ): TouristTileContent = tileContent(
        context,
        iconRes,
        labelRes,
        reading,
        if (reading.value == NO_VALUE) {
            weatherUnavailableDetail(state)
        } else {
            string(R.string.launcher_gadget_weather_attribution)
        },
        R.color.tourist_tile_bg_group_weather,
    )

    /**
     * FMSAND-5771: Open-Meteo tiles are web-backed rather than hardware sensors, so empty states
     * report the blocking location or network reason instead of "Sensor unavailable".
     */
    private fun weatherUnavailableDetail(state: TouristDashboardState): String = string(
        when {
            !state.hasLocationPermission -> R.string.tourist_status_permission_required
            !state.isLocationEnabled -> R.string.tourist_status_location_off
            else -> R.string.tourist_status_no_data
        },
    )

    private fun conditionIcon(condition: WeatherCondition?): Int = when (condition) {
        WeatherCondition.CLEAR -> R.drawable.ic_weather_clear
        WeatherCondition.CLOUDY -> R.drawable.ic_cloud
        WeatherCondition.FOG -> R.drawable.ic_weather_fog
        WeatherCondition.RAIN -> R.drawable.ic_weather_rain
        WeatherCondition.SNOW -> R.drawable.ic_weather_snow
        WeatherCondition.THUNDERSTORM -> R.drawable.ic_weather_thunderstorm
        WeatherCondition.PARTLY_CLOUDY, WeatherCondition.UNKNOWN, null -> R.drawable.ic_weather_partly_cloudy
    }

    private fun string(res: Int): String = context.getString(res)

    private companion object {
        const val HALF_TURN = 180f
        const val FULL_TURN = 360f
    }
}
