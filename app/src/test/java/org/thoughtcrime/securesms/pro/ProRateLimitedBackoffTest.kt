package org.thoughtcrime.securesms.pro

import org.junit.Assert.assertEquals
import org.junit.Test
import org.thoughtcrime.securesms.pro.ProProofGenerationWorker.Companion.rateLimitedWait
import java.time.Duration

/**
 * [ProProofGenerationWorker.rateLimitedWait], the wait before a proof request is made again after
 * consecutive `rate_limited` refusals.
 */
class ProRateLimitedBackoffTest {

    @Test
    fun `the waits step through 60, 60, 300 and 600 seconds`() {
        assertEquals(
            listOf(60L, 60L, 300L, 600L).map(Duration::ofSeconds),
            (0..3).map(::rateLimitedWait),
        )
    }

    @Test
    fun `every refusal after the fourth waits an hour`() {
        for (step in 4..50) {
            assertEquals(Duration.ofSeconds(3600), rateLimitedWait(step))
        }
    }

    @Test
    fun `a step past any bound still waits an hour`() {
        assertEquals(Duration.ofSeconds(3600), rateLimitedWait(Int.MAX_VALUE))
    }

    @Test
    fun `a negative step is treated as the first`() {
        assertEquals(Duration.ofSeconds(60), rateLimitedWait(-1))
    }
}
