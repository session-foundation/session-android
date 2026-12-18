package org.thoughtcrime.securesms.pro

import network.loki.messenger.libsession_util.pro.ProResponseStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.pro.api.ProApiError
import org.thoughtcrime.securesms.pro.api.ProErrorCode

/**
 * Which Pro backend answers the proof worker retries rather than ending on, per the wire document's
 * `error_code` vocabulary.
 *
 * Scope: [ProApiError.isRetryable] only. The not-entitled slugs are handled ahead of it by the proof
 * worker, and are listed here only to pin that this predicate does not claim them.
 */
class ProApiErrorRetryTest {

    private fun fail(code: String?) = ProApiError(ProResponseStatus.Fail, code, "diagnostic")

    @Test
    fun `a backend fault is retryable whatever its slug`() {
        assertTrue(ProApiError(ProResponseStatus.Error, ProErrorCode.INTERNAL_ERROR, null).isRetryable)
        assertTrue(ProApiError(ProResponseStatus.Error, null, null).isRetryable)
    }

    @Test
    fun `a stale request is retryable`() {
        assertTrue(fail(ProErrorCode.STALE_REQUEST).isRetryable)
    }

    @Test
    fun `a rate limit is retryable`() {
        // The entitlement is intact, so the proof is kept and the request is made again later.
        assertTrue(fail(ProErrorCode.RATE_LIMITED).isRetryable)
    }

    @Test
    fun `a rejected request is not retryable`() {
        assertFalse(fail(ProErrorCode.INVALID_REQUEST).isRetryable)
        assertFalse(fail(ProErrorCode.BAD_SIGNATURE).isRetryable)
    }

    @Test
    fun `the not-entitled slugs are not retryable`() {
        assertFalse(fail(ProErrorCode.SUBSCRIPTION_EXPIRED).isRetryable)
        assertFalse(fail(ProErrorCode.NOT_SUBSCRIBED).isRetryable)
        assertFalse(fail(ProErrorCode.REVOKED).isRetryable)
    }

    @Test
    fun `an unrecognised fail slug is not retryable`() {
        // The vocabulary is open, and an unknown `fail` falls back to status-level handling.
        assertFalse(fail("some_future_slug").isRetryable)
        assertFalse(fail(null).isRetryable)
    }
}
