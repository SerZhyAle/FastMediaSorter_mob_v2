package com.sza.fastmediasorter.ui.player.helpers

import android.net.Uri
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.OffloadOffer
import com.sza.fastmediasorter.domain.model.PrefetchPlan
import com.sza.fastmediasorter.domain.model.StreamViabilityState
import com.sza.fastmediasorter.domain.usecase.StreamOffloadUseCase
import com.sza.fastmediasorter.domain.usecase.StreamOffloadUseCase.SourceProtocol

/**
 * Decides whether a network video can be streamed at its bitrate and builds the offload offer.
 *
 * The plan it computes is a verdict for the offer only: it is never handed to buffering, because
 * for SMB without a measurement the formula yields far smaller buffers than the current defaults.
 */
class StreamOffloadOfferManager(
    private val prefetchPolicyManager: PrefetchPolicyManager,
    private val streamOffloadUseCase: StreamOffloadUseCase
) {

    data class Evaluation(val plan: PrefetchPlan, val offer: OffloadOffer) {
        val isViable: Boolean get() = plan.viability != StreamViabilityState.NOT_VIABLE
    }

    /**
     * Null when the file is not a network video, or when no speed was ever measured for its
     * resource: without a measurement the formula cannot reach the non-viable threshold.
     */
    fun evaluate(file: MediaFile, resource: MediaResource?, credentialsId: String?): Evaluation? {
        val protocol = protocolOf(file.path)?.takeIf { file.type == MediaType.VIDEO }
        val speedKey = speedKeyOf(file.path)
        val speedMbps = (speedKey?.let { prefetchPolicyManager.lastMeasuredSpeedMbps(it) } ?: resource?.readSpeedMbps)
            ?.takeIf { it > 0.0 }
        if (protocol == null || speedMbps == null) return null
        return build(file, protocol, speedKey, speedMbps, credentialsId)
    }

    private fun build(
        file: MediaFile,
        protocol: SourceProtocol,
        speedKey: String?,
        speedMbps: Double,
        credentialsId: String?
    ): Evaluation {
        val bitrateKbps = bitrateKbpsOf(file)
        val durationSec = file.duration?.takeIf { it > 0 }?.div(MS_PER_SEC)
        val plan = prefetchPolicyManager.computePlanWithDefaults(
            uri = Uri.parse(file.path),
            bitrateKbps = bitrateKbps,
            fileDurationSec = durationSec,
            currentPositionSec = 0L,
            speedMbps = speedMbps
        )
        val request = StreamOffloadUseCase.OffloadRequest(
            originalUri = file.path,
            filename = file.name,
            sizeBytes = file.size,
            resourceKey = speedKey ?: file.path.substringBeforeLast('/'),
            sourceProtocol = protocol,
            credentialsId = credentialsId
        )
        val offer = OffloadOffer(
            fileSizeBytes = file.size,
            speedMbps = speedMbps,
            requiredMbps = bitrateKbps?.let { it / KBPS_PER_MBPS },
            estDownloadSec = streamOffloadUseCase.estimateDownloadSec(file.size, speedMbps),
            freeStorageBytes = streamOffloadUseCase.freeStorageBytes(),
            hasEnoughSpace = streamOffloadUseCase.hasFreeSpace(file.size),
            destinationLabel = file.name,
            request = request
        )
        return Evaluation(plan, offer)
    }

    private fun bitrateKbpsOf(file: MediaFile): Int? {
        val trackKbps = file.videoBitrate?.takeIf { it > 0 }?.let { it / BITS_PER_KBIT }
        val durationMs = file.duration?.takeIf { it > 0 && file.size > 0 }
        // Average bitrate from size and length: the scanner rarely knows the track bitrate.
        return trackKbps ?: durationMs?.let { (file.size * BITS_PER_BYTE * MS_PER_SEC / it / BITS_PER_KBIT).toInt() }
    }

    private fun protocolOf(path: String): SourceProtocol? = when {
        path.startsWith("smb://") -> SourceProtocol.SMB
        path.startsWith("sftp://") -> SourceProtocol.SFTP
        path.startsWith("ftp://") -> SourceProtocol.FTP
        path.startsWith("cloud://") -> SourceProtocol.CLOUD
        else -> null
    }

    /** Same key forms the speed test stores under: `<scheme>://host:port`, or `cloud://<provider>`. */
    private fun speedKeyOf(path: String): String? =
        if (path.startsWith("cloud://")) {
            "cloud://" + path.removePrefix("cloud://").substringBefore('/')
        } else {
            com.sza.fastmediasorter.core.network.extractNetworkResourceKey(path)
        }

    private companion object {
        const val MS_PER_SEC = 1000L
        const val BITS_PER_BYTE = 8L
        const val BITS_PER_KBIT = 1000
        const val KBPS_PER_MBPS = 1000.0
    }
}
