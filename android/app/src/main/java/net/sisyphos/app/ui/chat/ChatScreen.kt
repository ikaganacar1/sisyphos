@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package net.sisyphos.app.ui.chat

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import net.sisyphos.app.R
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.api.SourceDto
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.ConnectionBanner
import net.sisyphos.app.ui.components.News
import net.sisyphos.app.ui.components.StatusDot
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.components.groupShape
import net.sisyphos.app.ui.components.sinks
import net.sisyphos.app.ui.conversations.RenameDialog
import net.sisyphos.app.ui.server.HealthSheet
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.stone.Hillside
import net.sisyphos.app.ui.stone.rememberStoneToy
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone

@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    connection: ConnectionState,
    voice: VoiceViewModel? = null,
    onBack: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val errors = errorMessages()
    val linkError = stringResource(R.string.chat_err_open_link)
    val deleted = stringResource(R.string.chat_deleted)
    val deletedKept = stringResource(R.string.chat_deleted_kept)
    LaunchedEffect(viewModel) {
        viewModel.effects.collect {
            when (it) {
                // Never wait for a snackbar here: leaving (after a delete) must not be held up by an earlier message.
                ChatEvent.Left -> onBack()
                is ChatEvent.SpokenAnswer -> voice?.readAnswer(it.messageId)
                is ChatEvent.Error -> {
                    snackbar.currentSnackbarData?.dismiss()
                    scope.launch { snackbar.showSnackbar(errors(it.error)) }
                }
                is ChatEvent.Deleted -> {
                    Toast.makeText(context, if (it.kept) deletedKept else deleted, Toast.LENGTH_LONG).show()
                    onBack()
                }
            }
        }
    }
    // The open conversation is the one on screen: set when this screen resumes, cleared when it pauses.
    LifecycleResumeEffect(viewModel) {
        viewModel.screenResumed()
        onPauseOrDispose { viewModel.screenPaused() }
    }
    val connected = connection is ConnectionState.Connected
    LaunchedEffect(connected) { if (connected) viewModel.onConnected() }
    val sound = voice?.let { rememberSound(it, connected, viewModel::appendSpoken) { text -> scope.launch { snackbar.showSnackbar(text) } } }
    val openUrl: (String) -> Unit = { url ->
        if (!openWebUrl(context, url)) scope.launch { snackbar.showSnackbar(linkError) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.attach(it.toString()) }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { viewModel.attach(it.toString()) }
    }
    var modelSheet by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf<List<SourceDto>?>(null) }
    var health by remember { mutableStateOf<HealthDto?>(null) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Header(
            opening = state.load == ChatLoad.LOADING && state.items.isEmpty(),
            title = state.title,
            model = state.model,
            modelState = state.modelState,
            onBack = onBack,
            onModel = { modelSheet = true },
            onRename = { renaming = true },
            onDelete = { deleting = true },
            canManage = state.conversationId != null,
        )
        ConnectionBanner(connection)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            MessageList(
                state = state,
                onRetry = viewModel::retry,
                onResend = viewModel::resend,
                onOpenUrl = openUrl,
                onShowSources = { sources = it },
                onAllow = viewModel::approve,
                onDeny = viewModel::deny,
                onLoadOlder = viewModel::loadOlder,
                onDiscard = viewModel::discard,
                onEdit = viewModel::edit,
                onReload = viewModel::reload,
                onPhoto = { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                onFile = { picker.launch(arrayOf("application/pdf", "text/*")) },
                onWeb = viewModel::toggleWeb,
                onServer = viewModel::toggleServer,
                onShowHealth = { health = it },
                aloud = sound?.aloud,
            )
            News(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
        }
        Composer(
            state = state,
            onDraft = viewModel::setDraft,
            onSend = viewModel::send,
            onStop = viewModel::stop,
            onToggleWeb = viewModel::toggleWeb,
            onToggleTools = viewModel::toggleTools,
            onToggleServer = viewModel::toggleServer,
            onAttach = { picker.launch(arrayOf("image/*", "application/pdf", "text/*")) },
            onRemoveAttachment = viewModel::removeAttachment,
            mic = sound?.mic,
        )
    }
    }

    if (modelSheet) {
        ModelSheet(state.models, state.model, onPick = { viewModel.selectModel(it) },
            onDismiss = { modelSheet = false })
    }
    sources?.let { list -> SourcesSheet(list, openUrl, onDismiss = { sources = null }) }
    health?.let { HealthSheet(it, onDismiss = { health = null }) }
    if (renaming) {
        RenameDialog(state.title, onDismiss = { renaming = false }, onSave = {
            viewModel.rename(it)
            renaming = false
        })
    }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text(stringResource(R.string.chats_delete_title)) },
            text = {
                Text(stringResource(R.string.chats_delete_body,
                    state.title.ifBlank { stringResource(R.string.chats_untitled) }))
            },
            confirmButton = {
                TextButton(onClick = {
                    deleting = false
                    viewModel.delete()
                }) { Text(stringResource(R.string.chats_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = false }) { Text(stringResource(R.string.chats_cancel)) }
            },
        )
    }
}

