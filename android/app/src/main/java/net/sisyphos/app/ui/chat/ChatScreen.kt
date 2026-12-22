@file:OptIn(ExperimentalMaterial3Api::class)

package net.sisyphos.app.ui.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.LocalContentColor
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.filter
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.layout.onSizeChanged
import android.widget.Toast
import androidx.lifecycle.compose.LifecycleResumeEffect
import net.sisyphos.app.ui.components.MiniSpinner
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import net.sisyphos.app.R
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.api.SourceDto
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.components.ConnectionBanner
import net.sisyphos.app.ui.components.PillChip
import net.sisyphos.app.ui.components.Tones

@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    connection: ConnectionState,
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
    val openUrl: (String) -> Unit = { url ->
        if (!openWebUrl(context, url)) scope.launch { snackbar.showSnackbar(linkError) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.attach(it.toString()) }
    }
    var modelSheet by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf<List<SourceDto>?>(null) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Header(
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
            )
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
        }
        Composer(
            state = state,
            onDraft = viewModel::setDraft,
            onSend = viewModel::send,
            onStop = viewModel::stop,
            onToggleWeb = viewModel::toggleWeb,
            onToggleTools = viewModel::toggleTools,
            onAttach = { picker.launch(arrayOf("image/*", "application/pdf", "text/*")) },
            onRemoveAttachment = viewModel::removeAttachment,
        )
    }
    }

    if (modelSheet) {
        ModelSheet(state.models, state.model, onPick = { viewModel.selectModel(it) },
            onDismiss = { modelSheet = false })
    }
    sources?.let { list -> SourcesSheet(list, openUrl, onDismiss = { sources = null }) }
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
            Modifier.fillMaxWidth().height(56.dp).padding(start = 6.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.chat_back))
            }
            Text(
                title.ifBlank { stringResource(R.string.chats_untitled) },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val stateText = modelStateText(modelState)
            Box(
                Modifier.heightIn(min = 44.dp).clickable(onClick = onModel),
                contentAlignment = Alignment.Center,
            ) {
                PillChip(
                    label = model ?: stringResource(R.string.chat_model_none),
                    dot = modelDotColor(modelState),
                    modifier = Modifier.semantics { contentDescription = "${model.orEmpty()}, $stateText" },
                )
            }
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.size(44.dp), enabled = canManage) {
                    Icon(Icons.Outlined.MoreVert, stringResource(R.string.chat_more))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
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
        HorizontalDivider(color = Tones.Divider)
    }
}

@Composable
private fun modelDotColor(state: ModelState?): Color = when (state) {
    ModelState.READY -> Tones.Green
    ModelState.LOADING, ModelState.QUEUED -> MaterialTheme.colorScheme.primary
    ModelState.FAILED -> Tones.Red
    else -> MaterialTheme.colorScheme.onSurfaceVariant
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
            ChatLoad.LOADED -> EmptyChat()
        }
        return
    }
    val lastIndex = items.lastIndex
    val last = items[lastIndex]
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
    // The place being read: the item and how far into it (as a fraction of its height, so a different width after a
    // rotation still lands on the same paragraph). Saved with the screen, so it also survives a process death.
    var anchor by rememberSaveable { mutableStateOf<String?>(null) }
    var restored by remember { mutableStateOf(false) }
    val currentItems by rememberUpdatedState(items)
    LaunchedEffect(list) {
        anchor?.takeIf { !follow }?.let { saved ->
            val key = saved.substringBeforeLast('|')
            val fraction = saved.substringAfterLast('|').toFloatOrNull() ?: 0f
            val index = currentItems.indexOfFirst { it.key == key }
            if (index >= 0) {
                // The item may still change its height for a few frames (text laid out at the new width): go on
                // until it holds still.
                var size = -1
                var still = 0
                repeat(40) {
                    list.scrollToItem(index)
                    withFrameNanos { }
                    val now = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: 0
                    list.scrollToItem(index, (fraction * now).toInt())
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
            else "${currentItems.getOrNull(first.index)?.key}|${(-first.offset).coerceAtLeast(0).toFloat() / first.size.coerceAtLeast(1)}"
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
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().nestedScroll(tracker).onSizeChanged { resized++ },
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        items(items, key = { it.key }) { item ->
            // The newest item grows as the answer streams in: while following, the end stays in view.
            Box(if (item.key == last.key) Modifier.onSizeChanged { resized++ } else Modifier) {
                when (item) {
                    is ChatItem.User -> UserBubble(item, onResend, onEdit, onDiscard)
                    is ChatItem.Assistant ->
                        AssistantBlock(item, labels, onRetry, onOpenUrl, onShowSources, onAllow, onDeny)
                }
            }
        }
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
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        MiniSpinner(size = 24.dp)
        Text(
            stringResource(R.string.chat_loading),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}

@Composable
private fun LoadFailedChat(onReload: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.chat_load_failed),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            stringResource(R.string.chat_load_failed_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
        )
        OutlinedButton(onClick = onReload, modifier = Modifier.heightIn(min = 44.dp)) {
            Text(stringResource(R.string.chat_retry))
        }
    }
}

@Composable
private fun EmptyChat() {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.chat_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            stringResource(R.string.chat_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun ModelSheet(models: List<ModelInfo>, selected: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet,
        containerColor = MaterialTheme.colorScheme.surface) {
        Text(
            stringResource(R.string.chat_model_pick),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        if (models.isEmpty()) {
            Text(
                stringResource(R.string.chat_model_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            )
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            items(models, key = { it.name }) { model ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable {
                            onPick(model.name)
                            onDismiss()
                        }
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    net.sisyphos.app.ui.components.StatusDot(modelDotColor(model.state), 8.dp)
                    Column(Modifier.weight(1f)) {
                        Text(model.name, style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            listOfNotNull(
                                modelStateText(model.state),
                                model.backend.ifBlank { null },
                                if (model.vision) stringResource(R.string.chat_model_vision) else null,
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (model.name == selected) {
                        Icon(Icons.Outlined.Check, null, tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun SourcesSheet(sources: List<SourceDto>, onOpenUrl: (String) -> Unit, onDismiss: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet,
        containerColor = MaterialTheme.colorScheme.surface) {
        Text(
            stringResource(R.string.chat_sources_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(sources, key = { it.n }) { SourceCard(it, Modifier.fillMaxWidth(), onOpenUrl) }
        }
    }
}

@Composable
private fun RenameDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chats_rename_title)) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true,
            modifier = Modifier.fillMaxWidth()) },
        confirmButton = {
            TextButton(onClick = { onSave(text) },
                enabled = text.isNotBlank()) { Text(stringResource(R.string.chats_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.chats_cancel)) } },
    )
}
