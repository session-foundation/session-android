package org.thoughtcrime.securesms.onboarding

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.session.libsession.utilities.Address
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.APP_REVIEW_SENT_MESSAGE_THRESHOLD
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.HAS_VIEWED_SEED
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.RECOVERY_BANNER_SENT_COUNT
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.SENT_MESSAGE_THRESHOLD
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.countSentMessageForRecoveryBanner
import org.thoughtcrime.securesms.util.MockLoggingRule

class RecoveryBannerSentCountTest {
    @get:Rule
    val mockLoggingRule = MockLoggingRule()

    private val prefs = InMemoryPreferences()

    // These are lazy because parsing an address can log, and the logger is only replaced once the
    // rule above has run, which is after the test class is constructed.
    private val contact by lazy { Address.fromSerialized("05" + "aa".repeat(32)) }
    private val group by lazy { Address.fromSerialized("03" + "bb".repeat(32)) }
    private val blindedContact by lazy {
        Address.fromSerialized(
            Address.CommunityBlindedId.URI_PREFIX + "15" + "cc".repeat(32) + "?server=https%3A%2F%2Fopen.example"
        )
    }
    private val community = Address.Community(serverUrl = "https://open.example", room = "main")

    @Test
    fun `messages outside communities are counted`() {
        prefs.countSentMessageForRecoveryBanner(contact)
        prefs.countSentMessageForRecoveryBanner(group)
        prefs.countSentMessageForRecoveryBanner(blindedContact)

        assertEquals(3, prefs[RECOVERY_BANNER_SENT_COUNT])
    }

    @Test
    fun `community messages are not counted`() {
        prefs.countSentMessageForRecoveryBanner(community)

        assertEquals(0, prefs[RECOVERY_BANNER_SENT_COUNT])
    }

    @Test
    fun `messages are still counted after the banner has been earned`() {
        prefs[HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER] = true

        prefs.countSentMessageForRecoveryBanner(contact)

        assertEquals(1, prefs[RECOVERY_BANNER_SENT_COUNT])
    }

    @Test
    fun `counting carries on from a count stopped at the banner's threshold`() {
        prefs[RECOVERY_BANNER_SENT_COUNT] = SENT_MESSAGE_THRESHOLD
        prefs[HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER] = true

        prefs.countSentMessageForRecoveryBanner(contact)

        assertEquals(SENT_MESSAGE_THRESHOLD + 1, prefs[RECOVERY_BANNER_SENT_COUNT])
    }

    @Test
    fun `messages are still counted after the recovery password has been viewed`() {
        prefs[HAS_VIEWED_SEED] = true

        prefs.countSentMessageForRecoveryBanner(contact)

        assertEquals(1, prefs[RECOVERY_BANNER_SENT_COUNT])
    }

    @Test
    fun `counting stops at the app review threshold`() {
        repeat(APP_REVIEW_SENT_MESSAGE_THRESHOLD + 2) { prefs.countSentMessageForRecoveryBanner(contact) }

        assertEquals(APP_REVIEW_SENT_MESSAGE_THRESHOLD, prefs[RECOVERY_BANNER_SENT_COUNT])
    }
}
