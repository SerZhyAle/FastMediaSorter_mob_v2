package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Ref-counted, per-device shared control stream pool used when neither [SftpServerTunnelManager]
 * nor [ExchangeReceiverControlStreams] currently holds a persistent control stream (DEVICE-EXCHANGE
 * 1.53 item JS). Concurrent callers for the same `(account entry, deviceId)` share one authenticated
 * stream serialized by [ExchangeControlRequestGate] and send `bye` only when the last user exits.
 */
internal class ExchangeOnDemandControlPool(
    private val ioDispatcher: CoroutineDispatcher,
    private val onUnsolicited: (DeviceExchangeAccountEntry, DeviceExchangeEnvelope) -> Unit = { _, _ -> },
) {
    private val deviceLocks = ConcurrentHashMap<String, Mutex>()
    private val active = ConcurrentHashMap<String, SharedSession>()

    fun lookup(identity: String, deviceId: String? = null): LiveControlLookup {
        val direct = deviceId?.takeIf { it.isNotBlank() }?.let { active[it] }
        val shared = direct ?: active.values.firstOrNull { it.entry.identity == identity }
        return if (shared != null && !shared.gate.isClosed) {
            LiveControlLookup.Live(shared.gate)
        } else {
            LiveControlLookup.None
        }
    }

    suspend fun <T> withSharedSession(
        entry: DeviceExchangeAccountEntry,
        persistentLookup: suspend () -> LiveControlLookup,
        openSession: suspend () -> DeviceExchangeSession,
        block: suspend (LiveControlStream) -> T,
    ): T {
        val key = keyFor(entry.identity, entry.deviceId)
        val lock = deviceLocks.computeIfAbsent(key) { Mutex() }
        val acquired = acquire(key, lock, entry, persistentLookup, openSession)
        return when (acquired) {
            is Acquired.Persistent -> block(acquired.stream)
            is Acquired.Shared -> try {
                block(acquired.session.gate)
            } finally {
                withContext(NonCancellable) {
                    release(lock, acquired.session)
                }
            }
        }
    }

    /**
     * Closes any active on-demand stream matching [identity] or [deviceId] without sending `bye`
     * so an incoming persistent tunnel or receiver stream takes over the server presence cleanly.
     */
    suspend fun yieldForPersistent(identity: String, deviceId: String?) {
        val keys = collectMatchingKeys(identity, deviceId)
        for (key in keys) {
            val lock = deviceLocks.computeIfAbsent(key) { Mutex() }
            val removed = lock.withLock {
                active.remove(key)?.also { it.yielded = true }
            }
            if (removed != null) {
                removed.gate.close()
                removed.readerScope.cancel()
                closeQuietly(removed.session)
            }
        }
    }

    private suspend fun acquire(
        key: String,
        lock: Mutex,
        entry: DeviceExchangeAccountEntry,
        persistentLookup: suspend () -> LiveControlLookup,
        openSession: suspend () -> DeviceExchangeSession,
    ): Acquired = lock.withLock {
        when (val persistent = persistentLookup()) {
            is LiveControlLookup.Live -> Acquired.Persistent(persistent.stream)
            LiveControlLookup.Connecting ->
                throw IOException("exchange control stream is connecting; deferring request")
            LiveControlLookup.None -> {
                val existing = active[key]?.takeUnless { it.gate.isClosed || it.yielded }
                val shared = existing ?: openAndRegister(key, entry, openSession)
                shared.refCount++
                Acquired.Shared(shared)
            }
        }
    }

    private suspend fun openAndRegister(
        key: String,
        entry: DeviceExchangeAccountEntry,
        openSession: suspend () -> DeviceExchangeSession,
    ): SharedSession {
        val session = openSession()
        val gate = ExchangeControlRequestGate(session)
        val readerScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        val shared = SharedSession(key, entry, session, gate, readerScope)
        active[key] = shared
        readerScope.launch { readLoop(shared) }
        return shared
    }

    private fun readLoop(shared: SharedSession) {
        try {
            var envelope = shared.session.receive()
            while (envelope != null) {
                if (envelope.type == DeviceExchangeEnvelope.TYPE_SESSION_REPLACED) {
                    Timber.i("ExchangeOnDemandControlPool: session replaced by another copy")
                    break
                }
                if (!shared.gate.onEnvelope(envelope)) {
                    onUnsolicited(shared.entry, envelope)
                }
                envelope = shared.session.receive()
            }
        } catch (e: IOException) {
            if (!shared.yielded && !shared.gate.isClosed) {
                Timber.i(e, "ExchangeOnDemandControlPool: control stream ended")
            }
        } finally {
            active.remove(shared.key, shared)
            shared.gate.close()
            closeQuietly(shared.session)
        }
    }

    private suspend fun release(lock: Mutex, shared: SharedSession) {
        val shouldClose = lock.withLock {
            shared.refCount = (shared.refCount - 1).coerceAtLeast(0)
            if (shared.refCount == 0 && active.remove(shared.key, shared)) {
                !shared.yielded && !shared.gate.isClosed
            } else {
                null
            }
        } ?: return
        if (shouldClose) {
            sendByeQuietly(shared.session)
        }
        shared.gate.close()
        shared.readerScope.cancel()
        closeQuietly(shared.session)
    }

    private fun collectMatchingKeys(identity: String, deviceId: String?): List<String> {
        val matches = linkedSetOf<String>()
        deviceId?.takeIf { it.isNotBlank() }?.let { matches += it }
        active.forEach { (key, shared) ->
            if (shared.entry.identity == identity || (deviceId != null && shared.entry.deviceId == deviceId)) {
                matches += key
            }
        }
        return matches.toList()
    }

    private fun sendByeQuietly(session: DeviceExchangeSession) {
        try {
            session.send(BYE)
        } catch (e: IOException) {
            Timber.d(e, "ExchangeOnDemandControlPool: bye write failed")
        }
    }

    private fun closeQuietly(session: DeviceExchangeSession) {
        try {
            session.close()
        } catch (e: IOException) {
            Timber.d(e, "ExchangeOnDemandControlPool: session close failed")
        }
    }

    private sealed interface Acquired {
        data class Persistent(val stream: LiveControlStream) : Acquired
        data class Shared(val session: SharedSession) : Acquired
    }

    private class SharedSession(
        val key: String,
        val entry: DeviceExchangeAccountEntry,
        val session: DeviceExchangeSession,
        val gate: ExchangeControlRequestGate,
        val readerScope: CoroutineScope,
    ) {
        var refCount: Int = 0

        @Volatile
        var yielded: Boolean = false
    }

    private companion object {
        val BYE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BYE)

        fun keyFor(identity: String, deviceId: String?): String =
            deviceId?.takeIf { it.isNotBlank() } ?: identity
    }
}
