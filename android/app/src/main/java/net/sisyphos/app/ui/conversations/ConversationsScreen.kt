@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package net.sisyphos.app.ui.conversations

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import net.sisyphos.app.R
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.chat.RunStatus
import net.sisyphos.app.ui.chat.StageLabels
import net.sisyphos.app.ui.components.ConnectionChip
import net.sisyphos.app.ui.components.MiniSpinner
import net.sisyphos.app.ui.components.Tones

@Composable
fun ConversationsScreen(
    viewModel: ConversationsViewModel,
    connection: ConnectionState,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val refreshError = stringResource(R.string.chats_err_refresh)
    val renameError = stringResource(R.string.chats_err_rename)
    val deleteError = stringResource(R.string.chats_err_delete)
    LaunchedEffect(viewModel) {
        viewModel.events.collect {
            snackbar.showSnackbar(
                when (it) {
                    ListError.REFRESH -> refreshError
                    ListError.RENAME -> renameError
                    ListError.DELETE -> deleteError
                },
            )
        }
    }
    var renaming by remember { mutableStateOf<ConversationRow?>(null) }
    var deleting by remember { mutableStateOf<ConversationRow?>(null) }
    val untitled = stringResource(R.string.chats_untitled)

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Header(state, connection, viewModel::setQuery, viewModel::setSearching)
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = viewModel::refresh,
                modifier = Modifier.weight(1f),
            ) {
                RowList(
                    state = state,
                    onOpen = onOpen,
                    onLoadMore = viewModel::loadMore,
                    onRename = { renaming = it },
                    onDelete = { deleting = it },
                )
            }
        }
        ExtendedFloatingActionButton(
            onClick = onNew,
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            shape = RoundedCornerShape(16.dp),
            icon = { Icon(Icons.Outlined.Edit, contentDescription = stringResource(R.string.chats_new), modifier = Modifier.size(20.dp)) },
            text = { Text(stringResource(R.string.chats_new), fontWeight = FontWeight.SemiBold) },
        )
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 88.dp))
    }

    renaming?.let { row ->
        key(row.id) {
        RenameDialog(
            initial = row.title.ifBlank { "" },
            onDismiss = { renaming = null },
            onSave = {
                viewModel.rename(row.id, it)
                renaming = null
            },
        )
        }
    }
    deleting?.let { row ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.chats_delete_title)) },
            text = { Text(stringResource(R.string.chats_delete_body, row.title.ifBlank { untitled })) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(row.id)
                    deleting = null
                }) { Text(stringResource(R.string.chats_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.chats_cancel)) }
            },
        )
    }
}

@Composable
private fun Header(
    state: ConversationsUiState,
    connection: ConnectionState,
    onQuery: (String) -> Unit,
    onSearching: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(64.dp).padding(start = 20.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (state.searching) {
            val focus = remember { FocusRequester() }
            val keyboard = LocalSoftwareKeyboardController.current
            LaunchedEffect(Unit) { focus.requestFocus() }
            OutlinedTextField(
                value = state.query,
                onValueChange = onQuery,
                modifier = Modifier.weight(1f).focusRequester(focus),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.chats_search)) },
                shape = RoundedCornerShape(24.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            )
            IconButton(onClick = { onSearching(false) }) {
                Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.chats_search_close))
            }
        } else {
            Text(
                stringResource(R.string.nav_chats),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { onSearching(true) }) {
                Icon(Icons.Outlined.Search, contentDescription = stringResource(R.string.chats_search))
            }
            ConnectionChip(connection)
        }
    }
}

