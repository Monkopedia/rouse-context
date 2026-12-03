package com.rousecontext.app.state

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.rousecontext.integrations.external.ExternalProviderRecord
import com.rousecontext.integrations.external.ExternalProviderRecordStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.externalProviderDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "external_providers")

/**
 * Persists the third-party providers the user enabled (#850) as one JSON list
 * in Preferences DataStore. The records hold no secrets: package name,
 * integration id, display name, the pinned signing-certificate digest, the
 * pause reason and the client-name choice.
 */
class DataStoreExternalProviderRecordStore(private val context: Context) :
    ExternalProviderRecordStore {

    private val dataStore get() = context.externalProviderDataStore

    override val records: Flow<List<ExternalProviderRecord>> =
        dataStore.data.map { ExternalProviderRecord.decodeList(it[KEY]) }

    override suspend fun update(
        transform: (List<ExternalProviderRecord>) -> List<ExternalProviderRecord>
    ) {
        dataStore.edit { prefs ->
            prefs[KEY] = ExternalProviderRecord.encodeList(
                transform(ExternalProviderRecord.decodeList(prefs[KEY]))
            )
        }
    }

    private companion object {
        val KEY = stringPreferencesKey("records")
    }
}
