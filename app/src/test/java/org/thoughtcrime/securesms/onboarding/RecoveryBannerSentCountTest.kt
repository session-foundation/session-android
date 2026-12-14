package org.thoughtcrime.securesms.onboarding

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.session.libsession.utilities.Address
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.HAS_VIEWED_SEED
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.RECOVERY_BANNER_SENT_COUNT
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.SENT_MESSAGE_THRESHOLD
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.countSentMessageForRecoveryBanner
import org.thoughtcrime.securesms.preferences.PreferenceKey
import org.thoughtcrime.securesms.preferences.PreferenceStorage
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
    fun `nothing is counted once the banner has been earned`() {
        prefs[HAS_SENT_ENOUGH_FOR_RECOVERY_BANNER] = true

        prefs.countSentMessageForRecoveryBanner(contact)

        assertEquals(0, prefs[RECOVERY_BANNER_SENT_COUNT])
    }

    @Test
    fun `messages are still counted after the recovery password has been viewed`() {
        prefs[HAS_VIEWED_SEED] = true

        prefs.countSentMessageForRecoveryBanner(contact)

        assertEquals(1, prefs[RECOVERY_BANNER_SENT_COUNT])
    }

    @Test
    fun `counting stops at the threshold`() {
        repeat(SENT_MESSAGE_THRESHOLD + 2) { prefs.countSentMessageForRecoveryBanner(contact) }

        assertEquals(SENT_MESSAGE_THRESHOLD, prefs[RECOVERY_BANNER_SENT_COUNT])
    }

    private class InMemoryPreferences : PreferenceStorage {
        private val values = mutableMapOf<String, Any?>()

        override fun <T> set(key: PreferenceKey<T>, value: T) {
            values[key.name] = value
        }

        override fun remove(key: PreferenceKey<*>) {
            values.remove(key.name)
        }

        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: PreferenceKey<T>): T {
            if (key.name in values) return values[key.name] as T
            return when (val strategy = key.strategy) {
                is PreferenceKey.Strategy.PrimitiveBoolean -> strategy.defaultValue
                is PreferenceKey.Strategy.PrimitiveInt -> strategy.defaultValue
                else -> throw UnsupportedOperationException()
            } as T
        }

        override fun changes(): Flow<PreferenceKey<*>> = emptyFlow()

        override fun <T> watch(scope: CoroutineScope, key: PreferenceKey<T>): StateFlow<T> =
            throw UnsupportedOperationException()
    }
}
