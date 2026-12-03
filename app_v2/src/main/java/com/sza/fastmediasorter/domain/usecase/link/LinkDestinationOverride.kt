package com.sza.fastmediasorter.domain.usecase.link

import com.sza.fastmediasorter.domain.model.AppSettings
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * S5122: the destination the person confirmed for one download run. It replaces the configured
 * `linkAutoDownloadResourceId` for that run only and is never written back to the settings.
 * A null [resourceId] means Downloads; running without this element means "use the configured one".
 *
 * Carried in the coroutine context so that it is scoped to exactly the run that was confirmed:
 * the coordinator is shared, and a field on it would leak one download's choice into another.
 */
data class LinkDestinationOverride(val resourceId: Long?) : AbstractCoroutineContextElement(Key) {

    companion object Key : CoroutineContext.Key<LinkDestinationOverride> {
        private const val DOWNLOADS = -1L

        fun decode(encoded: Long): LinkDestinationOverride =
            LinkDestinationOverride(encoded.takeIf { it != DOWNLOADS })
    }

    /** Single-long form for WorkManager data and notification intents, which cannot carry a nullable. */
    fun encode(): Long = resourceId ?: DOWNLOADS
}

/** These settings as the current run must see them. */
suspend fun AppSettings.forCurrentRun(): AppSettings {
    val override = coroutineContext[LinkDestinationOverride] ?: return this
    return copy(linkAutoDownloadResourceId = override.resourceId)
}
