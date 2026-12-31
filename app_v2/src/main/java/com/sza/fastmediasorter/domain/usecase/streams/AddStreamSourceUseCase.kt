package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.streams.catalog.StreamMediaKindClassifier
import java.util.UUID
import javax.inject.Inject

class AddStreamSourceUseCase @Inject constructor(
    private val repository: StreamSourceRepository,
    private val classifier: StreamMediaKindClassifier,
    private val statsSink: StatsSink,
) {
    /**
     * S2813: [sourceDeviceId] names the device that broadcasts this address, when one named itself.
     * Defaulted so every existing caller - manual entry, playlist and catalog import - keeps inserting
     * rows that belong to no device, which is what they are.
     *
     * S4289: [mediaKind] is the kind a caller knows better than the url does (a broadcast states its mode);
     * null or an unrecognised value keeps the url classification.
     *
     * S4606: [category] is the free-text list label a user typed for this channel; stored trimmed, blank
     * is null. Defaulted so playlist and broadcast imports, which have none to offer, are unchanged.
     */
    suspend operator fun invoke(
        url: String,
        title: String?,
        sourceDeviceId: String? = null,
        broadcastEndpoints: String? = null,
        mediaKind: String? = null,
        category: String? = null,
    ): AddResult {
        val trimmedUrl = url.trim()
        val rejection = rejectionFor(trimmedUrl)
        if (rejection != null) return rejection

        val resolvedTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: deriveTitle(trimmedUrl)
        val entity = StreamSourceEntity(
            id = UUID.randomUUID().toString(),
            url = trimmedUrl,
            title = resolvedTitle,
            mediaKind = classifier.resolve(mediaKind.orEmpty(), trimmedUrl),
            sourceOrigin = "MANUAL",
            // New manual items take the default order; pin-to-top handles promotion afterwards.
            sortIndex = 0,
            addedAt = System.currentTimeMillis(),
            sourceDeviceId = sourceDeviceId?.trim()?.takeIf { it.isNotEmpty() },
            broadcastEndpoints = broadcastEndpoints,
            category = category?.trim()?.takeIf { it.isNotEmpty() },
        )
        repository.add(entity)
        statsSink.record(StatsEvent.StreamAdded)
        return AddResult.Success(entity)
    }

    /**
     * S1147: a row already owning this url collides with the unique index_stream_sources_url, and
     * dao.upsert only resolves conflicts on the primary key - the raw insert would crash with an
     * unhandled SQLiteConstraintException. Reject as Duplicate up front (mirrors the S1145 edit path).
     */
    private suspend fun rejectionFor(trimmedUrl: String): AddResult? = when {
        !classifier.isSupportedScheme(trimmedUrl) -> AddResult.InvalidUrl
        repository.getByUrl(trimmedUrl) != null -> AddResult.Duplicate
        else -> null
    }

    private fun deriveTitle(url: String): String {
        val afterScheme = url.substringAfter("://", url)
        val host = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        return host.takeIf { it.isNotEmpty() } ?: url
    }

    sealed interface AddResult {
        /** S4886: carries the inserted row so the streams screen can tell whether its filter hides it. */
        data class Success(val source: StreamSourceEntity) : AddResult
        data object InvalidUrl : AddResult

        /** S1147: url already belongs to an existing row (unique index_stream_sources_url collision). */
        data object Duplicate : AddResult
    }
}
