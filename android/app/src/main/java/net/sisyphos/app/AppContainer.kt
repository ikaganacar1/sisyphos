package net.sisyphos.app

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.sisyphos.app.data.AlertsState
import net.sisyphos.app.data.ApiRestRefresher
import net.sisyphos.app.data.ChatRepository
import net.sisyphos.app.data.ConversationsRepository
import net.sisyphos.app.data.ModelsRepository
import net.sisyphos.app.data.ModelsState
import net.sisyphos.app.data.MonitorRepository
import net.sisyphos.app.data.RoomEventSink
import net.sisyphos.app.data.Settings
import net.sisyphos.app.data.db.RoomTransactionRunner
import net.sisyphos.app.data.db.SisyphosDb
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.api.EndpointSelector
import net.sisyphos.app.net.api.RevocationInterceptor
import net.sisyphos.app.net.api.SisyphosApi
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.net.events.EventsClient
import net.sisyphos.app.net.tls.AndroidKeyStoreProvider
import net.sisyphos.app.net.tls.ChainStore
import net.sisyphos.app.net.tls.KeyProvider
import net.sisyphos.app.net.tls.PinnedTls
import net.sisyphos.app.pairing.QrPayload
import net.sisyphos.app.service.AndroidNotificationPoster
import net.sisyphos.app.service.AppNotifier
import net.sisyphos.app.service.ForegroundTracker
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import java.io.File

private val Context.settingsStore by preferencesDataStore(name = "settings")

/**
 * Manual DI container; everything heavy is built lazily. What the UI uses:
 * [conversations], [chat], [models], [monitor] (repositories), [modelsState], [alertsState] (in-memory live
 * state), [connectionState], [settings], [foreground], [pendingConversationId], [paired] and [unpair].
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val keyProvider: KeyProvider = AndroidKeyStoreProvider()
    val chainStore = ChainStore(File(appContext.filesDir, "pki"))

    /** True when both the device key and the issued chain are in place. */
    val isPaired: Boolean
        get() = chainStore.isPaired() && keyProvider.exists()

    private val _paired = MutableStateFlow(isPaired)

    /** Flips to true when a pairing finishes and to false on [unpair]. */
    val paired: StateFlow<Boolean> = _paired.asStateFlow()

    val settings: Settings by lazy { Settings(appContext.settingsStore) }
    val foreground = ForegroundTracker()

    /** A conversation a notification asked to open; the chat UI takes it with `consumePendingConversation()`. */
    private val _pendingConversationId = MutableStateFlow<String?>(null)
    val pendingConversationId: StateFlow<String?> = _pendingConversationId.asStateFlow()

    fun requestOpenConversation(id: String?) {
        _pendingConversationId.value = id
    }

    fun consumePendingConversation() {
        _pendingConversationId.value = null
    }

    // ---- network ----

    val selector: EndpointSelector by lazy {
        EndpointSelector(onWinner = { kind -> appScope.launch { settings.setLastEndpoint(kind.wire) } }).also {
            val (public, lan, last) = runBlocking(Dispatchers.IO) {
                Triple(settings.publicEndpoint.first(), settings.lanEndpoint.first(), settings.lastEndpoint.first())
            }
            if (public != null && lan != null) it.configure(public, lan, EndpointKind.parse(last))
        }
    }

    private var httpClient: OkHttpClient? = null

    /** The pinned mTLS client; rebuilt after every pairing change because it captures the chain. */
    @Synchronized
    private fun http(): OkHttpClient = httpClient ?: PinnedTls.client(keyProvider, chainStore).newBuilder()
        .addInterceptor(RevocationInterceptor { events.markNeedsPairing() })
        .build().also { httpClient = it }

    /**
     * Forgets the client; its pooled connections are closed off the main thread, because closing a TLS connection
     * writes close_notify (measured live: evictAll() on the main thread threw NetworkOnMainThreadException).
     */
    @Synchronized
    private fun dropHttp() {
        val old = httpClient ?: return
        httpClient = null
        appScope.launch(Dispatchers.IO) { old.connectionPool.evictAll() }
    }

    val api: SisyphosApi by lazy {
        SisyphosApi(Call.Factory { http().newCall(it) }, { selector.current() })
    }

    // ---- data ----

    internal val db: SisyphosDb by lazy { SisyphosDb.open(appContext) }
    private val tx by lazy { RoomTransactionRunner(db) }

    val modelsState = ModelsState()
    val alertsState = AlertsState()
    val conversations: ConversationsRepository by lazy {
        ConversationsRepository(api, tx, db.conversations(), db.messages(), db.runs())
    }
    val chat: ChatRepository by lazy {
        ChatRepository(api, tx, db.conversations(), db.messages(), db.runs())
    }
    val models: ModelsRepository by lazy { ModelsRepository(api, modelsState) }
    val monitor: MonitorRepository by lazy { MonitorRepository(api, alertsState) }

    // ---- events ----

    private val notifier: AppNotifier by lazy {
        val answers = settings.answerNotifications.stateIn(appScope, SharingStarted.Eagerly, true)
        val alerts = settings.alertNotifications.stateIn(appScope, SharingStarted.Eagerly, true)
        AppNotifier(
            AndroidNotificationPoster(appContext),
            isForeground = { foreground.isForeground },
            answersEnabled = { answers.value },
            alertsEnabled = { alerts.value },
        )
    }

    private val sink: RoomEventSink by lazy {
        RoomEventSink(
            tx, db.messages(), db.runs(), db.sync(), ApiRestRefresher(api, conversations, chat, models),
            modelsState, alertsState, notifier, appScope,
        )
    }

    val events: EventsClient by lazy {
        val version = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull() ?: "0"
        EventsClient(
            factory = WebSocket.Factory { request, listener -> http().newWebSocket(request, listener) },
            selector = selector,
            sink = sink,
            latestSeq = { api.hello().latestSeq },
            appVersion = version,
            scope = appScope,
            log = { Log.d("EventsClient", it) },
        )
    }

    val connectionState: StateFlow<ConnectionState> get() = events.state

    // ---- pairing ----

    private var wipe: Job? = null

    /** Called by the pairing flow after the chain is stored (off the main thread). */
    fun onPaired(payload: QrPayload) {
        runBlocking {
            wipe?.join()
            settings.setEndpoints(payload.publicEndpoint, payload.lanEndpoint)
            settings.setLastEndpoint(null)
            settings.setDeviceName(payload.name)
        }
        selector.configure(payload.publicEndpoint, payload.lanEndpoint, null)
        dropHttp()
        events.acknowledgePairing()
        _paired.value = true
    }

    /**
     * Forgets the pairing: deletes the chain first (so `isPaired` flips at once), then the key, stops the
     * connection and wipes the local cache of the old server in the background.
     */
    @Synchronized
    fun unpair() {
        chainStore.clear()
        keyProvider.delete()
        _paired.value = false
        events.acknowledgePairing()
        dropHttp()
        selector.clear()
        modelsState.clear()
        alertsState.replaceAll(emptyList())
        val previous = wipe
        wipe = appScope.launch(Dispatchers.IO) {
            previous?.join()
            settings.clearPairing()
            db.clearAllTables()
        }
    }
}
