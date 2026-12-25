@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package net.sisyphos.app.ui.conversations

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import kotlin.math.exp
import kotlinx.coroutines.flow.first
import net.sisyphos.app.R
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.chat.RunStatus
import net.sisyphos.app.ui.chat.StageLabels
import net.sisyphos.app.ui.components.ConnectionLine
import net.sisyphos.app.ui.components.GroupTitle
import net.sisyphos.app.ui.components.News
import net.sisyphos.app.ui.components.PageBar
import net.sisyphos.app.ui.components.PageTitle
import net.sisyphos.app.ui.components.pastTitle
import net.sisyphos.app.ui.components.rememberNow
import net.sisyphos.app.ui.components.sinks
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.stone.Hillside
import net.sisyphos.app.ui.stone.SkyUnderStatusBar
import net.sisyphos.app.ui.stone.rememberStoneToy
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone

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
    val list = rememberLazyListState()
    val search = @Composable {
        IconButton(onClick = { viewModel.setSearching(true) }) { Icon(Icons.Outlined.Search, stringResource(R.string.chats_search)) }
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize()) {
            AnimatedVisibility(
                state.searching, enter = expandVertically(Motion.settle()) + fadeIn(Motion.slowFade()),
                exit = shrinkVertically(Motion.settle()) + fadeOut(Motion.fade()),
            ) { SearchField(state.query, viewModel::setQuery, onClose = { viewModel.setSearching(false) }) }
            val pull = rememberPullToRefreshState()
            val pulled = rememberPulled(pull, state.refreshing)
            val pulling by remember { derivedStateOf { pull.distanceFraction > 0f } }
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = viewModel::refresh,
                modifier = Modifier.weight(1f),
                state = pull,
                indicator = {
                    // Above the hill the stone does it: pulled down with the list, it climbs again while the list is fetched.
                    if (state.searching) PullToRefreshDefaults.Indicator(
                        pull, state.refreshing, Modifier.align(Alignment.TopCenter).statusBarsPadding(),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, color = MaterialTheme.colorScheme.primary,
                    )
                },
            ) {
                RowList(
                    state = state,
                    list = list,
                    pulling = pulling,
                    head = if (state.searching) null else ({ Head(connection, state.rows.any { it.status is RowStatus.Running }, state.refreshing, pulled, list, search) }),
                    onOpen = onOpen,
                    onLoadMore = viewModel::loadMore,
                    onRename = { renaming = it },
                    onDelete = { deleting = it },
                )
                if (!state.searching && !list.pastTitle()) SkyUnderStatusBar()
                PageBar(!state.searching && list.pastTitle(), stringResource(R.string.nav_chats)) { search() }
            }
        }
        NewChat(list, onNew, Modifier.align(Alignment.BottomEnd).padding(16.dp))
        News(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 80.dp))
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
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.chats_cancel)) } },
        )
    }
}

/** How far the list is pulled down, 1 where letting go fetches it again; back to 0 as soon as that has begun. */
@Composable
private fun rememberPulled(pull: PullToRefreshState, refreshing: Boolean): () -> Float {
    var used by remember { mutableStateOf(false) }
    LaunchedEffect(refreshing) {
        if (refreshing) used = true
        else {
            snapshotFlow { pull.distanceFraction }.first { it < 0.01f }
            used = false
        }
    }
    val counts = animateFloatAsState(if (used) 0f else 1f, if (used) spring(dampingRatio = 0.9f, stiffness = 60f) else snap(), label = "pulled")
    return remember(pull) { { counts.value * pull.distanceFraction.coerceAtLeast(0f) } }
}

/**
 * The hill above the conversations, under the sky of now. Where the stone is tells how the server is doing: at the top
 * when it is ready, on its way while it writes an answer, at the foot while the phone cannot reach it. It can be pushed.
 */
@Composable
private fun Head(
    connection: ConnectionState, writing: Boolean, refreshing: Boolean, pulled: () -> Float, list: LazyListState, actions: @Composable () -> Unit,
) {
    val still = LocalStill.current
    val connected = connection is ConnectionState.Connected
    val busy = (writing && connected) || refreshing
    val rest = if (connected) 1f else 0f
    val toy = rememberStoneToy(if (busy) 0.35f else rest)
    val climb = toy.climb
    LaunchedEffect(connected, busy, toy.taken) {
        if (toy.taken) return@LaunchedEffect
        if (busy && !still) {
            while (true) {
                climb.animateTo(0.86f, tween(5_200, easing = LinearOutSlowInEasing))
                climb.animateTo(0.30f, tween(1_300, easing = FastOutLinearInEasing))
            }
        } else if (still) {
            climb.snapTo(if (busy) 0.6f else rest)
        } else {
            climb.animateTo(rest, spring(dampingRatio = 0.9f, stiffness = 18f))
        }
    }
    val tall = with(LocalDensity.current) { 184.dp.toPx() }
    Column {
        Hillside(
            climb = { climb.value * (1 - pulled().coerceAtMost(1f)) },
            modifier = Modifier.fillMaxWidth().layout { measurable, constraints ->
                // The hill gives way under the pull, less and less.
                val height = (184.dp + 64.dp * (1 - exp(-1.2f * pulled()))).roundToPx()
                val scene = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
                layout(scene.width, height) { scene.place(0, 0) }
            },
            working = busy,
            sunk = { if (list.firstVisibleItemIndex == 0) list.firstVisibleItemScrollOffset / tall else 0f },
            toy = toy,
        )
        PageTitle(stringResource(R.string.nav_chats), Modifier.padding(bottom = 20.dp), actions = { actions() }, line = { ConnectionLine(connection) })
    }
}

