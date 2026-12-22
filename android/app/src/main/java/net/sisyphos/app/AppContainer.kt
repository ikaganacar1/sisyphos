package net.sisyphos.app

import android.content.Context
import android.content.pm.PackageManager
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.sisyphos.app.debug.DebugSeed
import net.sisyphos.app.data.AlertsState
import net.sisyphos.app.data.ApiRestRefresher
import net.sisyphos.app.data.ChatRepository
import net.sisyphos.app.data.ConversationsRepository
import net.sisyphos.app.data.DeletedConversations
import net.sisyphos.app.data.DraftStore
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
import net.sisyphos.app.net.tls.CertificateExpiry
import net.sisyphos.app.net.tls.ChainStore
import net.sisyphos.app.net.tls.KeyProvider
import net.sisyphos.app.net.tls.PinnedTls
import net.sisyphos.app.net.tls.ServerLeafRecorder
import net.sisyphos.app.pairing.PairingState
import net.sisyphos.app.pairing.QrPayload
import net.sisyphos.app.pairing.keySummary
import net.sisyphos.app.service.AndroidNotificationPoster
import net.sisyphos.app.service.AppNotifier
import net.sisyphos.app.service.AppToolNotifier
import net.sisyphos.app.service.ConnectivityWatcher
import net.sisyphos.app.service.ForegroundTracker
import net.sisyphos.app.tools.AndroidDeviceProbe
import net.sisyphos.app.ui.chat.VoiceBackend
import net.sisyphos.app.voice.Microphone
import net.sisyphos.app.voice.PhoneSpeaker
import net.sisyphos.app.tools.LocalTaint
import net.sisyphos.app.tools.ProposalCoordinator
import net.sisyphos.app.tools.ToolAnnouncer
import net.sisyphos.app.tools.ToolNotifier
import net.sisyphos.app.tools.ToolRegistry
import net.sisyphos.app.tools.ToolSettings
import net.sisyphos.app.tools.ToolSpec
import net.sisyphos.app.ui.chat.PreparedFile
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import java.io.File
import java.util.concurrent.TimeUnit

private val Context.settingsStore by preferencesDataStore(name = "settings")

/** A share that is ready for the new-chat screen: text for the draft or a file already prepared for upload. */
sealed interface SharedContent {
    data class Text(val text: String) : SharedContent
    data class File(val file: PreparedFile) : SharedContent

    /** "Neden?" on the server screen: this app's own question about the server, not text from outside. */
    data class ServerQuestion(val text: String) : SharedContent
}

/**
 * Manual DI container; everything heavy is built lazily. What the UI uses:
 * [conversations], [chat], [models], [monitor] (repositories), [modelsState], [alertsState] (in-memory live
 * state), [connectionState], [settings], [foreground], [pendingConversationId], [paired] and [unpair].
 */
class AppContainer(context: Context, val keyProvider: KeyProvider = AndroidKeyStoreProvider()) {
    private val appContext = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val chainStore = ChainStore(File(appContext.filesDir, "pki"))

    /** True when both the device key and the issued chain are in place. */
    val isPaired: Boolean
        // A wipe that keeps failing leaves the mark set: the app then shows as unpaired, so no screen reads the old
        // pairing's data, and the next pairing redoes the wipe first.
        get() = chainStore.isPaired() && keyProvider.exists() && !session.wipePending

    // `settings` and `db` come before `session`: its initializer may run a wipe that reads both, and a property
    // declared further down would still be null there (the app crashed in onCreate at every start).
    val settings: Settings by lazy { Settings(appContext.settingsStore) }
    internal val db: SisyphosDb by lazy { SisyphosDb.open(appContext) }

    /**
     * The pairing's background work scope (see [PairingSession]). The wipe runs here, before anything reads Room;
     * a wipe that the previous process did not finish is completed first, together with the pairing it belongs to.
     */
    private val session = PairingSession(
        owner = appScope,
        flag = PrefsWipeFlag(appContext.getSharedPreferences("lifecycle", Context.MODE_PRIVATE)),
        wipe = {
            settings.clearPairing()
            db.clearAllTables()
        },
    ).also {
        if (PrefsWipeFlag(appContext.getSharedPreferences("lifecycle", Context.MODE_PRIVATE)).pending) {
            chainStore.clear()
            keyProvider.delete()
            it.recover()
        }
    }

    /** The pairing's background scope, for work that must outlive a screen (a message being sent). */
    val sessionScope: CoroutineScope get() = session.scope

    private val _paired = MutableStateFlow(isPaired)

    /** Flips to true when a pairing finishes and to false on [unpair]. */
    val paired: StateFlow<Boolean> = _paired.asStateFlow()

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

    /** Something another app shared; the new-chat screen opened for it takes it (never sent by itself). */
    val shares = ShareInbox()

    fun offerShare(content: SharedContent) {
        shares.offer(content)
    }

    // ---- network ----

