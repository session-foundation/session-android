package org.thoughtcrime.securesms.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.thoughtcrime.securesms.preferences.PreferenceKey
import org.thoughtcrime.securesms.preferences.PreferenceStorage

/**
 * A [PreferenceStorage] in memory. JSON values are stored encoded and decoded on every read, as the shared
 * preferences implementation does, so what survives a "restart" is what the serializer can carry.
 */
class InMemoryPreferenceStorage : PreferenceStorage {
    private val values = mutableMapOf<String, Any?>()

    @Suppress("UNCHECKED_CAST")
    override fun <T> set(key: PreferenceKey<T>, value: T) = synchronized(values) {
        values[key.name] = when (val strategy = key.strategy) {
            is PreferenceKey.Strategy.Json<*> ->
                value?.let { Json.encodeToString(strategy.serializer as KSerializer<Any?>, it) }
            else -> value
        }
    }

    override fun remove(key: PreferenceKey<*>) {
        synchronized(values) { values.remove(key.name) }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> get(key: PreferenceKey<T>): T = synchronized(values) {
        val stored = values[key.name]
        when (val strategy = key.strategy) {
            is PreferenceKey.Strategy.Json<*> -> (stored as String?)?.let { Json.decodeFromString(strategy.serializer, it) }
            is PreferenceKey.Strategy.PrimitiveBoolean -> stored ?: strategy.defaultValue
            is PreferenceKey.Strategy.PrimitiveInt -> stored ?: strategy.defaultValue
            is PreferenceKey.Strategy.PrimitiveLong -> stored ?: strategy.defaultValue
            is PreferenceKey.Strategy.PrimitiveFloat -> stored ?: strategy.defaultValue
            is PreferenceKey.Strategy.PrimitiveString -> stored ?: strategy.defaultValue
            is PreferenceKey.Strategy.Enum<*> -> stored ?: strategy.defaultValue
            is PreferenceKey.Strategy.Bytes -> stored
        } as T
    }

    override fun changes(): Flow<PreferenceKey<*>> = emptyFlow()

    override fun <T> watch(scope: CoroutineScope, key: PreferenceKey<T>): StateFlow<T> =
        throw UnsupportedOperationException()
}