/** Says what it does while the list is at its start and makes room for the list once it is scrolled. */
@Composable
private fun NewChat(list: LazyListState, onNew: () -> Unit, modifier: Modifier) {
    val atStart by remember(list) { derivedStateOf { list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset < 120 } }
    val source = remember { MutableInteractionSource() }
    val label = stringResource(R.string.chats_new)
    ExtendedFloatingActionButton(
        onClick = onNew,
        expanded = atStart,
        icon = { Icon(Icons.Outlined.Add, label) },
        text = { Text(label) },
        modifier = modifier.sinks(source, 0.95f),
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        elevation = FloatingActionButtonDefaults.elevation(3.dp, 1.dp, 3.dp, 3.dp),
        interactionSource = source,
    )
}

@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit, onClose: () -> Unit) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { focus.requestFocus() }
    Row(
        Modifier
            .statusBarsPadding()
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .heightIn(min = 52.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.large)
            .padding(end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.chats_search_close))
        }
        BasicTextField(
            value = query,
            onValueChange = onQuery,
            modifier = Modifier.weight(1f).focusRequester(focus),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(stringResource(R.string.chats_search), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.stone.muted)
                    }
                    inner()
                }
            },
        )
    }
}

@Composable
private fun RowList(
    state: ConversationsUiState,
    list: LazyListState,
    pulling: Boolean,
    head: (@Composable () -> Unit)?,
    onOpen: (String) -> Unit,
    onLoadMore: () -> Unit,
    onRename: (ConversationRow) -> Unit,
    onDelete: (ConversationRow) -> Unit,
) {
    if (state.rows.isEmpty()) {
        // scrollable, so that a pull on an empty list still refreshes it
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            head?.invoke()
            if (state.loaded) EmptyList(searching = state.query.isNotBlank())
        }
        return
    }
    val nowMs by rememberNow(everyMs = 30_000)
    val now = Instant.ofEpochMilli(nowMs)
    val zone = remember { ZoneId.systemDefault() }
    val (today, earlier) = state.rows.partition { TimeLabels.isToday(it.updatedAt, now, zone) }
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
    // Rows glide to a new place by themselves, but under the pull of a finger they keep to the hill above them.
    val placement = if (pulling) null else Motion.slide
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 96.dp)) {
        if (head != null) item(key = "head", contentType = "head") { head() }
        listOf(R.string.chats_today to today, R.string.chats_earlier to earlier).forEach { (title, rows) ->
            if (rows.isEmpty()) return@forEach
            item(key = title, contentType = "title") {
                GroupTitle(stringResource(title), Modifier.animateItem(placementSpec = placement).padding(start = 16.dp, top = if (title == R.string.chats_today) 0.dp else 16.dp))
            }
            items(rows, key = { it.id }, contentType = { "row" }) {
                ConversationItem(
                    it, now, zone, words, labels, onOpen, onRename, onDelete,
                    Modifier.padding(horizontal = 8.dp).animateItem(fadeInSpec = Motion.slowFade(), placementSpec = placement, fadeOutSpec = Motion.fade()),
                )
            }
        }
    }
}

@Composable
private fun EmptyList(searching: Boolean) {
    Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(if (searching) R.string.chats_no_match else R.string.chats_empty_title),
            style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onBackground,
        )
        if (!searching) {
            Text(
                stringResource(R.string.chats_empty_body), style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
    modifier: Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val dismiss = rememberSwipeToDismissBoxState(
        confirmValueChange = {
            if (it == SwipeToDismissBoxValue.EndToStart) {
                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                onDelete(row)
            }
            false // the row stays until the confirmation dialog deletes it
        },
    )
    val shape = MaterialTheme.shapes.medium
    SwipeToDismissBox(
        state = dismiss,
        modifier = modifier,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Box(
                Modifier.fillMaxSize().padding(vertical = 2.dp).background(MaterialTheme.colorScheme.errorContainer, shape).padding(end = 24.dp),
                contentAlignment = Alignment.CenterEnd,
            ) { Icon(Icons.Outlined.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer) }
        },
    ) {
        var menu by remember { mutableStateOf(false) }
        Box(Modifier.background(MaterialTheme.colorScheme.background)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .combinedClickable(
                        onClick = { onOpen(row.id) },
                        onLongClick = { menu = true },
                    )
                    .heightIn(min = 72.dp)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.weight(1f).alignByBaseline()) {
                        Text(
                            row.title.ifBlank { stringResource(R.string.chats_untitled) },
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        TimeLabels.row(row.updatedAt, now, zone, words), Modifier.alignByBaseline(),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.stone.muted,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatusLine(row, labels, Modifier.weight(1f))
                    row.model?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.stone.muted, maxLines = 1)
                    }
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, shape = shape) {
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
                    leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                    onClick = {
                        menu = false
                        onDelete(row)
                    },
                )
            }
        }
    }
}

/** The second line of a row: what is happening to the conversation, or how its last message begins. */
@Composable
private fun StatusLine(row: ConversationRow, labels: StageLabels, modifier: Modifier) {
    val line = MaterialTheme.typography.bodyMedium
    when (val status = row.status) {
        is RowStatus.Running -> Row(modifier, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            ClimbingStone(height = 14.dp)
            Text(
                RunStatus(status.stage, status.detail).text(labels), style = line, color = MaterialTheme.stone.working,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        RowStatus.FailedAnswer, RowStatus.FailedSend -> Text(
            stringResource(if (status == RowStatus.FailedSend) R.string.chats_failed_send else R.string.chats_failed_answer),
            modifier, style = line, color = MaterialTheme.colorScheme.error, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        RowStatus.None -> Text(
            row.preview, modifier, style = line, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun RenameDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chats_rename_title)) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (text.isNotBlank()) onSave(text) }),
            )
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }, enabled = text.isNotBlank()) { Text(stringResource(R.string.chats_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.chats_cancel)) } },
    )
}
