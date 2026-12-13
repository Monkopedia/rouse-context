package com.rousecontext.notifications

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore

/**
 * Context-scoped DataStore that backs every [NotificationIdCounter] family
 * (one int key each). Split into its own file so the [preferencesDataStore]
 * delegate's singleton-per-name contract is obvious and the DataStore file
 * name (`per_tool_call_counter`, kept from #331 so the existing sequence
 * survives) is easy to locate.
 */
private val Context.perToolCallCounterDataStore: DataStore<Preferences>
    by preferencesDataStore(name = "per_tool_call_counter")

/**
 * Production factory for [NotificationIdCounter], bound to the DataStore file
 * named `per_tool_call_counter.preferences_pb` under the app's files dir.
 */
fun NotificationIdCounter.Companion.create(
    context: Context,
    keyName: String = NotificationIdCounter.PER_TOOL_CALL_KEY
): NotificationIdCounter = NotificationIdCounter(context.perToolCallCounterDataStore, keyName)