    /**
     * Configured from the stored endpoints by [loadSelector], which runs on IO at container start; nothing here
     * blocks the calling thread. REST and the events client wait for [selectorReady].
     */
    val selector: EndpointSelector =
        EndpointSelector(onWinner = { kind -> appScope.launch { settings.setLastEndpoint(kind.wire) } })

    private val selectorReady: Deferred<Unit> = appScope.async(Dispatchers.IO) { loadSelector() }

    private suspend fun loadSelector() {
        val public = settings.publicEndpoint.first()
        val lan = settings.lanEndpoint.first()
        val last = settings.lastEndpoint.first()
        if (public != null && lan != null) selector.configure(public, lan, EndpointKind.parse(last))
    }

    private var httpClient: OkHttpClient? = null

    /** The pinned mTLS client; rebuilt after every pairing change because it captures the chain. */
    @Synchronized
    private fun http(): OkHttpClient = httpClient ?: PinnedTls.client(keyProvider, chainStore).newBuilder()
        .addInterceptor(RevocationInterceptor { events.markNeedsPairing() })
        .addNetworkInterceptor(ServerLeafRecorder(::onServerLeaf))
        .build().also { httpClient = it }

    @Volatile
    private var lastServerLeaf: Long? = null

    internal fun onServerLeaf(notAfter: Long) {
        if (lastServerLeaf == notAfter) return
        lastServerLeaf = notAfter
        appScope.launch { settings.setServerCertNotAfter(notAfter) }
    }

    /**
     * When the device and the server certificate end, and whether that is within 30 days (or past). The UI shows
     * it; nothing notifies. Re-judged every hour, because the process can live for weeks.
     */
    val certificateExpiry: StateFlow<CertificateExpiry> by lazy {
        val hourly = flow {
            while (true) {
                emit(Unit)
                delay(TimeUnit.HOURS.toMillis(1))
            }
        }
        combine(_paired, settings.serverCertNotAfter, hourly) { paired, server, _ ->
            CertificateExpiry(
                deviceNotAfter = if (paired) runCatching { chainStore.device()?.notAfter?.time }.getOrNull() else null,
                serverNotAfter = if (paired) server else null,
                now = System.currentTimeMillis(),
            )
        }.stateIn(appScope, SharingStarted.Eagerly, CertificateExpiry(null, null, System.currentTimeMillis()))
    }

    /** Detaches the client; the caller closes it with [closeHttp]. */
    @Synchronized
    private fun detachHttp(): OkHttpClient? = httpClient.also { httpClient = null }

    /**
     * Cancels the in-flight calls of [client] and closes its pooled connections. Call it off the main thread:
     * closing a TLS connection writes close_notify (measured live: evictAll() on the main thread threw
     * NetworkOnMainThreadException).
     */
    private fun closeHttp(client: OkHttpClient?) {
        client ?: return
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }

    /** Forgets the client; its calls and connections are closed off the main thread. */
    private fun dropHttp() {
        val old = detachHttp()
        appScope.launch(Dispatchers.IO) { closeHttp(old) }
    }

    val api: SisyphosApi by lazy {
        SisyphosApi(
            Call.Factory { http().newCall(it) },
            patient = Call.Factory { http().newBuilder().readTimeout(90, TimeUnit.SECONDS).build().newCall(it) },
        ) {
            selectorReady.await()
            selector.current()
        }
    }

    // ---- voice ----

    private val speechAvailable = MutableStateFlow(false)
    val voice: VoiceBackend by lazy {
        VoiceBackend(
            available = speechAvailable, ask = { DebugSeed.active || api.hello().speech }, transcribe = api::transcribe,
            speech = api::speech, voice = settings.voice, readsAnswers = settings.readSpokenAnswers,
            microphone = Microphone, player = PhoneSpeaker(appContext),
        )
    }

    // ---- data ----

    private val tx by lazy { RoomTransactionRunner(db) }

    /** The conversations deleted elsewhere while this process lives, and the signal the open chat screen waits for. */
    val deletedConversations = DeletedConversations()
    val drafts: DraftStore by lazy { DraftStore(tx, db.drafts()) }

    val modelsState = ModelsState()
    val alertsState = AlertsState()
    val conversations: ConversationsRepository by lazy {
        ConversationsRepository(
            api, tx, db.conversations(), db.messages(), db.runs(), db.journal(), db.history(), db.drafts(),
            deletedConversations,
        )
    }
    val chat: ChatRepository by lazy {
        ChatRepository(
            api, tx, db.conversations(), db.messages(), db.runs(), db.history(), db.drafts(), scope = session.scope,
            deleted = deletedConversations, connected = { events.state.value is ConnectionState.Connected },
        )
    }
    val models: ModelsRepository by lazy { ModelsRepository(api, modelsState) }
    val monitor: MonitorRepository by lazy { MonitorRepository(api, alertsState) { notifier.onAlertsSnapshot(it) } }

    // ---- tools ----

    val toolRegistry: ToolRegistry by lazy { ToolRegistry.default(AndroidDeviceProbe(appContext)) }
    val toolSettings: ToolSettings by lazy { ToolSettings(appContext.settingsStore, toolRegistry) }

