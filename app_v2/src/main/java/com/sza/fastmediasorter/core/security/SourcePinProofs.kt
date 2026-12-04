package com.sza.fastmediasorter.core.security

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Single-use proofs that a source's PIN was already entered in this process.
 *
 * Browse and the player are exported, so an Intent extra alone proves nothing: any application can write
 * one. A proof is a random value this process issued, bound to one source and gone after its first use,
 * so a replayed Intent (recents, a pinned shortcut) asks for the PIN again.
 */
object SourcePinProofs {

    const val EXTRA_PROOF = "source_pin_proof"

    private val issued = ConcurrentHashMap<String, Long>()

    fun issue(resourceId: Long): String {
        val proof = UUID.randomUUID().toString()
        issued[proof] = resourceId
        return proof
    }

    /** True once for a proof issued for [resourceId]; the proof is spent even when the source differs. */
    fun redeem(proof: String?, resourceId: Long): Boolean =
        proof != null && issued.remove(proof) == resourceId
}

/** A screen that can vouch for the source it is showing when it opens another screen on that source. */
interface SourcePinProofHost {

    /** A fresh proof for [resourceId], or null when this screen has not been let into that source. */
    fun sourcePinProofFor(resourceId: Long): String?
}
