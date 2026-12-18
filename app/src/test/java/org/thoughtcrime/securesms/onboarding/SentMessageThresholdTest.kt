package org.thoughtcrime.securesms.onboarding

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.Answers
import org.mockito.kotlin.mock
import org.session.libsession.utilities.Address
import org.thoughtcrime.securesms.database.MmsSmsDatabase
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.APP_REVIEW_SENT_MESSAGE_THRESHOLD
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.SENT_MESSAGE_THRESHOLD
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.countSentMessageForRecoveryBanner
import org.thoughtcrime.securesms.util.MockLoggingRule

class SentMessageThresholdTest {
    @get:Rule
    val mockLoggingRule = MockLoggingRule()

    private val prefs = InMemoryPreferences()

    // A deep-stubbed database answers every query with an empty cursor, so the database holds no
    // sent messages and only the kept count can reach a threshold.
    private val threshold = SentMessageThreshold(
        prefStorage = prefs,
        mmsSmsDatabase = mock<MmsSmsDatabase>(defaultAnswer = Answers.RETURNS_DEEP_STUBS),
    )

    // This is lazy because parsing an address can log, and the logger is only replaced once the rule
    // above has run, which is after the test class is constructed.
    private val contact by lazy { Address.fromSerialized("05" + "aa".repeat(32)) }

    @Test
    fun `the app review threshold is reached by messages counted as they are sent`() {
        repeat(APP_REVIEW_SENT_MESSAGE_THRESHOLD) { prefs.countSentMessageForRecoveryBanner(contact) }

        assertTrue(threshold.hasSentAtLeast(APP_REVIEW_SENT_MESSAGE_THRESHOLD))
    }

    @Test
    fun `the app review threshold is not reached one message short`() {
        repeat(APP_REVIEW_SENT_MESSAGE_THRESHOLD - 1) { prefs.countSentMessageForRecoveryBanner(contact) }

        assertFalse(threshold.hasSentAtLeast(APP_REVIEW_SENT_MESSAGE_THRESHOLD))
    }

    @Test
    fun `the app review threshold is reached after the banner has been earned`() {
        repeat(SENT_MESSAGE_THRESHOLD) { prefs.countSentMessageForRecoveryBanner(contact) }
        assertTrue(threshold.isReached())

        repeat(APP_REVIEW_SENT_MESSAGE_THRESHOLD - SENT_MESSAGE_THRESHOLD) {
            prefs.countSentMessageForRecoveryBanner(contact)
        }

        assertTrue(threshold.hasSentAtLeast(APP_REVIEW_SENT_MESSAGE_THRESHOLD))
    }

    @Test
    fun `the banner's threshold is still reached at its own count`() {
        repeat(SENT_MESSAGE_THRESHOLD - 1) { prefs.countSentMessageForRecoveryBanner(contact) }
        assertFalse(threshold.isReached())

        prefs.countSentMessageForRecoveryBanner(contact)

        assertTrue(threshold.isReached())
    }
}
