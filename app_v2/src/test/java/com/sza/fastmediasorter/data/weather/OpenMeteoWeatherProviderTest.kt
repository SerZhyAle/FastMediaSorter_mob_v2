package com.sza.fastmediasorter.data.weather

import com.sza.fastmediasorter.domain.model.weather.WeatherLocation
import com.sza.fastmediasorter.domain.model.weather.WeatherUnit
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class OpenMeteoWeatherProviderTest {

    private data class LogEntry(val message: String, val throwable: Throwable?)

    private class CapturingTree : Timber.Tree() {
        val entries = mutableListOf<LogEntry>()

        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            entries += LogEntry(message, t)
        }
    }

    private lateinit var tree: CapturingTree

    private val location = WeatherLocation(
        latitude = TEST_LATITUDE,
        longitude = TEST_LONGITUDE,
        label = "Kyiv",
    )

    @Before
    fun setUp() {
        tree = CapturingTree()
        Timber.plant(tree)
    }

    @After
    fun tearDown() {
        Timber.uproot(tree)
    }

    @Test
    fun `offline UnknownHostException logs single line without stacktrace and returns null`() = runBlocking {
        val provider = providerFailingWith(UnknownHostException("Unable to resolve host api.open-meteo.com"))

        val snapshot = provider.currentWeather(location, WeatherUnit.CELSIUS)

        assertNull(snapshot)
        val entry = tree.entries.single()
        assertNull("offline DNS error must not log stacktrace", entry.throwable)
        assertTrue(entry.message.contains("UnknownHostException"))
        assertTrue(entry.message.contains("Unable to resolve host"))
        assertFalse(entry.message.contains("\n"))
    }

    @Test
    fun `offline SocketTimeoutException logs single line without stacktrace and returns null`() = runBlocking {
        val provider = providerFailingWith(SocketTimeoutException("connect timed out"))

        val snapshot = provider.currentWeather(location, WeatherUnit.CELSIUS)

        assertNull(snapshot)
        val entry = tree.entries.single()
        assertNull("offline timeout must not log stacktrace", entry.throwable)
        assertTrue(entry.message.contains("SocketTimeoutException"))
        assertTrue(entry.message.contains("connect timed out"))
        assertFalse(entry.message.contains("\n"))
    }

    @Test
    fun `offline ConnectException logs single line without stacktrace and returns null`() = runBlocking {
        val provider = providerFailingWith(ConnectException("ENETUNREACH (Network is unreachable)"))

        val results = provider.searchLocations("Kyiv", "en")

        assertTrue(results.isEmpty())
        val entry = tree.entries.single()
        assertNull("offline connect error must not log stacktrace", entry.throwable)
        assertTrue(entry.message.contains("ConnectException"))
        assertTrue(entry.message.contains("ENETUNREACH"))
        assertFalse(entry.message.contains("\n"))
    }

    @Test
    fun `unexpected SSLException keeps throwable stacktrace in log`() = runBlocking {
        val failure = SSLHandshakeException("certificate pin mismatch")
        val provider = providerFailingWith(failure)

        val snapshot = provider.currentWeather(location, WeatherUnit.CELSIUS)

        assertNull(snapshot)
        val entry = tree.entries.single()
        assertSame(failure, entry.throwable)
        assertTrue(entry.message.contains("Open-Meteo current weather unreachable"))
    }

    private fun providerFailingWith(failure: IOException): OpenMeteoWeatherProvider {
        val call = mockk<Call>()
        every { call.execute() } throws failure
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } returns call
        return OpenMeteoWeatherProvider(client)
    }

    private companion object {
        const val TEST_LATITUDE = 50.45
        const val TEST_LONGITUDE = 30.52
    }
}
