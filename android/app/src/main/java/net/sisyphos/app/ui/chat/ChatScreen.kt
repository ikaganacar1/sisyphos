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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
    val errors = errorMessages()
    val linkError = stringResource(R.string.chat_err_open_link)
    LaunchedEffect(viewModel) {
        viewModel.effects.collect {
            when (it) {
                ChatEvent.Left -> onBack()
                is ChatEvent.Error -> snackbar.showSnackbar(errors(it.error))
            }
        }
    }
    val scope = rememberCoroutineScope()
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
) {
    val labels = StageLabels(
        stringResource(R.string.stage_queued),
        stringResource(R.string.stage_loading_model),
        stringResource(R.string.stage_searching),
        stringResource(R.string.stage_reading),
        stringResource(R.string.stage_generating),
        waitingTool = stringResource(R.string.stage_waiting_tool),
    )
    if (state.items.isEmpty()) {
        EmptyChat()
        return
    }
    val newestFirst = remember(state.items) { state.items.asReversed() }
    val list = rememberLazyListState()
    val nearEnd by remember {
        derivedStateOf {
            val info = list.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: 0) >= info.totalItemsCount - 3
        }
    }
    LaunchedEffect(nearEnd, state.hasMore) { if (nearEnd && state.hasMore) onLoadOlder() }
    LaunchedEffect(newestFirst.firstOrNull()?.key) { list.animateScrollToItem(0) }
    LazyColumn(
        state = list,
        reverseLayout = true,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        items(newestFirst, key = { it.key }) { item ->
            when (item) {
                is ChatItem.User -> UserBubble(item, onResend)
                is ChatItem.Assistant -> AssistantBlock(item, labels, onRetry, onOpenUrl, onShowSources, onAllow, onDeny)
            }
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
