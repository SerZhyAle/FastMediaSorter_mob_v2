package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.model.WearSystemInfoSection
import com.sza.fastmediasorter.wear.domain.systeminfo.WearSystemInfoContributor
import com.sza.fastmediasorter.wear.util.warnUnlessCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

/**
 * Per-contributor collection budget (SYSTEM-INFO-REPORT 0.1 rule 2.1.3): matches the 3 s Data
 * Layer budget so a hung contributor drops only its own sections rather than holding the screen.
 */
internal const val DEFAULT_WEAR_CONTRIBUTOR_TIMEOUT_MS = 3_000L

/**
 * Assembles what the watch can say about itself by asking each contributor for its own sections.
 *
 * Runs off the main thread because the watch is stricter than the phone about battery and about a frame
 * it cannot draw. The contributors arrive as a multibound `Set`, which has no iteration order, so the
 * report is sorted by [WearSystemInfoContributor.order] - the order is observable behaviour and a test
 * asserts it.
 */
class GatherWearSystemInfoUseCase internal constructor(
    private val contributors: Set<WearSystemInfoContributor>,
    private val contributorTimeoutMs: Long
) {

    @Inject constructor(
        contributors: Set<@JvmSuppressWildcards WearSystemInfoContributor>
    ) : this(
        contributors = contributors,
        contributorTimeoutMs = DEFAULT_WEAR_CONTRIBUTOR_TIMEOUT_MS
    )

    suspend operator fun invoke(): List<WearSystemInfoSection> = withContext(Dispatchers.IO) {
        contributors
            .sortedBy { contributor -> contributor.order }
            .flatMap { contributor -> sectionsOf(contributor) }
            .filter { section -> section.fields.isNotEmpty() || section.emptyReasonRes != null }
    }

    /**
     * A contributor is expected to swallow its own failures, but the report is opened when something
     * already looks wrong - so one that throws or hangs anyway costs its own sections and not the
     * whole screen.
     */
    private suspend fun sectionsOf(contributor: WearSystemInfoContributor): List<WearSystemInfoSection> =
        runCatching {
            val sections = withTimeoutOrNull(contributorTimeoutMs) { contributor.sections() }
            if (sections == null) {
                Timber.w(
                    "System info: %s timed out after %d ms",
                    contributor::class.java.simpleName,
                    contributorTimeoutMs
                )
            }
            sections.orEmpty()
        }.onFailure { error ->
            error.warnUnlessCancellation("System info: %s failed", contributor::class.java.simpleName)
        }.getOrDefault(emptyList())
}
