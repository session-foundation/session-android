package org.thoughtcrime.securesms.pro

import network.loki.messenger.libsession_util.pro.ProResponseStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.pro.FetchProStatusWorker.Companion.isBackendAnswer
import org.thoughtcrime.securesms.pro.api.ProApiError
import org.thoughtcrime.securesms.pro.api.ProApiFailureException
import org.thoughtcrime.securesms.pro.api.ProApiResponse
import org.thoughtcrime.securesms.pro.api.ProErrorCode
import org.thoughtcrime.securesms.pro.api.ProResponseParseException
import org.thoughtcrime.securesms.pro.api.successOrThrow
import java.io.IOException

/**
 * Which `get_pro_status` failures end the fetch work instead of retrying it.
 *
 * Scope: the classification only. That the worker turns it into `Result.failure()`, and that the
 * settings screen then shows its error with a Retry, needs WorkManager and is not covered here.
 */
class ProStatusFetchFailureTest {

    private fun failureEnvelope(status: ProResponseStatus, code: String?): Throwable =
        runCatching {
            ProApiResponse.Failure(ProApiError(status, code, "diagnostic"), parsed = Unit).successOrThrow()
        }.exceptionOrNull()!!

    @Test
    fun `a fail envelope is a backend answer`() {
        assertTrue(isBackendAnswer(failureEnvelope(ProResponseStatus.Fail, ProErrorCode.STALE_REQUEST)))
    }

    @Test
    fun `an error envelope is a backend answer`() {
        assertTrue(isBackendAnswer(failureEnvelope(ProResponseStatus.Error, ProErrorCode.INTERNAL_ERROR)))
    }

    @Test
    fun `an envelope with no error code is a backend answer`() {
        assertTrue(isBackendAnswer(failureEnvelope(ProResponseStatus.Fail, null)))
    }

    @Test
    fun `an unparseable body is a backend answer`() {
        assertTrue(isBackendAnswer(ProResponseParseException(IllegalStateException("bad json"))))
    }

    @Test
    fun `a backend answer wrapped by a caller is still recognised`() {
        val wrapped = RuntimeException("outer", ProApiFailureException(
            ProApiError(ProResponseStatus.Fail, ProErrorCode.BAD_SIGNATURE, null)
        ))
        assertTrue(isBackendAnswer(wrapped))
    }

    @Test
    fun `a transport failure is not a backend answer`() {
        // The negative control: without it the tests above pass against a function returning true.
        assertFalse(isBackendAnswer(IOException("connection reset")))
        assertFalse(isBackendAnswer(RuntimeException("path build failed")))
    }
}