    private val permitted: (ToolSpec) -> Boolean = { spec ->
        spec.permissions.all { appContext.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
    private val toolNotifier: ToolNotifier by lazy { AppToolNotifier(AndroidNotificationPoster(appContext)) }

    val proposals: ProposalCoordinator by lazy {
        val taint = LocalTaint(db.messages(), db.history(), db.journal(), toolRegistry) { chat.loadOlder(it) }
        ProposalCoordinator(
            journal = db.journal(), history = db.history(), runs = db.runs(), registry = toolRegistry,
            settings = { toolSettings.snapshot() }, permitted = permitted, taint = taint::isTainted,
            api = api, notifier = toolNotifier,
            isShowing = { id -> foreground.isForeground && chat.openConversationId == id },
            scope = session.scope,
        )
    }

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
            tx, db.messages(), db.runs(), db.sync(), db.conversations(), db.history(), db.drafts(), deletedConversations,
            ApiRestRefresher(api, conversations, chat, models, monitor),
            modelsState, alertsState, notifier, session.scope, tools = proposals,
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
            latestSeq = { endpoint ->
                SisyphosApi(Call.Factory { http().newCall(it) }) { endpoint.url }.hello().latestSeq
            },
            appVersion = version,
            scope = session.scope,
            log = { AppLog.d("EventsClient", it) },
            beforeConnect = { selectorReady.await() },
            certificateExpired = { chainStore.isDeviceExpired() },
            tools = { ToolAnnouncer.announcement(toolRegistry, toolSettings.snapshot(), permitted) },
            network = ConnectivityWatcher(appContext),
        )
    }

    val connectionState: StateFlow<ConnectionState> get() = DebugSeed.connection ?: events.state

    // ---- pairing ----

    /**
     * The success page of a pairing that is finished already, or null: a pairing screen restored after a process
     * death on that page shows it again instead of scanning (see [PairingViewModel]).
     */
    fun restoredPairing(): PairingState.Done? {
        if (!isPaired) return null
        return runCatching {
            runBlocking(Dispatchers.IO) {
                PairingState.Done(
                    deviceName = settings.deviceName.first() ?: return@runBlocking null,
                    keySummary = keySummary(keyProvider.publicKey()),
                    validUntilMillis = chainStore.device()?.notAfter?.time ?: return@runBlocking null,
                    publicEndpoint = settings.publicEndpoint.first() ?: return@runBlocking null,
                    lanEndpoint = settings.lanEndpoint.first() ?: return@runBlocking null,
                )
            }
        }.getOrNull()
    }

    /** Called by the pairing flow after the chain is stored (off the main thread). */
    fun onPaired(payload: QrPayload) {
        runBlocking {
            session.awaitCleanSlate()
            settings.setEndpoints(payload.publicEndpoint, payload.lanEndpoint)
            settings.setLastEndpoint(null)
            settings.setDeviceName(payload.name)
        }
        selector.configure(payload.publicEndpoint, payload.lanEndpoint, null)
        dropHttp()
        events.acknowledgePairing()
        _paired.value = true
        session.scope.launch { chat.resumePending() }
        proposals.resume()
    }

    /**
     * Forgets the pairing: deletes the chain first (so `isPaired` flips at once), then the key, and closes the
     * old session (see [PairingSession.close]): its background work is cancelled, in-flight calls of the old client
     * are cancelled off the main thread, and only then the cache of the old server and the pairing settings are
     * wiped. A "wipe pending" mark survives a process death and is finished at the next start.
     */
    @Synchronized
    fun unpair() {
        val oldClient = detachHttp()
        session.close { closeHttp(oldClient) } // sets the persisted mark and cancels the work first
        toolNotifier.cancelAll() // no card of the old pairing may stay on the lock screen
        chainStore.clear()
        keyProvider.delete()
        lastServerLeaf = null // the next server's date must be stored even if it is the same number
        _paired.value = false
        events.acknowledgePairing()
        selector.clear()
        modelsState.clear()
        speechAvailable.value = false
        alertsState.replaceAll(emptyList())
        notifier.onAlertsSnapshot(emptySet()) // an alert of the old server must not stay on the lock screen
    }

    init {
        if (isPaired) {
            session.scope.launch { chat.resumePending() }
            proposals.resume()
        }
        // Once, for the life of the process (not of one pairing): a changed offer makes the socket say hello again,
        // and a card that was on screen when it arrived still gets its notification when the owner leaves the app.
        ToolAnnouncer.changes(toolSettings.all, toolRegistry, permitted)
            .onEach { events.refreshHello() }.launchIn(appScope)
        foreground.state.drop(1).filter { !it }.onEach { proposals.onBackground() }.launchIn(appScope)
        // A message left in `sending` is delivered whenever the connection comes up (it needs the server anyway).
        appScope.launch {
            events.state.collect { state ->
                if (state is ConnectionState.Connected && _paired.value) session.scope.launch { chat.resumePending() }
            }
        }
    }
}
