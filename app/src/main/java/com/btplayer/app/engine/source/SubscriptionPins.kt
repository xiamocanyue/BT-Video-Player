package com.btplayer.app.engine.source

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal interface SubscriptionPins {
    val values: Flow<Map<String, String>>
    suspend fun set(key: String, expected: String?, value: String): Boolean
}

private val Context.subscriptionPinStore by preferencesDataStore("source_subscription_pins")

internal class DataStoreSubscriptionPins(context: Context) : SubscriptionPins {
    private val store = context.applicationContext.subscriptionPinStore
    override val values = store.data.map { prefs ->
        prefs.asMap().mapNotNull { (key, value) -> (value as? String)?.let { key.name to it } }.toMap()
    }

    override suspend fun set(key: String, expected: String?, value: String): Boolean {
        val pref = stringPreferencesKey(key)
        var applied = false
        store.edit { prefs ->
            if (prefs[pref] == expected) {
                prefs[pref] = value
                applied = true
            }
        }
        return applied
    }
}
