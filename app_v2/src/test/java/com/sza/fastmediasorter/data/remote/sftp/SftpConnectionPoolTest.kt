package com.sza.fastmediasorter.data.remote.sftp

import android.util.Log
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.sza.fastmediasorter.data.network.exceptions.NetworkPinRefusedException
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import timber.log.Timber
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

class SftpConnectionPoolTest {

    @Test
    fun `periodic sweep can start once and stop cleanly`() {
        val pool = SftpConnectionPool()

        assertFalse(pool.isPeriodicSweepActive())

        pool.startPeriodicSweepForTest()
        pool.startPeriodicSweepForTest()

        assertTrue(pool.isPeriodicSweepActive())

        pool.stopPeriodicSweepForTest()

        assertFalse(pool.isPeriodicSweepActive())
    }

    @Test
    fun `qualifying creation failure short-circuits the next handshake`() {
        val pool = SftpConnectionPool()
        val failure = unreachable()

        pool.applyHandshakeOutcomeForTest(info(), failure)

        assertSame(failure, guardFailure(pool, info()))
    }

    @Test
    fun `guard stays silent for a distinct endpoint`() {
        val pool = SftpConnectionPool()

        pool.applyHandshakeOutcomeForTest(info(), unreachable())

        assertPasses(pool, info(host = "other-host"))
    }

    @Test
    fun `explicit invalidation permits a new handshake`() = runBlocking {
        val pool = SftpConnectionPool()

        pool.applyHandshakeOutcomeForTest(info(), unreachable())
        pool.invalidate(info())

        assertPasses(pool, info())
    }

    @Test
    fun `global reset clears failures for every endpoint`() = runBlocking {
        val pool = SftpConnectionPool()
        val first = info(host = "one")
        val second = info(host = "two")

        pool.applyHandshakeOutcomeForTest(first, unreachable())
        pool.applyHandshakeOutcomeForTest(second, unreachable())
        pool.disconnectAll()

        assertPasses(pool, first)
        assertPasses(pool, second)
    }

    @Test
    fun `pool delegates eligibility to SftpConnectionFailureCache`() {
        val pool = SftpConnectionPool()

        // An auth or host-key refusal proves nothing about reachability and must stay retryable,
        // so the pool arms its guard only for what the cache accepts.
        pool.applyHandshakeOutcomeForTest(info(), JSchException("Auth fail"))

        assertPasses(pool, info())
    }

    @Test
    fun `successful handshake clears the prior failure`() {
        val pool = SftpConnectionPool()

        pool.applyHandshakeOutcomeForTest(info(), unreachable())
        pool.applyHandshakeOutcomeForTest(info(), null)

        assertPasses(pool, info())
    }

    @Test
    fun `a claimed playback slot is never handed to a second borrower`() {
        val pool = SftpConnectionPool()
        val slot = playbackSlot()

        assertSame(slot, pool.claimIdlePlaybackChannel(listOf(slot)))
        assertNull(pool.claimIdlePlaybackChannel(listOf(slot)))
    }

    @Test
    fun `releasing a playback slot makes it claimable again`() {
        val pool = SftpConnectionPool()
        val slot = playbackSlot()

        pool.claimIdlePlaybackChannel(listOf(slot))
        pool.releasePlaybackClaim(listOf(slot), slot.channel)

        assertSame(slot, pool.claimIdlePlaybackChannel(listOf(slot)))
    }

    @Test
    fun `an overlapping borrow takes the second slot rather than the busy one`() {
        val pool = SftpConnectionPool()
        val outgoing = playbackSlot()
        val spare = playbackSlot()

        val first = pool.claimIdlePlaybackChannel(listOf(outgoing, spare))
        val second = pool.claimIdlePlaybackChannel(listOf(outgoing, spare))

        assertSame(outgoing, first)
        assertSame(spare, second)
    }

    @Test
    fun `a disconnected slot is skipped`() {
        val pool = SftpConnectionPool()

        assertNull(pool.claimIdlePlaybackChannel(listOf(playbackSlot(connected = false))))
    }

    @Test
    fun `a file ops slot is never claimed for playback`() {
        val pool = SftpConnectionPool()

        assertNull(
            pool.claimIdlePlaybackChannel(listOf(playbackSlot(purpose = ChannelPurpose.FILE_OPS)))
        )
    }

