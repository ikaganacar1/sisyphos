package net.sisyphos.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** App settings on DataStore (Task 5): the last endpoint, "Sürekli bağlı", notification toggles, device name. */
class Settings(private val store: DataStore<Preferences>) {
    /** The endpoint that worked last (A8); the selector decides what the string means. */
    val lastEndpoint: Flow<String?> = store.data.map { it[LAST_ENDPOINT] }
    val keepConnected: Flow<Boolean> = store.data.map { it[KEEP_CONNECTED] ?: false }
    val alertNotifications: Flow<Boolean> = store.data.map { it[NOTIFY_ALERTS] ?: true }
    val answerNotifications: Flow<Boolean> = store.data.map { it[NOTIFY_ANSWERS] ?: true }
    val deviceName: Flow<String?> = store.data.map { it[DEVICE_NAME] }

    suspend fun setLastEndpoint(value: String?) = put(LAST_ENDPOINT, value)
    suspend fun setKeepConnected(value: Boolean) {
        store.edit { it[KEEP_CONNECTED] = value }
    }
    suspend fun setAlertNotifications(value: Boolean) {
        store.edit { it[NOTIFY_ALERTS] = value }
    }
    suspend fun setAnswerNotifications(value: Boolean) {
        store.edit { it[NOTIFY_ANSWERS] = value }
    }
    suspend fun setDeviceName(value: String?) = put(DEVICE_NAME, value)

    private suspend fun put(key: Preferences.Key<String>, value: String?) {
        store.edit { if (value == null) it.remove(key) else it[key] = value }
    }

    private companion object {
        val LAST_ENDPOINT = stringPreferencesKey("last_endpoint")
        val KEEP_CONNECTED = booleanPreferencesKey("keep_connected")
        val NOTIFY_ALERTS = booleanPreferencesKey("notify_alerts")
        val NOTIFY_ANSWERS = booleanPreferencesKey("notify_answers")
        val DEVICE_NAME = stringPreferencesKey("device_name")
    }
}
