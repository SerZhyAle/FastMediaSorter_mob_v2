package com.sza.fastmediasorter.ui.share

import androidx.lifecycle.ViewModel
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringCodec
import com.sza.fastmediasorter.domain.repository.AuthAccountDomain
import com.sza.fastmediasorter.domain.repository.AuthSessionRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.ui.share.helpers.LinkDestinationOption
import com.sza.fastmediasorter.ui.share.helpers.LinkDestinationOptions
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.time.Instant
import javax.inject.Inject

/**
 * S1329: the auth-offer decisions the share target used to make by calling the repository from the
 * Activity. Each function is named for the question the host is actually asking, so the host never
 * holds the repository and never re-implements the "newest usable account" rule three times over.
 *
 * The host wraps several of these calls in its own `runCatching`; that stays where it is, because the
 * recovery it chooses differs per site (skip the offer, fall back to no account, treat as not dismissed).
 */
@HiltViewModel
class ReceiveShareViewModel @Inject constructor(
    private val authSessionRepository: AuthSessionRepository,
    private val settingsRepository: SettingsRepository,
    private val mediaCapabilities: MediaCapabilities,
    private val getDestinationsUseCase: GetDestinationsUseCase,
) : ViewModel() {

    /**
     * Whether a shared text is an exchange server string, which belongs to the sign-in form instead of the
     * download or save paths. Recognised by content (DEVICE-EXCHANGE 5.5); a build without network sources
     * declares no sign-in screen.
     */
    fun opensExchangeSignIn(text: String?): Boolean =
        mediaCapabilities.supportsLocalNetworkSources &&
            text != null &&
            ExchangeConnectionStringCodec.looksLikeConnectionString(text)

    /** True when the user chose "don't ask again" for this host. */
    suspend fun isHostDismissed(host: String): Boolean =
        authSessionRepository.isDismissedForHost(host)

    /** Records the "don't ask again" choice, so the escalation path stops offering for this host. */
    suspend fun dismissHost(host: String) = authSessionRepository.markDismissed(host)

    /**
     * The account whose name the offer dialog should carry: most recently used, not dismissed, and
     * holding cookies. Null means no such record, and the dialog falls back to its generic wording.
     */
    suspend fun namedAccountForOffer(host: String): AuthAccountDomain? =
        authSessionRepository.listAccountsForHost(host)
            .filter { !it.isDismissed && it.cookieCount > 0 }
            .maxByOrNull { it.lastUsedAt ?: Instant.MIN }

    /**
     * The account id a download should run under: most recently used, not dismissed, and holding the
     * host's session cookie (S4876) - a record without it cannot sign a download in, and the silent
     * path (S5241) shows no window where the person would notice.
     */
    suspend fun accountIdForDownload(host: String): String? {
        Timber.d("S5281: silent account pick host=%s", host)
        return authSessionRepository.listAccountsForHost(host)
            .filter { !it.isDismissed && it.hasSessionCookie }
            .maxByOrNull { it.lastUsedAt ?: Instant.MIN }
            ?.accountId
    }

    /** True when any non-dismissed account exists, which is what "already signed in" means here. */
    suspend fun hasUsableAccount(host: String): Boolean =
        authSessionRepository.listAccountsForHost(host).any { !it.isDismissed }

    /** Whether a shared link is offered for download rather than saved as a text file. */
    suspend fun isLinkAutoDownloadEnabled(): Boolean =
        settingsRepository.getSettings().first().linkAutoDownloadEnabled

    /** Whether the person gave standing consent, so a received link is fetched with no confirmation. */
    suspend fun isLinkDownloadWithoutAskingEnabled(): Boolean =
        settingsRepository.getSettings().first().linkDownloadWithoutAsking

    /** S5122: the destinations the consent dialog offers, preselecting the configured one if it still exists. */
    suspend fun linkDestinationOptions(): LinkDestinationOptions {
        val destinations = getDestinationsUseCase().first().map { LinkDestinationOption(it.id, it.name) }
        val configured = settingsRepository.getSettings().first().linkAutoDownloadResourceId
        return LinkDestinationOptions(
            destinations = destinations,
            preselectedId = configured?.takeIf { id -> destinations.any { it.resourceId == id } },
        )
    }
}