    @Test
    fun `reconnect series is bounded and backs off after an immediate first attempt`() {
        val delays = (0 until SftpConnectionPool.RECONNECT_ATTEMPTS).map { SftpConnectionPool.reconnectDelayMs(it) }

        assertEquals(listOf(0L, 500L, 1_000L), delays)
    }

    @Test
    fun `auth rejection and host-key mismatch stop the reconnect series`() {
        assertTrue(SftpConnectionPool.stopsReconnect(JSchException("Auth fail")))
        assertTrue(SftpConnectionPool.stopsReconnect(HostKeyMismatchException("SHA256:aaa", "SHA256:bbb")))
    }

    @Test
    fun `transport failures keep the reconnect series going`() {
        assertFalse(SftpConnectionPool.stopsReconnect(unreachable()))
        assertFalse(SftpConnectionPool.stopsReconnect(ConnectException("Connection refused")))
        assertFalse(SftpConnectionPool.stopsReconnect(IOException("inputstream is closed")))
    }

    private fun playbackSlot(
        connected: Boolean = true,
        purpose: ChannelPurpose = ChannelPurpose.PLAYBACK
    ): SftpConnectionPool.PooledChannel {
        val channel = mockk<ChannelSftp>()
        every { channel.isConnected } returns connected
        return SftpConnectionPool.PooledChannel(channel, Mutex(), purpose)
    }

    /** Returns the throwable the guard rethrows, failing the test if it lets the handshake through. */
    @Test
    fun `a refused PIN is a verdict that never heals on retry`() {
        assertTrue(SftpConnectionPool.stopsReconnect(NetworkPinRefusedException()))
    }

    @Test
    fun `a proven root gets a session key of its own`() {
        val plain = info()
        val music = plain.copy(rootProof = SftpRootProof("Music", "4711"))
        val photos = plain.copy(rootProof = SftpRootProof("Photos", "4711"))

        with(SftpConnectionPool.Companion) {
            assertNotEquals(plain.sessionKey(), music.sessionKey())
            assertNotEquals(music.sessionKey(), photos.sessionKey())
            assertNotEquals(music.sessionKey(), music.copy(rootProof = SftpRootProof("Music", "9999")).sessionKey())
            assertEquals(music.sessionKey(), music.copy().sessionKey())
        }
    }

    @Test
    fun `a failure recorded for one root does not short-circuit another root or the password login`() {
        val pool = SftpConnectionPool()
        val music = info().copy(rootProof = SftpRootProof("Music", "4711"))
        val failure = unreachable()

        pool.applyHandshakeOutcomeForTest(music, failure)

        assertSame(failure, guardFailure(pool, music))
        assertPasses(pool, info())
        assertPasses(pool, info().copy(rootProof = SftpRootProof("Photos", "4711")))
    }

    @Test
    fun `reusing cached connect failure in withConnection emits no warning log`() = runBlocking {
        val pool = SftpConnectionPool()
        val endpoint = info()
        val failure = unreachable()
        val warnings = mutableListOf<String>()
        val infos = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (priority >= Log.WARN) warnings.add(message)
                if (priority == Log.INFO) infos.add(message)
            }
        }
        pool.applyHandshakeOutcomeForTest(endpoint, failure)
        assertTrue(pool.hasRecentFailureWithoutLiveSession(endpoint))

        Timber.plant(tree)
        try {
            val result = pool.withConnection(endpoint) { Result.success(Unit) }

            assertSame(failure, result.exceptionOrNull())
            assertTrue("expected no warn logs on reused failure, got $warnings", warnings.isEmpty())
            assertTrue(infos.any { it.contains("SFTP connect skipped") })
        } finally {
            Timber.uproot(tree)
        }

        pool.invalidate(endpoint)
        assertFalse(pool.hasRecentFailureWithoutLiveSession(endpoint))
    }

    private fun guardFailure(pool: SftpConnectionPool, info: SftpClient.SftpConnectionInfo): Throwable =
        runCatching { pool.failFastIfRecentlyUnreachableForTest(info) }.exceptionOrNull()
            ?: throw AssertionError("expected the recent-failure guard to short-circuit ${info.host}")

    private fun assertPasses(pool: SftpConnectionPool, info: SftpClient.SftpConnectionInfo) {
        pool.failFastIfRecentlyUnreachableForTest(info)
    }

    private fun unreachable(): Throwable =
        JSchException("timeout: socket is not established", SocketTimeoutException("failed to connect"))

    private fun info(host: String = "host") =
        SftpClient.SftpConnectionInfo(host = host, username = "user")
}
