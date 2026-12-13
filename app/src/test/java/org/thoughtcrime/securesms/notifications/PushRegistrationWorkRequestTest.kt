package org.thoughtcrime.securesms.notifications

import androidx.work.NetworkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class PushRegistrationWorkRequestTest {
    @Test
    @Config(sdk = [34])
    fun `an immediate run is expedited on Android 12 and later`() {
        val spec = pushRegistrationWorkRequest(delay = null).workSpec

        assertTrue(spec.expedited)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
    }

    @Test
    @Config(sdk = [28])
    fun `an immediate run is not expedited before Android 12`() {
        val spec = pushRegistrationWorkRequest(delay = null).workSpec

        assertFalse(spec.expedited)
        assertEquals(0L, spec.initialDelay)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
    }

    @Test
    @Config(sdk = [34])
    fun `a delayed run is never expedited`() {
        val spec = pushRegistrationWorkRequest(delay = Duration.ofMinutes(5)).workSpec

        assertFalse(spec.expedited)
        assertEquals(Duration.ofMinutes(5).toMillis(), spec.initialDelay)
    }
}