@Composable
private fun RowList(
    state: ConversationsUiState,
    onOpen: (String) -> Unit,
    onLoadMore: () -> Unit,
    onRename: (ConversationRow) -> Unit,
    onDelete: (ConversationRow) -> Unit,
) {
    if (state.rows.isEmpty()) {
        EmptyList(searching = state.query.isNotBlank(), loaded = state.loaded)
        return
    }
    val today = state.rows.filter { it.today }
    val earlier = state.rows.filterNot { it.today }
    val now = remember(state.rows) { Instant.now() }
    val zone = remember { ZoneId.systemDefault() }
    val words = TimeWords(
        stringResource(R.string.time_now),
        stringResource(R.string.time_minutes),
        stringResource(R.string.time_yesterday),
    )
    val labels = StageLabels(
        stringResource(R.string.stage_queued),
        stringResource(R.string.stage_loading_model),
        stringResource(R.string.stage_searching),
        stringResource(R.string.stage_reading),
        stringResource(R.string.stage_generating),
        waitingTool = stringResource(R.string.stage_waiting_tool),
    )
    val list = rememberLazyListState()
    val nearEnd by remember(list) {
        derivedStateOf {
            val info = list.layoutInfo
            info.totalItemsCount > 0 && (info.visibleItemsInfo.lastOrNull()?.index ?: 0) >= info.totalItemsCount - 5
        }
    }
    // Keyed on the cursor too: a page of conversations that were cached already leaves the list as it was.
    LaunchedEffect(nearEnd, state.rows.size, state.cursor, state.loadingMore) {
        if (nearEnd && state.cursor != null && !state.loadingMore) onLoadMore()
    }
    LazyColumn(Modifier.fillMaxSize(), state = list,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 96.dp)) {
        if (today.isNotEmpty()) {
            item(key = "h-today") { GroupHeader(stringResource(R.string.chats_today), first = true) }
            items(today, key = { it.id }) { ConversationItem(it, now, zone, words, labels, onOpen, onRename, onDelete) }
        }
        if (earlier.isNotEmpty()) {
            item(key = "h-earlier") { GroupHeader(stringResource(R.string.chats_earlier), first = today.isEmpty()) }
            items(earlier, key = { it.id }) { ConversationItem(it, now, zone, words, labels, onOpen, onRename,
                onDelete) }
        }
    }
}

@Composable
private fun GroupHeader(text: String, first: Boolean) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = if (first) 10.dp else 14.dp, bottom = 4.dp),
    )
}

@Composable
private fun EmptyList(searching: Boolean, loaded: Boolean) {
    if (!loaded) return
    Column(
        // scrollable, so that a pull on an empty list still refreshes it
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(if (searching) R.string.chats_no_match else R.string.chats_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        if (!searching) {
            Text(
                stringResource(R.string.chats_empty_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun ConversationItem(
    row: ConversationRow,
    now: Instant,
    zone: ZoneId,
    words: TimeWords,
    labels: StageLabels,
    onOpen: (String) -> Unit,
    onRename: (ConversationRow) -> Unit,
    onDelete: (ConversationRow) -> Unit,
) {
    val dismiss = rememberSwipeToDismissBoxState(
        confirmValueChange = {
            if (it == SwipeToDismissBoxValue.EndToStart) onDelete(row)
            false // the row stays until the confirmation dialog deletes it
        },
    )
    SwipeToDismissBox(
        state = dismiss,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Box(
                Modifier.fillMaxSize()
                    .background(MaterialTheme.colorScheme.error.copy(alpha = 0.85f))
                    .padding(end = 24.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(Icons.Outlined.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.onError)
            }
        },
    ) {
        var menu by remember { mutableStateOf(false) }
        Box(Modifier.background(MaterialTheme.colorScheme.background)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .combinedClickable(onClick = { onOpen(row.id) }, onLongClick = { menu = true })
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        row.title.ifBlank { stringResource(R.string.chats_untitled) },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        TimeLabels.row(row.updatedAt, now, zone, words),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusLine(row, labels, Modifier.weight(1f))
                    row.model?.let { ModelBadge(it) }
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chats_rename)) },
                    leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                    onClick = {
                        menu = false
                        onRename(row)
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chats_delete), color = MaterialTheme.colorScheme.error) },
                    leadingIcon = {
                        Icon(Icons.Outlined.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    },
                    onClick = {
                        menu = false
                        onDelete(row)
                    },
                )
            }
        }
    }
    HorizontalDivider(color = Tones.Divider)
}

@Composable
private fun StatusLine(row: ConversationRow, labels: StageLabels, modifier: Modifier) {
    val line = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp)
    when (val status = row.status) {
        is RowStatus.Running -> Row(modifier, verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MiniSpinner()
            Text(
                RunStatus(status.stage, status.detail).text(labels),
                style = line,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        RowStatus.FailedAnswer, RowStatus.FailedSend -> Row(
            modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Outlined.ErrorOutline, contentDescription = null, tint = Tones.Red,
                modifier = Modifier.size(14.dp))
            Text(
                stringResource(
                    if (status == RowStatus.FailedSend) R.string.chats_failed_send else R.string.chats_failed_answer,
                ),
                style = line,
                color = Tones.Red,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        RowStatus.None -> Text(
            row.preview,
            modifier = modifier,
            style = line,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ModelBadge(name: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, Tones.ChipBorder),
    ) {
        Text(
            name,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelMedium,
            color = Tones.SoftText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RenameDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chats_rename_title)) },
        text = {
            OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }, enabled = text.isNotBlank()) {
                Text(stringResource(R.string.chats_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.chats_cancel)) } },
    )
}