@Composable
private fun errorMessages(): (ChatError) -> String {
    val create = stringResource(R.string.chat_err_create)
    val send = stringResource(R.string.chat_err_send)
    val retry = stringResource(R.string.chat_err_retry)
    val upload = stringResource(R.string.chat_err_upload)
    val limit = stringResource(R.string.chat_err_upload_limit, ChatViewModel.MAX_ATTACHMENTS)
    val model = stringResource(R.string.chat_err_model)
    val cancel = stringResource(R.string.chat_err_cancel)
    val rename = stringResource(R.string.chat_err_rename)
    val delete = stringResource(R.string.chat_err_delete)
    return {
        when (it) {
            ChatError.CREATE -> create
            ChatError.SEND -> send
            ChatError.RETRY_UNAVAILABLE -> retry
            ChatError.UPLOAD -> upload
            ChatError.UPLOAD_LIMIT -> limit
            ChatError.MODEL -> model
            ChatError.CANCEL -> cancel
            ChatError.RENAME -> rename
            ChatError.DELETE -> delete
        }
    }
}

@Composable
private fun Header(
    opening: Boolean,
    title: String,
    model: String?,
    modelState: ModelState?,
    onBack: () -> Unit,
    onModel: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    canManage: Boolean,
) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.chat_back))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    // Nothing yet is not "untitled": the name of a conversation being opened is a moment away.
                    title.ifBlank { if (opening) "" else stringResource(R.string.chats_untitled) },
                    Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val stateText = modelStateText(modelState)
                Row(
                    Modifier.alpha(if (opening && model == null) 0f else 1f).clip(MaterialTheme.shapes.small).clickable(onClick = onModel)
                        .padding(horizontal = 4.dp, vertical = 5.dp),
                    Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
                ) {
                    StatusDot(modelDotColor(modelState), size = 7.dp)
                    Text(
                        if (model == null) stringResource(R.string.chat_model_none) else stringResource(R.string.chat_model_line, model, stateText),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.stone.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Icon(Icons.Filled.KeyboardArrowDown, stringResource(R.string.chat_model_pick), Modifier.size(16.dp), MaterialTheme.stone.muted)
                }
            }
            Box {
                IconButton(onClick = { menu = true }, enabled = canManage) {
                    Icon(Icons.Outlined.MoreVert, stringResource(R.string.chat_more))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, shape = MaterialTheme.shapes.medium) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_menu_rename)) },
                        leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                        onClick = {
                            menu = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_menu_delete),
                            color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = MaterialTheme.colorScheme.error) },
                        onClick = {
                            menu = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun modelDotColor(state: ModelState?): Color = when (state) {
    ModelState.READY -> MaterialTheme.colorScheme.primary
    ModelState.LOADING, ModelState.QUEUED -> MaterialTheme.stone.working
    ModelState.FAILED -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.stone.muted
}

@Composable
private fun modelStateText(state: ModelState?): String = when (state) {
    ModelState.READY -> stringResource(R.string.chat_model_ready)
    ModelState.LOADING, ModelState.QUEUED -> stringResource(R.string.chat_model_loading)
    ModelState.FAILED -> stringResource(R.string.chat_model_failed)
    else -> stringResource(R.string.chat_model_unloaded)
}

@Composable
private fun MessageList(
    state: ChatUiState,
    onRetry: (String) -> Unit,
    onResend: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onShowSources: (List<SourceDto>) -> Unit,
    onAllow: (String) -> Unit,
    onDeny: (String) -> Unit,
    onLoadOlder: () -> Unit,
    onDiscard: (String) -> Unit,
    onEdit: (String) -> Unit,
    onReload: () -> Unit,
    onPhoto: () -> Unit,
    onFile: () -> Unit,
    onWeb: () -> Unit,
    onServer: () -> Unit,
    onShowHealth: (HealthDto) -> Unit,
    aloud: ReadAloud?,
) {
    val labels = StageLabels(
        stringResource(R.string.stage_queued),
        stringResource(R.string.stage_loading_model),
        stringResource(R.string.stage_searching),
        stringResource(R.string.stage_reading),
        stringResource(R.string.stage_generating),
        waitingTool = stringResource(R.string.stage_waiting_tool),
    )
    val items = state.items
    val list = rememberLazyListState()
    // Following: the newest text is kept in view. Only the owner's own scrolling changes it, so growing text never
    // takes the reader along; a restored screen (rotation, coming back) keeps it with the scroll position.
    var follow by rememberSaveable { mutableStateOf(true) }
    // Bumped whenever the list or its newest item changes size; the effect below then takes the end back into view.
    var resized by remember { mutableIntStateOf(0) }
    if (items.isEmpty()) {
        when (state.load) {
            ChatLoad.LOADING -> LoadingChat()
            ChatLoad.FAILED -> LoadFailedChat(onReload)
            ChatLoad.LOADED -> EmptyChat(state, onPhoto, onFile, onWeb, onServer)
        }
        return
    }
    val lastIndex = items.lastIndex
    val last = items[lastIndex]
    // The messages this screen has shown: one that joins them at the end rises into its place.
    val known = remember { items.mapTo(HashSet()) { it.key } }
    val newestIndex by rememberUpdatedState(lastIndex)
    // Content above the end can still grow after it was measured (a parsed answer); while following, the end stays in view.
    LaunchedEffect(list) {
        snapshotFlow { follow && list.canScrollForward && list.layoutInfo.visibleItemsInfo.isNotEmpty() }
            .filter { it }
            .collect {
                // A finger on the list pre-empts the move (a cancellation): that ends this move, not the collector.
                try {
                    list.scrollToEnd(newestIndex)
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
            }
    }
    LaunchedEffect(resized) {
        if (follow) list.scrollToEnd(newestIndex)
    }
    // Only the owner's own scrolling decides: a real move towards older text ends following, getting back to the end
    // starts it again. Touching the list, or text growing under a resting finger, never ends it.
    val tracker = remember(list) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    if (consumed.y > 0f) follow = false else if (!list.canScrollForward) follow = true
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (!list.canScrollForward) follow = true
                return Velocity.Zero
            }
        }
    }
    // The place being read: the item and the paragraph in it, so a different width after a rotation still shows the same
    // words. Saved with the screen, so it also survives a process death.
    val places = remember { mutableMapOf<String, BlockPlaces>() }
    var anchor by rememberSaveable { mutableStateOf<String?>(null) }
    var restored by remember { mutableStateOf(false) }
    val currentItems by rememberUpdatedState(items)
    LaunchedEffect(list) {
        anchor?.takeIf { !follow }?.let { saved ->
            val place = ReadingPlace.parse(saved) ?: return@let
            val index = currentItems.indexOfFirst { it.key == place.key }
            if (index >= 0) {
                // The item may still change its height for a few frames (text laid out at the new width): go on
                // until it holds still.
                var size = -1
                var still = 0
                repeat(40) {
                    list.scrollToItem(index)
                    withFrameNanos { }
                    val now = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: 0
                    list.scrollToItem(index, place.text?.let { places[place.key]?.yOf(it) } ?: (place.part * now).toInt())
                    still = if (now == size) still + 1 else 0
                    if (still >= 3) return@let
                    size = now
                }
            }
        }
        restored = true
        snapshotFlow {
            val first = list.layoutInfo.visibleItemsInfo.firstOrNull()
            if (first == null || follow || list.canScrollForward.not()) null
            else currentItems.getOrNull(first.index)?.key?.let { key ->
                val into = (-first.offset).coerceAtLeast(0)
                ReadingPlace(key, into.toFloat() / first.size.coerceAtLeast(1), places[key]?.at(into)).save()
            }
        }.collect { if (it != null) anchor = it }
    }
    // Near the start, but not on the way to the end: a chat opens at index 0 for one frame before it follows.
    val nearStart by remember {
        derivedStateOf {
            val measured = list.layoutInfo.visibleItemsInfo.isNotEmpty()
            measured && list.firstVisibleItemIndex <= 2 && (!follow || !list.canScrollForward)
        }
    }
    LaunchedEffect(nearStart, state.hasMore) { if (nearStart && state.hasMore) onLoadOlder() }
    // A new newest message: opening the chat, an answer starting, or the owner's own message (which always goes
    // to the end, wherever they were reading).
    var lastSeen by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(last.key) {
        // Only a message of the owner that this screen has not shown before takes them to the end (not a rotation).
        if (last is ChatItem.User && last.key != lastSeen) follow = true
        lastSeen = last.key
        if (follow) list.scrollToEnd(lastIndex)
    }
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxSize()) {
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().nestedScroll(tracker).onSizeChanged { resized++ },
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        items(items, key = { it.key }) { item ->
            // The newest item grows as the answer streams in: while following, the end stays in view.
            val newest = item.key == last.key || item.key == items.getOrNull(lastIndex - 1)?.key
            val fresh = remember { known.add(item.key) && newest }
            Box(Modifier.arrives(fresh).then(if (item.key == last.key) Modifier.onSizeChanged { resized++ } else Modifier)) {
                when (item) {
                    is ChatItem.User -> UserBubble(item, onResend, onEdit, onDiscard)
                    is ChatItem.Assistant ->
                        AssistantBlock(
                            item, labels, onRetry, onOpenUrl, onShowSources, onAllow, onDeny, places.getOrPut(item.key) { BlockPlaces() },
                            onShowHealth, aloud,
                        )
                }
            }
        }
    }
    // Older text does not end at a hard edge under the header.
    val ground = MaterialTheme.colorScheme.background
    val above by remember { derivedStateOf { list.canScrollBackward } }
    if (above) Spacer(Modifier.fillMaxWidth().height(20.dp).background(Brush.verticalGradient(listOf(ground, ground.copy(alpha = 0f)))))
    ToEnd(
        visible = !follow && list.canScrollForward, running = state.running,
        onClick = {
            follow = true
            scope.launch { list.scrollToEnd(newestIndex) }
        },
        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
    )
    }
}

