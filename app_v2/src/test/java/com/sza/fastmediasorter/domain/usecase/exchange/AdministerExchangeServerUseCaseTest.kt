package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.core.network.ExchangeNetworkEvidenceReader
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAdminReplyException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAdminSession
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAdminSessionLapsedException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeWireException
import com.sza.fastmediasorter.data.repository.ExchangeServerAdminRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeAdminOutcome
import com.sza.fastmediasorter.domain.model.ExchangeAdminReplyCode
import com.sza.fastmediasorter.domain.model.ExchangeAdminSignIn
import com.sza.fastmediasorter.domain.model.ExchangeAdminStatus
import com.sza.fastmediasorter.domain.model.ExchangeCheckEvidence
import com.sza.fastmediasorter.domain.model.ExchangeCheckStep
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class AdministerExchangeServerUseCaseTest {
    private val repository = mockk<ExchangeServerAdminRepository>()
    private val network = mockk<ExchangeNetworkEvidenceReader> {
        every { read(any()) } returns ExchangeCheckEvidence()
    }
    private val useCase = AdministerExchangeServerUseCase(repository, DiagnoseExchangeFailureUseCase(network))
    private val session = mockk<DeviceExchangeAdminSession>()
    private val entry = DeviceExchangeAccountEntry("server.example", PORT, "operator", "device", null)

    @Test
    fun `sign in preserves each contract refusal`() = runTest {
        val reasons = mapOf(
            "admin-disabled" to ExchangeMessage.ADMIN_DISABLED,
            "bad-credentials" to ExchangeMessage.BAD_CREDENTIALS_ADMIN,
            "rate-limited" to ExchangeMessage.RATE_LIMITED,
            "capacity" to ExchangeMessage.CAPACITY,
            "tls-required" to ExchangeMessage.TLS_REQUIRED,
        )
        for ((reason, message) in reasons) {
            coEvery { repository.signIn(entry, any()) } throws DeviceExchangeRefusedException(reason)
            val outcome = useCase.signIn(entry, charArrayOf()) as ExchangeAdminSignIn.Refused
            assertEquals(message, outcome.diagnosis.message)
        }
    }

    @Test
    fun `wire failure offers unanswered diagnosis at sign in and during operations`() = runTest {
        coEvery { repository.signIn(entry, any()) } throws DeviceExchangeWireException("missing frame")
        coEvery { repository.status(session) } throws DeviceExchangeWireException("missing frame")
        val signIn = useCase.signIn(entry, charArrayOf()) as ExchangeAdminSignIn.Refused
        val operation = useCase.status(session, entry.host) as ExchangeAdminOutcome.Unreachable
        assertEquals(ExchangeMessage.UNANSWERED, signIn.diagnosis.message)
        assertEquals(ExchangeMessage.UNANSWERED, operation.diagnosis.message)
        assertEquals(ExchangeCheckStep.OPERATOR, signIn.diagnosis.steps.first())
        assertEquals(true, ExchangeCheckStep.SERVER_INTERNET in signIn.diagnosis.steps)
        assertEquals(false, ExchangeCheckStep.PC_ASLEEP in signIn.diagnosis.steps)
        assertEquals(signIn.diagnosis.steps, operation.diagnosis.steps)
    }

    @Test
    fun `reply failure maps known and unknown codes`() = runTest {
        val codes = mapOf(
            "exists" to ExchangeAdminReplyCode.EXISTS,
            "future" to ExchangeAdminReplyCode.INTERNAL,
        )
        for ((code, expected) in codes) {
            coEvery { repository.status(session) } throws DeviceExchangeAdminReplyException(code)
            assertEquals(ExchangeAdminOutcome.Failed(expected), useCase.status(session, entry.host))
        }
    }

    @Test
    fun `expired session requires sign in again`() = runTest {
        coEvery { repository.status(session) } throws DeviceExchangeAdminSessionLapsedException()
        assertSame(ExchangeAdminOutcome.Lapsed, useCase.status(session, entry.host))
    }

    @Test
    fun `io failure uses the existing diagnosis ladder`() = runTest {
        val failure = IOException("socket closed")
        coEvery { repository.status(session) } throws failure
        val expected = DiagnoseExchangeFailureUseCase(network).fromCause(failure, entry.host)
        assertEquals(ExchangeAdminOutcome.Unreachable(expected), useCase.status(session, entry.host))
    }

    @Test
    fun `status without a version names the cached one`() = runTest {
        coEvery { repository.status(session) } returns statusReply(version = null)
        val outcome = useCase.status(session, entry.host, "26.12.1") as ExchangeAdminOutcome.Done
        assertEquals("26.12.1", outcome.value.version)
    }

    @Test
    fun `the version a status reply names wins over the cached one`() = runTest {
        coEvery { repository.status(session) } returns statusReply(version = "26.12.2")
        val outcome = useCase.status(session, entry.host, "26.12.1") as ExchangeAdminOutcome.Done
        assertEquals("26.12.2", outcome.value.version)
    }

    private fun statusReply(version: String?) = ExchangeAdminStatus(
        accounts = 1,
        maxAccounts = 10,
        devices = 1,
        online = 1,
        resources = 0,
        broadcasts = 0,
        tombstones = 0,
        clipboards = 0,
        clipboardBytes = 0L,
        version = version,
        keepAwakeActive = false,
        keepAwake = false,
        logRetentionDays = 31,
        sealed = true,
    )

    @Test
    fun `successful sign in returns the owned session`() = runTest {
        coEvery { repository.signIn(entry, any()) } returns session
        assertEquals(ExchangeAdminSignIn.SignedIn(session), useCase.signIn(entry, charArrayOf()))
    }

    @Test
    fun `cancellation escapes sign in and operations`() = runTest {
        val cancellation = CancellationException("screen closed")
        coEvery { repository.signIn(entry, any()) } throws cancellation
        coEvery { repository.status(session) } throws cancellation
        try {
            useCase.signIn(entry, charArrayOf())
            fail("sign in swallowed cancellation")
        } catch (caught: CancellationException) {
            assertSame(cancellation, caught)
        }
        try {
            useCase.status(session, entry.host)
            fail("operation swallowed cancellation")
        } catch (caught: CancellationException) {
            assertSame(cancellation, caught)
        }
    }

    private companion object {
        const val PORT = 8443
    }
}
