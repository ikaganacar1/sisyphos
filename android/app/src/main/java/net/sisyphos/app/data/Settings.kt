package net.sisyphos.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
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

    /** `notAfter` (epoch ms) of the server's leaf certificate in the last handshake; see CertificateExpiry. */
    val serverCertNotAfter: Flow<Long?> = store.data.map { it[SERVER_CERT_NOT_AFTER] }

    /** The `host:port` pairs of the pairing QR, stored when pairing succeeds. */
    val publicEndpoint: Flow<String?> = store.data.map { it[PUBLIC_ENDPOINT] }
    val lanEndpoint: Flow<String?> = store.data.map { it[LAN_ENDPOINT] }

    /** True once the POST_NOTIFICATIONS prompt has been shown (it is asked once, on the first main screen). */
    val notificationPermissionAsked: Flow<Boolean> = store.data.map { it[NOTIFY_ASKED] ?: false }

    /** "system", "light" or "dark"; null until the owner chooses (then the system decides). */
    val theme: Flow<String?> = store.data.map { it[THEME] }

    /** The voice that reads answers aloud: "ahenk" or "antalia". */
    val voice: Flow<String> = store.data.map { it[VOICE] ?: "ahenk" }

    /** An answer to a question that was asked aloud is read aloud. */
    val readSpokenAnswers: Flow<Boolean> = store.data.map { it[READ_SPOKEN] ?: true }

    suspend fun setVoice(value: String) = put(VOICE, value)
    suspend fun setReadSpokenAnswers(value: Boolean) {
        store.edit { it[READ_SPOKEN] = value }
    }
    suspend fun setTheme(value: String) = put(THEME, value)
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
    suspend fun setServerCertNotAfter(value: Long) {
        store.edit { it[SERVER_CERT_NOT_AFTER] = value }
    }

    suspend fun setEndpoints(publicEndpoint: String, lanEndpoint: String) {
        store.edit {
            it[PUBLIC_ENDPOINT] = publicEndpoint
            it[LAN_ENDPOINT] = lanEndpoint
        }
    }

    suspend fun setNotificationPermissionAsked(value: Boolean) {
        store.edit { it[NOTIFY_ASKED] = value }
    }

    /** Forgets everything tied to one pairing (endpoints, remembered winner); user toggles stay. */
    suspend fun clearPairing() {
        store.edit {
            it.remove(PUBLIC_ENDPOINT)
            it.remove(LAN_ENDPOINT)
            it.remove(LAST_ENDPOINT)
            it.remove(DEVICE_NAME)
            it.remove(SERVER_CERT_NOT_AFTER)
        }
    }

    private suspend fun put(key: Preferences.Key<String>, value: String?) {
        store.edit { if (value == null) it.remove(key) else it[key] = value }
    }

    private companion object {
        val LAST_ENDPOINT = stringPreferencesKey("last_endpoint")
        val KEEP_CONNECTED = booleanPreferencesKey("keep_connected")
        val NOTIFY_ALERTS = booleanPreferencesKey("notify_alerts")
        val NOTIFY_ANSWERS = booleanPreferencesKey("notify_answers")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val SERVER_CERT_NOT_AFTER = longPreferencesKey("server_cert_not_after")
        val PUBLIC_ENDPOINT = stringPreferencesKey("public_endpoint")
        val LAN_ENDPOINT = stringPreferencesKey("lan_endpoint")
        val THEME = stringPreferencesKey("theme")
        val VOICE = stringPreferencesKey("voice")
        val READ_SPOKEN = booleanPreferencesKey("read_spoken_answers")
        val NOTIFY_ASKED = booleanPreferencesKey("notify_permission_asked")
    }
}