/** Back to the newest text, for a reader who has scrolled away. The stone in it climbs while an answer is being written. */
@Composable
private fun ToEnd(visible: Boolean, running: Boolean, onClick: () -> Unit, modifier: Modifier) {
    AnimatedVisibility(
        visible, modifier, enter = scaleIn(Motion.quick(), 0.7f) + fadeIn(Motion.fade()), exit = scaleOut(Motion.quick(), 0.7f) + fadeOut(Motion.fade()),
    ) {
        val source = remember { MutableInteractionSource() }
        Surface(
            onClick, Modifier.heightIn(min = 48.dp).sinks(source, 0.94f), shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.inverseSurface, contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shadowElevation = 3.dp, interactionSource = source,
        ) {
            Row(Modifier.padding(start = 14.dp, end = 18.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                if (running) ClimbingStone(height = 16.dp, color = MaterialTheme.colorScheme.inversePrimary)
                else Icon(Icons.Filled.ArrowDownward, null, Modifier.size(18.dp))
                Text(stringResource(R.string.chat_to_end), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** A message that comes while the chat is open rises into its place. Only its drawing moves, never the text around it. */
@Composable
private fun Modifier.arrives(fresh: Boolean): Modifier {
    if (!fresh || LocalStill.current) return this
    val shown = remember { Animatable(0f) }
    LaunchedEffect(Unit) { shown.animateTo(1f, Motion.settle()) }
    return graphicsLayer {
        alpha = shown.value.coerceIn(0f, 1f)
        translationY = (1 - shown.value) * 28.dp.toPx()
    }
}

/** To the very end of the list: the last item is scrolled until its own end is at the bottom edge. */
private suspend fun LazyListState.scrollToEnd(lastIndex: Int) {
    withFrameNanos { } // never inside a layout pass: scrolling remeasures the list
    scrollToItem(lastIndex)
    scrollBy(1_000_000f)
}

@Composable
private fun LoadingChat() {
    // What the phone already has is there at once; only a wait worth mentioning is mentioned.
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(350)
        slow = true
    }
    if (!slow) return
    Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        ClimbingStone(height = 40.dp)
        Text(stringResource(R.string.chat_loading), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.stone.muted)
    }
}

@Composable
private fun LoadFailedChat(onReload: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text(stringResource(R.string.chat_load_failed), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Text(
            stringResource(R.string.chat_load_failed_body), Modifier.padding(top = 8.dp, bottom = 20.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.stone.muted, textAlign = TextAlign.Center,
        )
        StoneButton(stringResource(R.string.chat_retry), onReload, kind = ButtonKind.QUIET)
    }
}

/** A new conversation: the stone waits at the foot of the hill, and three ways to begin besides typing. */
@Composable
private fun EmptyChat(state: ChatUiState, onPhoto: () -> Unit, onFile: () -> Unit, onWeb: () -> Unit, onServer: () -> Unit) {
    val still = LocalStill.current
    val toy = rememberStoneToy(if (still) 0.16f else 0f)
    LaunchedEffect(toy.taken) { if (!toy.taken) toy.climb.animateTo(0.16f, spring(dampingRatio = 0.75f, stiffness = 60f)) }
    // The keyboard takes half of the room: the hill gives way, so that the words and the three beginnings stay in view.
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val tall by animateDpAsState(if (typing) 136.dp else 248.dp, if (still) snap() else Motion.settle(), label = "hill")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Hillside({ toy.climb.value }, Modifier.fillMaxWidth().height(tall), fadeTop = true, toy = toy)
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 20.dp), Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.chat_empty_title), style = MaterialTheme.typography.headlineMedium)
            val eyes = state.models.filter { it.vision }.singleOrNull()?.name?.takeIf { it != state.model }
            val lines = listOfNotNull(
                state.model?.let { stringResource(R.string.chat_empty_model, it) },
                eyes?.takeIf { !state.server }?.let { stringResource(R.string.chat_empty_vision, it) },
                if (state.server) stringResource(R.string.chat_empty_server) else null,
            )
            Text(
                lines.joinToString(" ").ifBlank { stringResource(R.string.chat_empty_body) },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow(
            Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StoneButton(stringResource(R.string.chat_start_photo), onPhoto, kind = ButtonKind.QUIET, icon = Icons.Outlined.Image)
            StoneButton(stringResource(R.string.chat_start_file), onFile, kind = ButtonKind.QUIET, icon = Icons.Outlined.Description)
            if (!state.web) StoneButton(stringResource(R.string.chat_start_web), onWeb, kind = ButtonKind.QUIET, icon = Icons.Outlined.Language)
            if (!state.server) StoneButton(stringResource(R.string.chat_start_server), onServer, kind = ButtonKind.QUIET, icon = Icons.Outlined.Dns)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun ModelSheet(models: List<ModelInfo>, selected: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text(
            stringResource(R.string.chat_model_pick), Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            style = MaterialTheme.typography.headlineSmall,
        )
        if (models.isEmpty()) {
            Text(
                stringResource(R.string.chat_model_empty), Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.stone.muted,
            )
        }
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            itemsIndexed(models, key = { _, model -> model.name }) { index, model ->
                val chosen = model.name == selected
                Surface(
                    Modifier.fillMaxWidth(), groupShape(index, models.size),
                    if (chosen) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                    if (chosen) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                ) {
                    Row(
                        Modifier
                            .selectable(chosen, role = Role.RadioButton) {
                                onPick(model.name)
                                onDismiss()
                            }
                            .heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
                    ) {
                        StatusDot(modelDotColor(model.state))
                        Column(Modifier.weight(1f)) {
                            Text(model.name, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                listOfNotNull(
                                    modelStateText(model.state),
                                    if (model.vision) stringResource(R.string.models_kind_vision) else stringResource(R.string.models_kind_text),
                                ).joinToString(", "),
                                style = MaterialTheme.typography.bodySmall, color = LocalContentColor.current.copy(alpha = 0.75f),
                            )
                        }
                        if (chosen) Icon(Icons.Outlined.Check, null)
                    }
                }
            }
        }
    }
}

@Composable
private fun SourcesSheet(sources: List<SourceDto>, onOpenUrl: (String) -> Unit, onDismiss: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text(
            stringResource(R.string.chat_sources_title), Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            style = MaterialTheme.typography.headlineSmall,
        )
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sources, key = { it.n }) { SourceCard(it, Modifier.fillMaxWidth(), onOpenUrl) }
        }
    }
}
