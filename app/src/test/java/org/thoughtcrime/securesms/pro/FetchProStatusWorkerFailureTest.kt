package org.thoughtcrime.securesms.pro

import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import network.loki.messenger.libsession_util.pro.ProResponseStatus
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.TextSecurePreferences
import org.thoughtcrime.securesms.api.error.UnhandledStatusCodeException
import org.thoughtcrime.securesms.api.server.ServerApiExecutor
import org.thoughtcrime.securesms.auth.LoggedInState
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.pro.api.ProApiError
import org.thoughtcrime.securesms.pro.api.ProApiResponse
import org.thoughtcrime.securesms.pro.api.ProErrorCode
import org.thoughtcrime.securesms.pro.api.ProResponseParseException
import org.thoughtcrime.securesms.pro.db.ProDatabase
import org.thoughtcrime.securesms.util.MockLoggingRule
import java.io.IOException
import java.time.Instant

/**
 * How [FetchProStatusWorker] ends a fetch that fails: a request that got no answer is retried once,
 * and everything else fails the work, which Pro settings shows as its error with a Retry.
 *
 * Scope: the worker's result for one run. The 10 s backoff before the retry, and the settings screen's
 * reading of the work state, are WorkManager's and are not covered here.
 */
class FetchProStatusWorkerFailureTest {
    @get:Rule
    val mockLoggingRule = MockLoggingRule()

    private val now = Instant.parse("2026-12-18T00:00:00Z")
    private val serverApiExecutor = mockk<ServerApiExecutor>()
    private val proDatabase = mockk<ProDatabase>(relaxed = true)

    @Test
    fun `a fetch with no answer is retried on its first run`() = runTest {
        failWith(IOException("connection reset"))

        assertEquals(ListenableWorker.Result.retry(), worker(runAttemptCount = 0).doWork())
    }

    @Test
    fun `an HTTP error status in place of a Pro response is retried on its first run`() = runTest {
        failWith(UnhandledStatusCodeException(code = 502, origin = "https://pro.invalid", bodyText = null))

        assertEquals(ListenableWorker.Result.retry(), worker(runAttemptCount = 0).doWork())
    }

    @Test
    fun `a fetch with no answer on the retry fails`() = runTest {
        failWith(IOException("connection reset"))

        assertEquals(ListenableWorker.Result.failure(), worker(runAttemptCount = 1).doWork())
    }

    @Test
    fun `an error envelope fails on the first run`() = runTest {
        answerWith(ProApiError(ProResponseStatus.Error, ProErrorCode.INTERNAL_ERROR, "diagnostic"))

        assertEquals(ListenableWorker.Result.failure(), worker(runAttemptCount = 0).doWork())
    }

    @Test
    fun `a fail envelope fails on the first run`() = runTest {
        answerWith(ProApiError(ProResponseStatus.Fail, ProErrorCode.STALE_REQUEST, "diagnostic"))

        assertEquals(ListenableWorker.Result.failure(), worker(runAttemptCount = 0).doWork())
    }

    @Test
    fun `an unparseable body fails on the first run`() = runTest {
        failWith(ProResponseParseException(IllegalStateException("bad json")))

        assertEquals(ListenableWorker.Result.failure(), worker(runAttemptCount = 0).doWork())
    }

    @Test
    fun `each run stamps its attempt, the retry included`() = runTest {
        failWith(IOException("connection reset"))

        worker(runAttemptCount = 0).doWork()
        worker(runAttemptCount = 1).doWork()

        verify(exactly = 2) { proDatabase.setProStatusLastAttemptAt(now) }
    }

    private fun failWith(e: Exception) {
        coEvery { serverApiExecutor.send(any(), any()) } throws e
    }

    private fun answerWith(error: ProApiError) {
        // The worker reads nothing from a failure's parsed body, so a placeholder stands in for it.
        coEvery { serverApiExecutor.send(any(), any()) } returns ProApiResponse.Failure(error, parsed = Unit)
    }

    private fun worker(runAttemptCount: Int) = FetchProStatusWorker(
        context = mockk(relaxed = true),
        params = mockk<WorkerParameters>(relaxed = true) {
            every { this@mockk.runAttemptCount } returns runAttemptCount
        },
        proBackendConfig = {
            mockk<ProBackendConfig> {
                every { url } returns "https://pro.invalid".toHttpUrl()
                every { x25519PubKeyHex } returns "00".repeat(32)
            }
        },
        serverApiExecutor = serverApiExecutor,
        getProStatusApiFactory = mockk(relaxed = true),
        proDatabase = proDatabase,
        loginStateRepository = mockk<LoginStateRepository> {
            every { peekLoginState() } returns mockk<LoggedInState> {
                every { seeded } returns mockk<LoggedInState.Seeded> {
                    every { proMasterPrivateKey } returns ByteArray(64)
                }
            }
        },
        snodeClock = mockk<SnodeClock> { every { currentTime() } returns now },
        configFactory = mockk(relaxed = true),
        prefs = mockk<TextSecurePreferences> { every { forcePostPro() } returns true },
    )
}
