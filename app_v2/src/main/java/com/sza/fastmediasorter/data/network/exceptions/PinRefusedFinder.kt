package com.sza.fastmediasorter.data.network.exceptions

/**
 * Walks an exception cause chain for a [NetworkPinRefusedException] so wrapped transport,
 * scanner, or transfer failures still report a PIN refusal instead of an unreachable host.
 */
object PinRefusedFinder {

    fun find(throwable: Throwable?): NetworkPinRefusedException? {
        var current = throwable
        var depth = 0
        while (current != null && depth < MAX_CHAIN_DEPTH) {
            if (current is NetworkPinRefusedException) return current
            val next = current.cause
            current = if (next === current) null else next
            depth++
        }
        return null
    }

    fun isPinRefused(throwable: Throwable?): Boolean = find(throwable) != null

    private const val MAX_CHAIN_DEPTH = 12
}
