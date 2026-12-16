package com.sza.fastmediasorter.data.remote.sftp

import androidx.annotation.WorkerThread
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.sza.fastmediasorter.core.util.handingOffCloseable
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.network.exceptions.LocalNetworkPermissionDeniedException
import com.sza.fastmediasorter.data.network.exceptions.NetworkAccessDeniedException
import com.sza.fastmediasorter.data.network.exceptions.NetworkConnectionLostException
import com.sza.fastmediasorter.data.network.exceptions.NetworkErrorClassifier
import com.sza.fastmediasorter.data.network.exceptions.NetworkHostKeyChangedException
import com.sza.fastmediasorter.data.network.exceptions.NetworkPinRefusedException
import com.sza.fastmediasorter.data.network.exceptions.NetworkTimeoutException
import com.sza.fastmediasorter.data.network.exceptions.WifiRequiredException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTunnelProxy
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTunnelRouter
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress.forLog
import com.sza.fastmediasorter.utils.SshFingerprintNormalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/** Purpose of an SFTP channel within a pooled session (S0113: unified-session). */
enum class ChannelPurpose { PLAYBACK, FILE_OPS }

/**
 * SFTP session + channel pool for SftpClient.
 *
 * One [PooledConnection] per (host, port, user) holds a single JSch [Session] and a list of
 * [PooledChannel]s partitioned by [ChannelPurpose]. The unified design (S0113 Phase 04) eliminates
 * the two-SSH-session problem - PLAYBACK and FILE_OPS channels share one session per account.
 *
 * Active borrowers (PLAYBACK streams and FILE_OPS blocks) are tracked via
 * [PooledConnection.activeBorrowCount] so idle cleanup and invalidation never evict a session
 * while a caller is mid-block (S0113 Phase 01, S0219 Pillar B).
 *
 * Extracted to keep SftpClient below the 1000-line cap.
 *
 * @param onFirstUseHostKey receives host, port and the canonical fingerprint the server presented on
 *   every successful connect that carried no pin, so the caller can store it (TOFU, FMSCFG). Called on
 *   the connecting thread under the per-host creation lock, so it must hand the write off, never block.
 * @param onTransportLost receives the endpoint of a session dropped for a transport loss, so whoever chose
 *   that endpoint stops offering it to later opens (SHARE-SESSION 1.4 item A.4). Must not block.
 */
