package com.sza.fastmediasorter.ui.share

import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.domain.repository.AuthAccountDomain
import com.sza.fastmediasorter.domain.repository.AuthSessionRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.time.Instant

/**
 * S5281: pins the silent account pick - a record without its host's session cookie is never
 * handed to a download, because the standing-consent path (S5241) shows no window where the
 * person would notice a preview-only result.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReceiveShareViewModelTest {

    private lateinit var authSessionRepository: AuthSessionRepository
    private lateinit var viewModel: ReceiveShareViewModel

    @Before
    fun setUp() {
        authSessionRepository = mockk(relaxed = true)
        viewModel = ReceiveShareViewModel(
            authSessionRepository = authSessionRepository,
            settingsRepository = mockk<SettingsRepository>(relaxed = true),
            mediaCapabilities = mockk<MediaCapabilities>(relaxed = true),
            getDestinationsUseCase = mockk<GetDestinationsUseCase>(relaxed = true),
        )
    }

    @Test
    fun `silent pick skips the most recently used record when it holds no session cookie`() = runTest {
        val sessionless = account("@csrfonly", hasSessionCookie = false, lastUsedAt = RECENT)
        val sessionHolder = account("@signedin", hasSessionCookie = true, lastUsedAt = OLD)
        coEvery { authSessionRepository.listAccountsForHost(HOST) } returns listOf(sessionless, sessionHolder)

        val accountId = viewModel.accountIdForDownload(HOST)

        assertEquals(
            "the session holder must win over the more recently used session-less record",
            sessionHolder.accountId,
            accountId,
        )
    }

    @Test
    fun `silent pick returns null when every record holds no session cookie`() = runTest {
        val sessionless = account("@csrfonly", hasSessionCookie = false, lastUsedAt = RECENT)
        coEvery { authSessionRepository.listAccountsForHost(HOST) } returns listOf(sessionless)

        val accountId = viewModel.accountIdForDownload(HOST)

        assertNull("no record can sign a download in, so no account is handed to the worker", accountId)
    }

    private fun account(
        accountId: String,
        hasSessionCookie: Boolean,
        lastUsedAt: Instant,
    ): AuthAccountDomain =
        AuthAccountDomain(
            host = HOST,
            accountId = accountId,
            displayName = accountId,
            cookieCount = 1,
            savedAt = lastUsedAt,
            lastUsedAt = lastUsedAt,
            isDismissed = false,
            hasSessionCookie = hasSessionCookie,
        )

    private companion object {
        const val HOST = "instagram.com"
        val RECENT: Instant = Instant.parse("2026-12-06T10:00:00Z")
        val OLD: Instant = Instant.parse("2026-12-01T10:00:00Z")
    }
}
