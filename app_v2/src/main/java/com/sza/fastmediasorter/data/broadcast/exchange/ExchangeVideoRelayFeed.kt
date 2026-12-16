package com.sza.fastmediasorter.data.broadcast.exchange

import android.os.SystemClock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** One relay upload chunk (DEVICE-EXCHANGE 7.6): MPEG-TS packets, joinable when they open with an IDR. */
class ExchangeRelayChunk(val payload: ByteArray, val joinable: Boolean)

/**
 * The hand-over between the video encoder session, which lives in the broadcasting flavors, and the relay upload:
 * the session publishes its MPEG-TS [header] and chunks here, [ExchangeRelayUploader] reads them. The session
 * muxes only while [isWanted], so a broadcast nobody relays costs no copy of its frames.
 */
@Singleton
class ExchangeVideoRelayFeed internal constructor(
    private val clock: () -> Long,
) {

    @Inject
    constructor() : this(SystemClock::elapsedRealtime)

    private val mutableHeader = MutableStateFlow<ByteArray?>(null)
    val header: StateFlow<ByteArray?> = mutableHeader.asStateFlow()

    // Dropping the oldest keeps the encoder callback from ever blocking; the relay resumes at the next keyframe.
    private val mutableChunks = MutableSharedFlow<ExchangeRelayChunk>(
        extraBufferCapacity = BUFFERED_CHUNKS,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val chunks: SharedFlow<ExchangeRelayChunk> = mutableChunks.asSharedFlow()

    private val keyframeLock = Any()
    private var onKeyframeRequest: (() -> Unit)? = null
    private var hasRequestedKeyframe = false
    private var lastKeyframeRequestMs = 0L

    val isWanted: Boolean get() = mutableChunks.subscriptionCount.value > 0

    fun open(header: ByteArray, onKeyframeRequest: (() -> Unit)? = null) {
        synchronized(keyframeLock) {
            this.onKeyframeRequest = onKeyframeRequest
            hasRequestedKeyframe = false
            lastKeyframeRequestMs = 0L
        }
        mutableHeader.value = header
    }

    fun close() {
        synchronized(keyframeLock) {
            onKeyframeRequest = null
            hasRequestedKeyframe = false
            lastKeyframeRequestMs = 0L
        }
        mutableHeader.value = null
    }

    /**
     * LIVE-BROADCAST 1.11 item AC/I: asks the active video encoder for one sync frame across LAN, tunnel, and relay
     * attaches under a shared [KEYFRAME_COOLDOWN_MS] window.
     */
    fun requestKeyframe(): Boolean {
        val requester = synchronized(keyframeLock) {
            val callback = onKeyframeRequest
            val now = clock()
            val ready = callback != null &&
                (!hasRequestedKeyframe || now - lastKeyframeRequestMs >= KEYFRAME_COOLDOWN_MS)
            if (ready) {
                hasRequestedKeyframe = true
                lastKeyframeRequestMs = now
                callback
            } else {
                null
            }
        }
        requester?.let { runCatching(it) }
        return requester != null
    }

    fun offer(chunk: ExchangeRelayChunk) {
        mutableChunks.tryEmit(chunk)
    }

    internal companion object {
        const val BUFFERED_CHUNKS = 256
        const val KEYFRAME_COOLDOWN_MS = 250L
    }
}
