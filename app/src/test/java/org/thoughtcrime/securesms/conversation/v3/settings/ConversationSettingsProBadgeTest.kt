package org.thoughtcrime.securesms.conversation.v3.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.conversation.v3.settings.ConversationSettingsViewModel.Companion.proBadgeClickable

/**
 * In a one-to-one conversation the header's Pro badge opens a CTA only while our plan does not read
 * active, so a subscriber whose proof has not arrived yet is not offered the plan they hold.
 */
class ConversationSettingsProBadgeTest {

    @Test
    fun `a one-to-one badge is inert while our plan reads active`() {
        assertFalse(proBadgeClickable(showProBadge = true, is1on1 = true, planActive = true))
    }

    @Test
    fun `a one-to-one badge opens the CTA while our plan does not read active`() {
        assertTrue(proBadgeClickable(showProBadge = true, is1on1 = true, planActive = false))
    }

    @Test
    fun `a group badge opens its CTA whatever our plan reads`() {
        assertTrue(proBadgeClickable(showProBadge = true, is1on1 = false, planActive = true))
        assertTrue(proBadgeClickable(showProBadge = true, is1on1 = false, planActive = false))
    }

    @Test
    fun `a hidden badge is never clickable`() {
        assertFalse(proBadgeClickable(showProBadge = false, is1on1 = true, planActive = false))
        assertFalse(proBadgeClickable(showProBadge = false, is1on1 = false, planActive = false))
    }
}
