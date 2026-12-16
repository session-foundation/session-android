package org.thoughtcrime.securesms.preferences

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.preferences.SettingsViewModel.Companion.animatedAvatarAllowed

/**
 * An animated display picture is saved with Pro access or while the plan reads active, so a subscriber
 * whose proof has not arrived yet is not refused. Only an account with neither is shown the CTA.
 */
class AnimatedAvatarGateTest {

    @Test
    fun `before Pro launches an animated picture is allowed`() {
        assertTrue(animatedAvatarAllowed(postPro = false, hasProAccess = false, planActive = false))
    }

    @Test
    fun `a plan that reads active without Pro access is allowed`() {
        assertTrue(animatedAvatarAllowed(postPro = true, hasProAccess = false, planActive = true))
    }

    @Test
    fun `Pro access is allowed whatever the plan reads`() {
        assertTrue(animatedAvatarAllowed(postPro = true, hasProAccess = true, planActive = false))
        assertTrue(animatedAvatarAllowed(postPro = true, hasProAccess = true, planActive = true))
    }

    @Test
    fun `neither Pro access nor an active plan is refused`() {
        assertFalse(animatedAvatarAllowed(postPro = true, hasProAccess = false, planActive = false))
    }
}