class SftpConnectionPool(
    private val onFirstUseHostKey: (host: String, port: Int, fingerprint: String) -> Unit = { _, _, _ -> },
    private val onTransportLost: (host: String, port: Int) -> Unit = { _, _ -> },
    private val router: ExchangeTunnelRouter? = null,
    private val client: DeviceExchangeAccountClient? = null,
) {

    /** Single SFTP channel with its serialization mutex and declared purpose. */
    data class PooledChannel(
        val channel: ChannelSftp,
        val mutex: Mutex,
        val purpose: ChannelPurpose
    ) {
        // S2319: a PLAYBACK borrow lives from open() to close() - a whole track - so [mutex] cannot
        // serialize it the way FILE_OPS does without parking the next borrower for minutes. The
        // claim flag instead makes the pool refuse a channel another reader is still streaming
        // from. Declared outside the primary constructor so it stays out of equals/hashCode, which
        // pooledChannels.remove(target) relies on.
        val playbackClaimed: AtomicBoolean = AtomicBoolean(false)
    }

    private class PooledConnection(
        val session: Session,
        val jsch: JSch,
        // S0866: CopyOnWriteArrayList - this list is mutated/iterated from four independent lock
        // domains (sessionMutex, openChannelLock, poolMutex, and lock-free evict/release paths) that
        // do not mutually exclude each other. A thread-safe collection removes the CME/lost-update
        // risk at the list level; sessionMutex/openChannelLock still guard their own per-purpose
        // count-then-add invariants (FILE_OPS vs PLAYBACK slot limits), which is orthogonal.
        val pooledChannels: MutableList<PooledChannel> = CopyOnWriteArrayList(),
        val sessionMutex: Mutex = Mutex(),
        // Guards session.openChannel() across both suspend and blocking callers (Research #2)
        val openChannelLock: ReentrantLock = ReentrantLock(),
        @Volatile var lastUsed: Long = System.currentTimeMillis(),
        // Non-zero while any borrower (PLAYBACK stream or FILE_OPS block) holds this pooled
        // session; idle cleanup and invalidation both honor this counter (S0219 Pillar B).
        val activeBorrowCount: AtomicInteger = AtomicInteger(0)
    )

    // S0046: expectedFingerprint is part of the pool key so a pinned and an unpinned session for
    // the same host:port:user are pooled separately and never share a host-key verification policy.
    // DEVICE-EXCHANGE 17 item AH: a proven connection sees one root only, so the root joins the key and a
    // session proven for one root is never shared with the password login or with another root of the server.
    // Include the proof itself so changing a PIN cannot reuse a session authenticated with the old PIN.
    internal data class ConnectionKey(
        val host: String,
        val port: Int,
        val username: String,
        val expectedFingerprint: String? = null,
        val proof: SftpRootProof? = null
    )

    /** Unified pool - one entry per (host, port, user) for both PLAYBACK and FILE_OPS. */
    // S0866: session-map mutation guard. Both the suspend path (getOrCreateSession,
    // invalidateSession, disconnectAll) and the blocking ExoPlayer path
    // (getOrCreateSessionBlocking) use this SAME monitor - previously the suspend path used a
    // kotlinx.coroutines Mutex while the blocking path used synchronized(pooledSessions), two
    // disjoint lock domains that did not exclude each other (TOCTOU: both could see existing==null
    // and both create+overwrite a session for the same key, leaking the loser's JSch session).
    // Safe as a plain monitor because every critical section below is synchronous JSch/map work
    // with zero suspension points - no coroutine ever suspends while holding it.
    private val pooledSessions = ConcurrentHashMap<ConnectionKey, PooledConnection>()

    // S1296: per-host creation locks. session.connect() blocks for up to CONNECTION_TIMEOUT, and
    // running it under the shared pooledSessions monitor made every other host queue behind one
    // unreachable server. Map mutation still happens on that monitor, so the S0866 TOCTOU
    // guarantee holds; only the SSH handshake moved out from under it.
    private val sessionCreationLocks = ConcurrentHashMap<ConnectionKey, Any>()
    private val connectionFailureCache = SftpConnectionFailureCache()

    // S1296: which pooled session a live PLAYBACK borrow belongs to. Release used to resolve the
    // owner by scanning pooledSessions, which fails once invalidateSession removes the entry while
    // the borrow is live - the decrement was skipped and the deferred disconnect never ran, leaking
    // the JSch session, its socket and its keep-alive thread until process death.
    private val playbackOwners = ConcurrentHashMap<ChannelSftp, PooledConnection>()

    private val connectionSemaphore = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var sweepJob: Job? = null

    /** ExoPlayer-facing wrapper. Both [session] and [channel] are owned by the pool - do not close. */
    data class ExoPlayerConnection(val session: Session, val channel: ChannelSftp)

    // ── Suspend path (FILE_OPS) ──────────────────────────────────────────────────────────────────

    // S3156: the annotation declares to NetworkDataSourceDispatcherDetector that `block` runs on a
    // background dispatcher, so jsch calls inside a caller's lambda are not reported as unconfined.
    /**
     * Runs [block] on a pooled FILE_OPS channel. A transport loss (SHARE-SESSION rule 6) reconnects
     * through [reconnectWithBackoff] and runs [block] once more - only when [replayable] is true. A
     * block that mutates the server (rename, delete, mkdir, a streamed upload) passes false: its reply
     * may have been lost after the server acted, so a replay reports a false "no such file" or uploads
     * the tail of a half-consumed stream as the whole file.
     */
    @WorkerThread
    suspend fun <T> withConnection(
        info: SftpClient.SftpConnectionInfo,
        replayable: Boolean = true,
        block: suspend (ChannelSftp) -> Result<T>
    ): Result<T> = withContext(Dispatchers.IO) {
        val key = info.sessionKey()
        var reusedCachedFailure = false
        try {
            connectionSemaphore.acquire()
            try {
                runWithTransportRecovery(
                    key = key,
                    info = info,
                    replayable = replayable,
                    onReusedFailure = { reusedCachedFailure = true },
                    block = block
                )
            } finally {
                connectionSemaphore.release()
            }
        } catch (e: CancellationException) {
            Timber.d("SFTP operation cancelled")
            throw e
        } catch (e: InterruptedException) {
            Timber.d("SFTP operation interrupted (coroutine cancelled)")
            Thread.currentThread().interrupt()
            throw CancellationException("SFTP interrupted", e)
        } catch (e: Exception) {
            if (reusedCachedFailure) {
                Timber.d("SFTP [FILE_OPS] operation skipped (cached connect failure): ${e.message}")
            } else {
                // S1027: concise cause instead of a full stack trace - this fires per file, and a
                // read-only source floods the log with identical 18-line traces (e.g. "permission
                // denied" on delete). The caller classifies and surfaces the failure with context.
                Timber.w("SFTP [FILE_OPS] operation failed: ${e.message}")
            }
            Result.failure(e)
        }
    }

    private suspend fun <T> runWithTransportRecovery(
        key: ConnectionKey,
        info: SftpClient.SftpConnectionInfo,
        replayable: Boolean,
        onReusedFailure: () -> Unit = {},
        block: suspend (ChannelSftp) -> Result<T>
    ): Result<T> {
        val pooled = getOrCreateSession(key, info, onReusedFailure)
        val failure = try {
            return runBorrowed(pooled, info, block)
        } catch (e: CancellationException) {
            // Cancellation must never reach the reconnect below: a torn-down channel/session looks
            // exactly like a dead transport, so a cancelled block would be re-run on a new session.
            throw e
        } catch (e: Exception) {
            e
        }
        // S0147: a silent TCP drop leaves isConnected true, so the dead-transport message counts too.
        val transportLost = !pooled.session.isConnected || isDeadTransport(failure)
        if (transportLost) {
            // SHARE-SESSION rule 10: runBorrowed already gave its borrow back, so this closes the old
            // session now instead of after the reconnect - one server slot, never two.
            invalidateSession(key)
            onTransportLost(info.host, info.port)
            if (!replayable) {
                Timber.w("SFTP [FILE_OPS] transport lost under a non-replayable operation: ${failure.message}")
            }
        }
        if (!transportLost || !replayable) throw failure
        // S0205: "inputstream is closed" can come from a cancellation teardown, not only dead TCP.
        currentCoroutineContext().ensureActive()
        Timber.w("SFTP [FILE_OPS] transport lost (${failure.message}), reconnecting")
        // The failure cache would otherwise answer every later attempt with the first refusal.
        val fresh = reconnectWithBackoff(failure, clearFailure = { connectionFailureCache.clear(info) }) {
            getOrCreateSession(key, info)
        }
        return runBorrowed(fresh, info, block)
    }

    /**
     * Holds one counted borrow of [pooled] for the duration of [block] (S0219 Pillar B) and releases
     * it on every path, so idle cleanup and invalidation never disconnect a session mid-block.
     */
    private suspend fun <T> runBorrowed(
        pooled: PooledConnection,
        info: SftpClient.SftpConnectionInfo,
        block: suspend (ChannelSftp) -> Result<T>
    ): Result<T> {
        pooled.lastUsed = System.currentTimeMillis()
        val pc = getOrCreateFileOpsChannel(pooled, info)
        pooled.activeBorrowCount.incrementAndGet()
        try {
            return pc.mutex.withLock { block(pc.channel) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!pc.channel.isConnected || isDeadTransport(e)) {
                Timber.w("SFTP [FILE_OPS] channel lost: ${e.message}")
                removeChannel(pooled, pc.channel)
            }
            throw e
        } finally {
            releaseBorrow(pooled)
        }
    }

    private suspend fun getOrCreateFileOpsChannel(
        pooled: PooledConnection,
        info: SftpClient.SftpConnectionInfo
    ): PooledChannel = pooled.sessionMutex.withLock {
        pooled.pooledChannels
            .firstOrNull { it.purpose == ChannelPurpose.FILE_OPS && it.channel.isConnected }
            ?.let { return@withLock it }

        val fileOpsCount = pooled.pooledChannels.count { it.purpose == ChannelPurpose.FILE_OPS }
        if (fileOpsCount < MAX_FILE_OPS_CHANNELS) {
            val ch = openChannelSafe(pooled)
            val pc = PooledChannel(ch, Mutex(), ChannelPurpose.FILE_OPS)
            pooled.pooledChannels.add(pc)
            Timber.d("SFTP [FILE_OPS] new channel (total=${pooled.pooledChannels.size}) for ${forLog(info.host)}")
            return@withLock pc
        }

        Timber.d("SFTP [FILE_OPS] all channels busy for ${forLog(info.host)}, reusing first")
        pooled.pooledChannels.first { it.purpose == ChannelPurpose.FILE_OPS }
    }

    private suspend fun removeChannel(pooled: PooledConnection, channel: ChannelSftp) {
        pooled.sessionMutex.withLock {
            val target = pooled.pooledChannels.firstOrNull { it.channel == channel } ?: return@withLock
            try { channel.disconnect() } catch (e: Exception) {
                Timber.w("Error disconnecting channel: ${e.message}")
            }
            pooled.pooledChannels.remove(target)
            Timber.d("SFTP removed failed channel, ${pooled.pooledChannels.size} remaining")
        }
    }

    private suspend fun getOrCreateSession(
        key: ConnectionKey,
        info: SftpClient.SftpConnectionInfo,
        onReusedFailure: () -> Unit = {}
    ): PooledConnection {
        ensurePeriodicSweepRunning()
        // S1296: handshake under a per-host lock, map work under the shared monitor.
        synchronized(creationLock(key)) {
            synchronized(pooledSessions) {
                val existing = pooledSessions[key]
                if (existing != null && existing.session.isConnected) return existing

                if (existing != null) {
                    try {
                        existing.pooledChannels.forEach { try { it.channel.disconnect() } catch (_: Exception) {} }
                        existing.session.disconnect()
                    } catch (e: Exception) { Timber.w("Error closing stale session: ${e.message}") }
                    pooledSessions.remove(key)
                }
            }
            // S1651: after the live-session check, so a healthy pooled session is never rejected by
            // a negative record left behind by an earlier attempt on a since-recovered endpoint.
            failFastIfRecentlyUnreachable(info, onReusedFailure)

            val jsch = JSch()
            applyIdentity(jsch, info, namePrefix = "key")
            val session = jsch.getSession(info.username, info.host, info.port)
            ExchangeTunnelProxy.attachIfTunnel(session, info.host, router = router, client = client)
            applyAuth(session, info)
            session.timeout = SOCKET_TIMEOUT
            // Keep-alive lets JSch's own thread detect a half-open socket and fail the session,
            // unblocking a parked ls without waiting on external invalidation. Conservative
            // interval/count keeps the cost negligible for healthy sessions.
            session.setServerAliveInterval(SERVER_ALIVE_INTERVAL_MS)
            session.setServerAliveCountMax(SERVER_ALIVE_COUNT_MAX)
            try {
                connectSession(session, info, onFirstUseHostKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                connectionFailureCache.record(info, e)
                if (isConnectTransportFailure(e)) {
                    onTransportLost(info.host, info.port)
                }
                throw e
            }
            connectionFailureCache.clear(info)

            val pooled = PooledConnection(session = session, jsch = jsch)
            var channelOpened = false
            val firstCh = try {
                openChannelSafe(pooled).also { channelOpened = true }
            } finally {
                // The session is not pooled yet, so nothing else would ever disconnect it.
                if (!channelOpened) session.disconnect()
            }
            pooled.pooledChannels.add(PooledChannel(firstCh, Mutex(), ChannelPurpose.FILE_OPS))
            synchronized(pooledSessions) { pooledSessions[key] = pooled }
            Timber.d("SFTP new session for ${forLog(info.host)}")
            return pooled
        }
    }

    private fun creationLock(key: ConnectionKey): Any = sessionCreationLocks.computeIfAbsent(key) { Any() }

    /**
     * S1651: both handshake sites call this under [creationLock], so temp cleanup, listing, paging
     * and counting share one proven socket-connect refusal instead of each waiting out its own
     * CONNECTION_TIMEOUT. Rethrows the original throwable, leaving caller messaging unchanged.
     */
    private fun failFastIfRecentlyUnreachable(
        info: SftpClient.SftpConnectionInfo,
        onReusedFailure: () -> Unit = {}
    ) {
        val recent = connectionFailureCache.recentFailure(info) ?: return
        // Owner ask: a reused refusal must stay distinguishable from a real connection attempt.
        Timber.i("SFTP connect skipped for ${forLog(info.host)}:${info.port} - recent connect failure reused")
        onReusedFailure()
        throw recent
    }

    /** True when no connected session exists for [info] and the failure cache will short-circuit connect. */
    internal fun hasRecentFailureWithoutLiveSession(info: SftpClient.SftpConnectionInfo): Boolean {
        val hasLive = pooledSessions[info.sessionKey()]?.session?.isConnected == true
        return !hasLive && connectionFailureCache.recentFailure(info) != null
    }

    suspend fun invalidate(info: SftpClient.SftpConnectionInfo) {
        connectionFailureCache.clear(info)
        invalidateSession(info.sessionKey())
    }

    private suspend fun invalidateSession(key: ConnectionKey) {
        synchronized(pooledSessions) {
            pooledSessions.remove(key)?.let { pooled ->
                // S0219 Pillar B: session is removed from the map immediately so no new checkout
                // can see it. If active borrowers still hold a reference, defer the actual
                // disconnect - the last borrower's finally block calls disconnectOrphan instead.
                val deferred = pooled.activeBorrowCount.get() > 0
                if (!deferred) {
                    try {
                        pooled.pooledChannels.forEach { try { it.channel.disconnect() } catch (_: Exception) {} }
                        pooled.session.disconnect()
                        Timber.d("SFTP invalidated session with ${pooled.pooledChannels.size} channels")
                    } catch (e: Exception) { Timber.w("Error closing invalidated session: ${e.message}") }
                } else {
                    val activeBorrows = pooled.activeBorrowCount.get()
                    Timber.d(
                        "SFTP invalidate deferred for ${key.host} (activeBorrow=$activeBorrows) - " +
                            "last borrower will disconnect"
                    )
                }
            }
        }
    }

    /** Disconnect all channels and the session of an orphaned [PooledConnection].
     * Called from withConnection's finally block when the last borrower releases a session
     * that was already removed from [pooledSessions] by [invalidateSession] (S0219 Pillar B). */
    private fun disconnectOrphan(pooled: PooledConnection) {
        pooled.pooledChannels.forEach { pc ->
            try { pc.channel.disconnect() } catch (e: Exception) {
                Timber.w("SFTP orphan channel disconnect error: ${e.message}")
            }
        }
        try { pooled.session.disconnect() } catch (e: Exception) {
            Timber.w("SFTP orphan session disconnect error: ${e.message}")
        }
        Timber.d("SFTP orphan session disconnected after last borrower released")
    }

    // ── Idle cleanup ─────────────────────────────────────────────────────────────────────────────

    private fun cleanupIdleConnections() {
        val now = System.currentTimeMillis()
        val keysToRemove = pooledSessions.filter { (_, conn) ->
            val shouldEvict = now - conn.lastUsed > IDLE_TIMEOUT_MS && conn.activeBorrowCount.get() == 0
            if (!shouldEvict && now - conn.lastUsed > IDLE_TIMEOUT_MS) {
                Timber.d("SFTP [PLAYBACK] idle cleanup skipped - active=${conn.activeBorrowCount.get()}")
            }
            shouldEvict
        }.keys
        if (keysToRemove.isEmpty()) return

        cleanupScope.launch {
            synchronized(pooledSessions) {
                keysToRemove.forEach { key ->
                    // A borrow may have started between the scan above and this launch.
                    val stillIdle = pooledSessions[key]?.let { conn ->
                        System.currentTimeMillis() - conn.lastUsed > IDLE_TIMEOUT_MS &&
                            conn.activeBorrowCount.get() == 0
                    } == true
                    if (!stillIdle) return@forEach
                    pooledSessions.remove(key)?.let { pooled ->
                        try {
                            pooled.pooledChannels.forEach { try { it.channel.disconnect() } catch (_: Exception) {} }
                            pooled.session.disconnect()
                            Timber.d("SFTP closed idle session for ${forLog(key.host)}")
                        } catch (e: Exception) { Timber.w("SFTP error closing idle session: ${e.message}") }
                    }
                }
            }
        }
    }

    private fun ensurePeriodicSweepRunning() {
        if (sweepJob?.isActive == true) return
        synchronized(this) {
            if (sweepJob?.isActive == true) return
            sweepJob = cleanupScope.launch {
                while (isActive) {
                    delay(IDLE_TIMEOUT_MS)
                    Timber.d("SftpConnectionPool.periodicSweep: tick")
                    runCatching { cleanupIdleConnections() }
                        .onFailure { Timber.w(it, "SftpConnectionPool.periodicSweep: cleanup failed") }
                }
            }
        }
    }

    private fun stopPeriodicSweep() {
        synchronized(this) {
            sweepJob?.cancel()
            sweepJob = null
        }
    }

    internal fun isPeriodicSweepActive(): Boolean = sweepJob?.isActive == true

    internal fun startPeriodicSweepForTest() {
        ensurePeriodicSweepRunning()
    }

    internal fun stopPeriodicSweepForTest() {
        stopPeriodicSweep()
    }

    /**
     * S1651 test seam: replays the handshake outcome hooks the creation paths use, so the
     * pool-level cooldown and its recovery boundaries are provable without a live SSH server.
     */
    internal fun applyHandshakeOutcomeForTest(info: SftpClient.SftpConnectionInfo, failure: Throwable?) {
        if (failure != null) {
            connectionFailureCache.record(info, failure)
        } else {
            connectionFailureCache.clear(info)
        }
    }

    /** S1651 test seam: the pre-handshake guard both creation paths run under [creationLock]. */
    internal fun failFastIfRecentlyUnreachableForTest(info: SftpClient.SftpConnectionInfo) {
        failFastIfRecentlyUnreachable(info)
    }

    // ── Blocking path (ExoPlayer / PLAYBACK) ────────────────────────────────────────────────────

    @WorkerThread
    @Throws(IOException::class)
    fun getConnectionForExoPlayer(connectionInfo: SftpClient.SftpConnectionInfo): ExoPlayerConnection {
        val key = connectionInfo.sessionKey()
        try {
            connectionSemaphore.acquire()
            val pooled = getOrCreateSessionBlocking(key, connectionInfo)
            pooled.lastUsed = System.currentTimeMillis()

            // openChannelLock serializes session.openChannel() across both blocking and suspend callers
            pooled.openChannelLock.lock()
            try {
                val claimed = claimIdlePlaybackChannel(pooled.pooledChannels)
                if (claimed != null) {
                    return borrowPlayback(pooled, claimed.channel, "reuse", connectionInfo.host)
                }

                val playbackCount = pooled.pooledChannels.count { it.purpose == ChannelPurpose.PLAYBACK }
                if (playbackCount < MAX_PLAYBACK_CHANNELS) {
                    val ch = pooled.session.openChannel("sftp") as ChannelSftp
                    ch.connect(CONNECTION_TIMEOUT)
                    val opened = PooledChannel(ch, Mutex(), ChannelPurpose.PLAYBACK)
                    opened.playbackClaimed.set(true)
                    pooled.pooledChannels.add(opened)
                    Timber.d(
                        "SFTP [PLAYBACK] new channel (total=${pooled.pooledChannels.size}/$MAX_CHANNELS_PER_SESSION)"
                    )
                    return borrowPlayback(pooled, ch, "new channel", connectionInfo.host)
                }

                // S2319: this used to hand the first PLAYBACK channel to a second borrower. A JSch
                // ChannelSftp is one request/response queue over one stream, so the two readers
                // corrupted each other - stat() returned an empty "0:" status and the stream close
                // threw IndexOutOfBoundsException. Refusing is recoverable: ExoPlayer retries the
                // load against a slot the outgoing source has since released.
                refusePlaybackSharing(connectionInfo.host, playbackCount)
            } finally {
                pooled.openChannelLock.unlock()
            }
        } catch (e: InterruptedException) {
            // ExoPlayer's Loader.release() interrupts its worker thread; the semaphore acquire
            // then throws InterruptedException. This is orderly cancellation during player teardown,
            // not a connection failure - log at DEBUG, restore the interrupt flag, propagate as
            // InterruptedIOException so callers (SftpDataSource.read) can short-circuit instead of
            // retrying a doomed reconnect.
            connectionSemaphore.release()
            Thread.currentThread().interrupt()
            Timber.d("SFTP [PLAYBACK] acquire cancelled (player teardown) host=${forLog(connectionInfo.host)}")
            throw InterruptedIOException("SFTP connection acquire cancelled").apply { initCause(e) }
        } catch (e: Exception) {
            connectionSemaphore.release()
            Timber.e(e, "SFTP [PLAYBACK] failed to get connection for ${forLog(connectionInfo.host)}")
            throw IOException("Failed to establish SFTP connection: ${e.message}", e)
        }
    }

    /** Blocking (non-suspend) session lookup/creation for the ExoPlayer path. */
    private fun getOrCreateSessionBlocking(
        key: ConnectionKey,
        info: SftpClient.SftpConnectionInfo
    ): PooledConnection {
        ensurePeriodicSweepRunning()
        // S1296: the SSH handshake below can block for CONNECTION_TIMEOUT. Holding the shared
        // pooledSessions monitor across it froze every other host's lookup behind one dead server,
        // so only the map read/write stays on that monitor; creation is serialized per host.
        synchronized(creationLock(key)) {
            synchronized(pooledSessions) {
                val existing = pooledSessions[key]
                if (existing != null && existing.session.isConnected) return existing

                if (existing != null) {
                    try {
                        existing.pooledChannels.forEach { try { it.channel.disconnect() } catch (_: Exception) {} }
                        existing.session.disconnect()
                    } catch (e: Exception) { Timber.w("Error closing stale PLAYBACK session: ${e.message}") }
                    pooledSessions.remove(key)
                }
            }
            // S1651: PLAYBACK is the pool's second handshake site, so it shares the same cooldown -
            // otherwise a start-playback attempt still pays a full CONNECTION_TIMEOUT on a host
            // FILE_OPS has just proven unreachable.
            failFastIfRecentlyUnreachable(info)

            val jsch = JSch()
            applyIdentity(jsch, info, namePrefix = "exoplayer_key")
            val session = jsch.getSession(info.username, info.host, info.port)
            ExchangeTunnelProxy.attachIfTunnel(session, info.host, router = router, client = client)
            applyAuth(session, info)
            session.timeout = SOCKET_TIMEOUT
            // Keep-alive lets JSch's own thread detect a half-open socket and fail the session,
            // unblocking a parked ls without waiting on external invalidation. Conservative
            // interval/count keeps the cost negligible for healthy sessions.
            session.setServerAliveInterval(SERVER_ALIVE_INTERVAL_MS)
            session.setServerAliveCountMax(SERVER_ALIVE_COUNT_MAX)
            try {
                connectSession(session, info, onFirstUseHostKey)
            } catch (e: Exception) {
                connectionFailureCache.record(info, e)
                if (isConnectTransportFailure(e)) {
                    onTransportLost(info.host, info.port)
                }
                throw e
            }
            connectionFailureCache.clear(info)
            val pooled = PooledConnection(session = session, jsch = jsch)
            synchronized(pooledSessions) { pooledSessions[key] = pooled }
            Timber.d("SFTP [PLAYBACK] new unified session created - host=${forLog(info.host)}")
            return pooled
        }
    }

    /**
     * S2319: refuses a borrow rather than letting two readers share one channel. Kept out of
     * [getConnectionForExoPlayer] so that function stays within its throw budget.
     */
    private fun refusePlaybackSharing(host: String, playbackCount: Int): Nothing {
        Timber.w("SFTP [PLAYBACK] all $playbackCount slot(s) busy for ${forLog(host)} - refusing to share")
        throw IOException("All SFTP playback channels are busy")
    }

    /**
     * S2319: claims one PLAYBACK slot for an exclusive borrow, or returns null when every connected
     * slot is already streaming. Internal so the exclusivity contract is provable in a unit test -
     * the defect it fixes only reproduced against a live server during a track transition.
     */
    internal fun claimIdlePlaybackChannel(channels: List<PooledChannel>): PooledChannel? {
        for (pc in channels) {
            val free = pc.purpose == ChannelPurpose.PLAYBACK &&
                pc.channel.isConnected &&
                pc.playbackClaimed.compareAndSet(false, true)
            if (free) return pc
        }
        return null
    }

    /** S2319: hands a PLAYBACK slot back so the next borrower can claim it. */
    internal fun releasePlaybackClaim(channels: List<PooledChannel>, channel: ChannelSftp) {
        channels.firstOrNull { it.channel === channel }?.playbackClaimed?.set(false)
    }

    /** Register a PLAYBACK borrow so [releaseExoPlayerConnection] can always find its owner (S1296). */
    private fun borrowPlayback(
        pooled: PooledConnection,
        channel: ChannelSftp,
        how: String,
        host: String
    ): ExoPlayerConnection {
        pooled.activeBorrowCount.incrementAndGet()
        playbackOwners[channel] = pooled
        Timber.d("SFTP [PLAYBACK] acquired ($how) - active=${pooled.activeBorrowCount.get()} host=${forLog(host)}")
        return ExoPlayerConnection(pooled.session, channel)
    }

    fun releaseExoPlayerConnection(channel: ChannelSftp? = null, broken: Boolean = false) {
        // S1296: the borrow registry survives invalidateSession removing the entry from the map,
        // so the counter is always decremented and an orphaned session is actually disconnected -
        // the same deferred-disconnect contract withConnection's finally implements.
        val owner = channel?.let { ch ->
            playbackOwners[ch] ?: pooledSessions.values.find { p -> p.pooledChannels.any { it.channel == ch } }
        }
        if (owner == null) Timber.w("SFTP [PLAYBACK] release without a resolvable owner - no borrow decremented")

        // S2319: free the exclusivity claim first - until it is cleared the next track's open()
        // sees no idle slot and is refused, which would turn the shared-channel corruption into a
        // permanently unusable channel.
        if (channel != null && owner != null) releasePlaybackClaim(owner.pooledChannels, channel)

        // Decrement before eviction so channel can still be found in the pool
        val remaining = owner?.activeBorrowCount?.updateAndGet { maxOf(0, it - 1) }
        if (owner != null && remaining == 0) {
            channel?.let(playbackOwners::remove)
            if (!pooledSessions.containsValue(owner)) {
                Timber.d("SFTP [PLAYBACK] last borrower released an invalidated session - disconnecting")
                disconnectOrphan(owner)
            }
        }
        if (broken && channel != null) evictPlaybackChannel(channel)
        connectionSemaphore.release()
        cleanupIdleConnections()
    }

    private fun evictPlaybackChannel(channel: ChannelSftp) {
        playbackOwners.remove(channel)
        pooledSessions.values.forEach { pooled ->
            val target = pooled.pooledChannels.firstOrNull { it.channel == channel } ?: return@forEach
            // S2319: covers the borrow whose owner lookup missed - this scan walks every session,
            // so the claim is cleared even when releaseExoPlayerConnection could not resolve one.
            target.playbackClaimed.set(false)
            try { channel.disconnect() } catch (e: Exception) {
                Timber.w("SFTP [PLAYBACK] eviction disconnect: ${e.message}")
            }
            pooled.pooledChannels.remove(target)
            Timber.d("SFTP [PLAYBACK] evicted broken channel, ${pooled.pooledChannels.size} remaining")
            return
        }
        Timber.d("SFTP [PLAYBACK] eviction skipped - channel not in pool")
    }

    // ── InputStream (own-channel, not pooled) ────────────────────────────────────────────────────

    /**
     * The returned stream is a counted borrow of the pooled session and holds one
     * [connectionSemaphore] permit until it is closed, so idle cleanup and invalidation never
     * disconnect the session under a live stream and these channels stay inside the pool's bound.
     */
    suspend fun openInputStream(
        info: SftpClient.SftpConnectionInfo,
        remotePath: String
    ): Result<java.io.InputStream> = handingOffCloseable { handOff ->
        withContext(Dispatchers.IO) {
            val key = info.sessionKey()
            try {
                connectionSemaphore.acquire()
                var handedOff = false
                try {
                    val stream = openBorrowedStream(key, info, remotePath)
                    handedOff = true
                    Result.success(handOff.track(stream))
                } finally {
                    if (!handedOff) connectionSemaphore.release()
                    cleanupIdleConnections()
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "SFTP openInputStream failed: $remotePath")
                Result.failure(e)
            }
        }
    }

    private suspend fun openBorrowedStream(
        key: ConnectionKey,
        info: SftpClient.SftpConnectionInfo,
        remotePath: String
    ): java.io.InputStream {
        val first = borrowSession(key, info)
        val channel = try {
            openStreamChannel(first.session)
        } catch (e: com.jcraft.jsch.JSchException) {
            Timber.w(e, "SFTP channel connect failed, recreating session")
            null
        }
        if (channel != null) return streamOrRelease(first, channel, remotePath)
        // invalidateSession defers the disconnect while FILE_OPS/PLAYBACK borrowers hold it.
        invalidateSession(key)
        releaseBorrow(first)
        return streamOrRelease(borrowSession(key, info), channel = null, remotePath = remotePath)
    }

    /** Hands the borrow to the returned stream, or gives it back when the stream cannot be opened. */
    private fun streamOrRelease(
        pooled: PooledConnection,
        channel: ChannelSftp?,
        remotePath: String
    ): java.io.InputStream {
        var stream: java.io.InputStream? = null
        try {
            val open = channel ?: openStreamChannel(pooled.session)
            try {
                stream = BorrowedStream(open.get(remotePath), open, pooled)
            } finally {
                if (stream == null) open.disconnect()
            }
        } finally {
            if (stream == null) releaseBorrow(pooled)
        }
        return checkNotNull(stream)
    }

    private suspend fun borrowSession(key: ConnectionKey, info: SftpClient.SftpConnectionInfo): PooledConnection {
        val pooled = getOrCreateSession(key, info)
        pooled.activeBorrowCount.incrementAndGet()
        pooled.lastUsed = System.currentTimeMillis()
        return pooled
    }

    private fun releaseBorrow(pooled: PooledConnection) {
        val remaining = pooled.activeBorrowCount.decrementAndGet()
        if (remaining == 0 && !pooledSessions.containsValue(pooled)) disconnectOrphan(pooled)
    }

    private inner class BorrowedStream(
        stream: java.io.InputStream,
        private val channel: ChannelSftp,
        private val pooled: PooledConnection
    ) : java.io.FilterInputStream(stream) {
        private val closed = AtomicBoolean(false)

        @WorkerThread
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try { super.close() } finally {
                channel.disconnect()
                pooled.lastUsed = System.currentTimeMillis()
                releaseBorrow(pooled)
                connectionSemaphore.release()
            }
        }
    }

    // ── Disconnect all ───────────────────────────────────────────────────────────────────────────

    /** UI teardown preserves active borrowers; shutdown and network handover still force socket closure. */
    suspend fun disconnectAll(preserveActiveBorrowers: Boolean = false) = withContext(Dispatchers.IO) {
        connectionFailureCache.clearAll()
        synchronized(pooledSessions) {
            stopPeriodicSweep()
            val retired = pooledSessions.values.toList()
            // Remove before checking the count so a concurrent final release sees an orphan.
            pooledSessions.clear()
            retired.forEach { pooled ->
                if (preserveActiveBorrowers && pooled.activeBorrowCount.get() > 0) {
                    return@forEach
                }
                try {
                    pooled.pooledChannels.forEach { try { it.channel.disconnect() } catch (_: Exception) {} }
                    pooled.session.disconnect()
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Fire-and-forget force-reset for a network handover, reaching parity with
     * SmbConnectionManager.handleNetworkReconnect. Runs on the pool's own IO scope so the
     * ConnectivityManager callback thread is never blocked. Delegates to the unconditional
     * [disconnectAll] (socket close) - never the borrow-deferring [invalidate] - because a scan
     * parked in a blocking listing never reaches its finally until the socket is closed.
     */
    fun disconnectAllOnNetworkChange() {
        cleanupScope.launch { disconnectAll() }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────

    /** Thread-safe openChannel - serializes via [PooledConnection.openChannelLock] (Research #2). */
    private fun openChannelSafe(pooled: PooledConnection): ChannelSftp {
        pooled.openChannelLock.lock()
        return try {
            val ch = pooled.session.openChannel("sftp") as ChannelSftp
            ch.connect(CONNECTION_TIMEOUT)
            ch
        } finally {
            pooled.openChannelLock.unlock()
        }
    }

    private fun applyIdentity(jsch: JSch, info: SftpClient.SftpConnectionInfo, namePrefix: String) {
        if (info.privateKey != null) {
            val name = "${namePrefix}_${System.currentTimeMillis()}"
            if (info.passphrase != null) {
                jsch.addIdentity(name, info.privateKey.toByteArray(), null, info.passphrase.toByteArray())
            } else {
                jsch.addIdentity(name, info.privateKey.toByteArray(), null, null)
            }
        }
    }

    private fun applyAuth(session: Session, info: SftpClient.SftpConnectionInfo) {
        val strictHostKeyChecking = installPinnedHostKeyOrPermissive(session, info)
        val proof = info.rootProof
        if (proof != null) {
            // The only method a protected root accepts (SHARE-SESSION 1.2); no stored password is offered, so
            // the ordinary password login can never be mistaken for the proof. MaxAuthTries=1 keeps JSch from
            // repeating the same proof within one handshake and tripping the server's auth failure limit.
            session.userInfo = SftpRootProofUserInfo(proof, info.password)
            val config = java.util.Properties()
            config["StrictHostKeyChecking"] = strictHostKeyChecking
            config["PreferredAuthentications"] = "keyboard-interactive"
            config["MaxAuthTries"] = PROOF_MAX_AUTH_TRIES
            session.setConfig(config)
        } else if (info.privateKey != null) {
            if (info.passphrase != null) {
                session.userInfo = object : com.jcraft.jsch.UserInfo {
                    override fun getPassphrase(): String = info.passphrase
                    override fun getPassword(): String? = null
                    override fun promptPassword(message: String?): Boolean = false
                    override fun promptPassphrase(message: String?): Boolean = true
                    override fun promptYesNo(message: String?): Boolean = true
                    override fun showMessage(message: String?) {}
                }
            }
            val config = java.util.Properties()
            config["StrictHostKeyChecking"] = strictHostKeyChecking
            config["PreferredAuthentications"] = "publickey"
            session.setConfig(config)
        } else {
            session.setPassword(info.password)
            session.userInfo = object : com.jcraft.jsch.UserInfo {
                override fun getPassphrase(): String? = null
                override fun getPassword(): String = info.password
                override fun promptPassword(message: String?): Boolean = true
                override fun promptPassphrase(message: String?): Boolean = false
                override fun promptYesNo(message: String?): Boolean = true
                override fun showMessage(message: String?) {}
            }
            val config = java.util.Properties()
            config["StrictHostKeyChecking"] = strictHostKeyChecking
            config["PreferredAuthentications"] = "keyboard-interactive,password"
            session.setConfig(config)
        }
    }

    /**
     * S0046: when [info].expectedFingerprint is a parseable SHA256 fingerprint, install a pinned
     * host-key repository and return "yes" so JSch consults it and aborts on a CHANGED verdict
     * before auth. Returns the permissive "no" when no fingerprint is set, or when the configured
     * fingerprint is unparseable (logged at warn, no key bytes) so a release-time misconfiguration
     * degrades to the prior behaviour instead of crashing the connection.
     */
    private fun installPinnedHostKeyOrPermissive(session: Session, info: SftpClient.SftpConnectionInfo): String {
        val fingerprint = info.expectedFingerprint ?: return "no"
        val canonical = SshFingerprintNormalizer.canonical(fingerprint)
        if (canonical == null) {
            Timber.w("SFTP host-key pin ignored: unparseable fingerprint for host=${forLog(info.host)}")
            return "no"
        }
        session.setHostKeyRepository(PinnedHostKeyRepository(canonical))
        return "yes"
    }

    companion object {
        internal fun SftpClient.SftpConnectionInfo.sessionKey() =
            ConnectionKey(host, port, username, expectedFingerprint, rootProof)

        private const val CONNECTION_TIMEOUT = 10_000
        internal const val STREAM_CHANNEL_CONNECT_TIMEOUT_MS = CONNECTION_TIMEOUT
        internal const val SESSION_CONNECT_TIMEOUT_MS = CONNECTION_TIMEOUT
        private const val SOCKET_TIMEOUT = 30_000

        // SSH keep-alive: ~30 s (interval x countMax) to drop a dead transport, comfortably under
        // the SftpMediaScanner scan watchdog so this cleaner recovery fires first.
        private const val SERVER_ALIVE_INTERVAL_MS = 15_000
        private const val SERVER_ALIVE_COUNT_MAX = 2
        private const val MAX_CONCURRENT_CONNECTIONS = 15
        private const val MAX_CHANNELS_PER_SESSION = 5 // total across all purposes (Research #1)

        // S2319: two, because an ExoPlayer track transition opens the next source before it closes
        // the previous one - with a single slot the overlap forced both readers onto one channel.
        private const val MAX_PLAYBACK_CHANNELS = 2 // reserved for ExoPlayer streaming

        // S2319: three, so the two purposes still sum to MAX_CHANNELS_PER_SESSION. FILE_OPS work is
        // already serialized per channel by PooledChannel.mutex, so the slot it gives up costs
        // parallelism only, never correctness.
        private const val MAX_FILE_OPS_CHANNELS = 3 // for suspend file operations
        private const val IDLE_TIMEOUT_MS = 30_000L

        // SHARE-SESSION rule 8: one immediate attempt, then two backed-off ones (500 ms, 1 s).
        internal const val RECONNECT_ATTEMPTS = 3
        private const val RECONNECT_BASE_DELAY_MS = 500L
        private const val PROOF_MAX_AUTH_TRIES = "1"
        private const val MAX_AUTH_CAUSE_DEPTH = 8

        internal fun isRootProofAuthRefusal(failure: Throwable): Boolean {
            var current: Throwable? = failure
            var depth = 0
            while (current != null && depth < MAX_AUTH_CAUSE_DEPTH) {
                val msg = current.message.orEmpty()
                val isAuthJsch = current is JSchException && (
                    msg.startsWith("Auth", ignoreCase = true) ||
                        msg.contains("auth fail", ignoreCase = true) ||
                        msg.contains("auth cancel", ignoreCase = true) ||
                        msg.contains("userauth", ignoreCase = true) ||
                        msg.contains("authentication fail", ignoreCase = true) ||
                        msg.contains("too many authentication", ignoreCase = true)
                    )
                if (current is NetworkPinRefusedException ||
                    current is com.sza.fastmediasorter.data.network.exceptions.NetworkAuthRejectedException ||
                    isAuthJsch
                ) {
                    return true
                }
                val next = current.cause
                current = if (next === current) null else next
                depth++
            }
            return false
        }

        internal fun reconnectDelayMs(attempt: Int): Long =
            if (attempt <= 0) 0L else RECONNECT_BASE_DELAY_MS shl (attempt - 1)

        /** SHARE-SESSION rule 7: a credential, host-key or OS-permission verdict never heals on retry. */
        internal fun stopsReconnect(failure: Throwable): Boolean =
            when (NetworkErrorClassifier.classifySilently(failure)) {
                is NetworkAccessDeniedException,
                is NetworkHostKeyChangedException,
                is LocalNetworkPermissionDeniedException -> true
                else -> false
            }

        /**
         * Lowercase substrings of IOException messages that indicate a dead JSch transport
         * (silent TCP drop, half-open connection) rather than an SFTP-protocol error.
         * S0147: extend this list when new signals are confirmed in field logs or JSch source.
         *
         * Sources:
         *  - "inputstream is closed"  → Channel.getInputStream() when io.in == null (field-confirmed)
         *  - "channel is not opened"  → Channel.checkConnected() when _isConnected = false after drop
         *  - "broken pipe"            → java.net.SocketException from OS when writing to dead socket
         */
        internal val DEAD_TRANSPORT_MESSAGES = listOf(
            "inputstream is closed",
            "channel is not opened",
            "broken pipe"
        )

        /**
         * True iff [e] is a dead-transport IOException (silent TCP drop / stale pooled session
         * after a long scan). Shared with callers that run their own retry loops (e.g.
         * [SftpClient.downloadFile]) so a stale session is recovered by an immediate reconnect
         * instead of waiting out an exponential backoff (S0466).
         */
        internal fun isDeadTransport(e: Throwable?): Boolean {
            if (e !is IOException) return false
            val msg = e.message?.lowercase() ?: return false
            return DEAD_TRANSPORT_MESSAGES.any { msg.contains(it) }
        }
    }
}

/**
 * Connects [session] and keeps the host-key contract on both outcomes: a pin rejection becomes a
 * [HostKeyMismatchException] carrying both fingerprints (JSch itself reports only a message), and an
 * unpinned success hands the presented key to [onFirstUseHostKey] so the next connect is pinned.
 * Top-level to keep [SftpConnectionPool] under the detekt function ceiling.
 */
private fun connectSession(
    session: Session,
    info: SftpClient.SftpConnectionInfo,
    onFirstUseHostKey: (host: String, port: Int, fingerprint: String) -> Unit,
) {
    try {
        session.connect(SftpConnectionPool.SESSION_CONNECT_TIMEOUT_MS)
    } catch (e: JSchException) {
        throw connectFailure(session, info, e)
    }
    if (info.expectedFingerprint != null) return
    SshFingerprintNormalizer.fromBase64Key(session.hostKey?.key)
        ?.let { onFirstUseHostKey(info.host, info.port, it) }
}

/**
 * What a failed handshake means: a pin rejection is a [HostKeyMismatchException] carrying both fingerprints, the
 * failed authentication of a proof session is the owner's "locked" - the PIN is wrong or was changed - and
 * anything else stays the JSch failure it was.
 */
private fun connectFailure(
    session: Session,
    info: SftpClient.SftpConnectionInfo,
    failure: JSchException,
): Exception {
    val pinned = session.hostKeyRepository as? PinnedHostKeyRepository
    val offered = pinned?.offeredFingerprint
    return when {
        offered != null && pinned != null ->
            HostKeyMismatchException(expected = pinned.expectedCanonical, actual = offered)
        info.rootProof != null && SftpConnectionPool.isRootProofAuthRefusal(failure) ->
            NetworkPinRefusedException(failure)
        else -> failure
    }
}

/** The stream channel lives outside the pooled channel list; its borrow is counted instead. */
private fun openStreamChannel(session: Session): ChannelSftp {
    val channel = session.openChannel("sftp") as ChannelSftp
    try {
        channel.connect(SftpConnectionPool.STREAM_CHANNEL_CONNECT_TIMEOUT_MS)
    } catch (e: com.jcraft.jsch.JSchException) {
        channel.disconnect()
        throw e
    }
    return channel
}

/**
 * SHARE-SESSION rules 6 and 8: a bounded, backed-off reconnect. The first attempt is immediate, the
 * later ones wait [SftpConnectionPool.reconnectDelayMs]; an auth rejection or a host-key mismatch stops
 * the series at once (rule 7), since repeating either cannot succeed and only hammers the server.
 * Top-level to keep [SftpConnectionPool] under the detekt function ceiling.
 */
// A handshake fails as JSchException, IOException or HostKeyMismatchException (a RuntimeException),
// and every one of them must be classified by stopsReconnect rather than escape the bounded series.
@Suppress("TooGenericExceptionCaught")
private suspend fun <C> reconnectWithBackoff(
    cause: Exception,
    clearFailure: () -> Unit,
    connect: suspend () -> C,
): C {
    var last = cause
    for (attempt in 0 until SftpConnectionPool.RECONNECT_ATTEMPTS) {
        delay(SftpConnectionPool.reconnectDelayMs(attempt))
        clearFailure()
        try {
            return connect()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            last = e
            Timber.w("SFTP reconnect attempt ${attempt + 1}/${SftpConnectionPool.RECONNECT_ATTEMPTS}: ${e.message}")
            if (SftpConnectionPool.stopsReconnect(e)) break
        }
    }
    throw last
}

private fun isConnectTransportFailure(e: Throwable): Boolean {
    val classified = NetworkErrorClassifier.classifySilently(e)
    return classified is NetworkTimeoutException ||
        (classified is NetworkConnectionLostException && classified !is WifiRequiredException)
}
