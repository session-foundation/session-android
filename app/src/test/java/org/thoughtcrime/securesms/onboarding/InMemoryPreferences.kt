package org.thoughtcrime.securesms.onboarding

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.thoughtcrime.securesms.preferences.PreferenceKey
import org.thoughtcrime.securesms.preferences.PreferenceStorage

/**
 * A [PreferenceStorage] that keeps boolean and integer preferences in memory, for tests of the sent
 * message count.
 */
internal class InMemoryPreferences : PreferenceStorage {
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
