package net.sisyphos.app.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.sisyphos.app.R
import net.sisyphos.app.ui.components.sinks
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone
import net.sisyphos.app.voice.DictationState

/** An edit this soon after the clipboard was read is the paste. */
private const val PASTE_WINDOW_NS = 1_500_000_000L

/** The message composer (mockups 3 and 4): text field, then attach, web toggle and send or stop. */
@Composable
fun Composer(
    state: ChatUiState,
    onDraft: (String, Boolean) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onToggleWeb: () -> Unit,
    onToggleTools: () -> Unit,
    onToggleServer: () -> Unit,
    onAttach: () -> Unit,
    onRemoveAttachment: (Long) -> Unit,
    /** Null while the server has no voice: then there is no microphone. */
    mic: MicControls? = null,
) {
    // The field keeps its own text so typing never waits for the ViewModel. A draft the ViewModel replaced
    // (cleared on send, restored after a failed send, text shared from another app) bumps draftVersion.
    var text by rememberSaveable { mutableStateOf(state.draft) }
    // Whatever the field reads from the clipboard is a paste, of any length: the clipboard it uses reports the read, and
    // the edit that follows within a moment is marked. (The toolbar also reads it to decide whether to offer "Yapıştır";
    // marking a character typed right after that is the safe side.)
    val clipboard = LocalClipboard.current
    val lastRead = remember { longArrayOf(0L) }
    val watched = remember(clipboard) {
        object : Clipboard {
            override val nativeClipboard get() = clipboard.nativeClipboard
            override suspend fun getClipEntry(): ClipEntry? = clipboard.getClipEntry().also { lastRead[0] = System.nanoTime() }
            override suspend fun setClipEntry(clipEntry: ClipEntry?) = clipboard.setClipEntry(clipEntry)
        }
    }
    LaunchedEffect(state.draftVersion) {
        if (state.draftVersion > 0) text = state.draft
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            .imePadding()
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp)
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(28.dp))
            .animateContentSize(Motion.settle()),
    ) {
        if (mic != null && mic.state != DictationState.Off) return@Column MicPanel(mic)
        if (state.attachments.isNotEmpty()) {
            LazyRow(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.attachments, key = { it.localId }) {
                    AttachmentChip(it, onRemoveAttachment, Modifier.animateItem(placementSpec = Motion.slide))
                }
            }
        }
        CompositionLocalProvider(LocalClipboard provides watched) {
            BasicTextField(
                value = text,
                onValueChange = {
                    text = it
                    val pasted = lastRead[0] != 0L && System.nanoTime() - lastRead[0] < PASTE_WINDOW_NS
                    lastRead[0] = 0L
                    onDraft(it, pasted)
                },
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                maxLines = 7,
                decorationBox = { inner ->
                    if (text.isEmpty()) {
                        Text(stringResource(R.string.chat_input_hint), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.stone.muted)
                    }
                    inner()
                },
            )
        }
        Row(
            Modifier.padding(start = 6.dp, end = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            IconButton(onClick = onAttach, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.Add, stringResource(R.string.chat_attach), Modifier.size(24.dp), MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // Three modes do not fit beside each other on a narrow phone or with large letters: then they slide.
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(2.dp)) {
                Toggle(stringResource(R.string.chat_web), Icons.Outlined.Language, state.web, onToggleWeb)
                Toggle(stringResource(R.string.composer_server), Icons.Outlined.Dns, state.server, onToggleServer)
                if (state.toolsAvailable) Toggle(stringResource(R.string.composer_tools), Icons.Outlined.Build, state.tools, onToggleTools)
            }
            val haptics = LocalHapticFeedback.current
            if (mic != null) IconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                    mic.start()
                },
                modifier = Modifier.size(48.dp),
            ) { Icon(Icons.Outlined.Mic, stringResource(R.string.chat_mic), Modifier.size(24.dp), MaterialTheme.colorScheme.onSurfaceVariant) }
            val stop = state.activeRunId != null
            SendButton(
                stop = stop,
                enabled = stop || (text.isNotBlank() && !state.running && state.attachments.none { it.uploading }),
                onClick = {
                    if (stop) {
                        onStop()
                    } else {
                        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onDraft(text, false)
                        onSend()
                    }
                },
            )
        }
    }
}

/** Sends; while an answer is being written the same place stops it. Its corners say which of the two it is. */
@Composable
private fun SendButton(stop: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val label = stringResource(if (stop) R.string.chat_stop else R.string.chat_send)
    val source = remember { MutableInteractionSource() }
    val scheme = MaterialTheme.colorScheme
    val corner by animateDpAsState(if (stop) 14.dp else 24.dp, Motion.settle(), label = "corner")
    val container by animateColorAsState(
        if (!enabled) scheme.surfaceContainerHighest else if (stop) scheme.tertiary else scheme.primary, Motion.fade(), label = "send",
    )
    val content by animateColorAsState(
        if (!enabled) MaterialTheme.stone.muted else if (stop) scheme.onTertiary else scheme.onPrimary, Motion.fade(), label = "send-icon",
    )
    Surface(
        onClick = onClick,
        modifier = Modifier.size(48.dp).sinks(source, 0.90f).semantics { contentDescription = label },
        enabled = enabled,
        shape = RoundedCornerShape(corner),
        color = container,
        contentColor = content,
        interactionSource = source,
    ) {
        AnimatedContent(
            stop, contentAlignment = Alignment.Center, label = "send-or-stop",
            transitionSpec = {
                (scaleIn(Motion.quick(), 0.5f) + fadeIn(Motion.fade())) togetherWith (scaleOut(Motion.quick(), 0.5f) + fadeOut(Motion.fade()))
            },
        ) { stopping ->
            Box(Modifier.size(48.dp), Alignment.Center) {
                Icon(if (stopping) Icons.Filled.Stop else Icons.Filled.ArrowUpward, null, Modifier.size(24.dp))
            }
        }
    }
}

/** A mode of the next message. One switch for the screen reader: its name is the label inside, its state on or off. */
@Composable
private fun Toggle(label: String, icon: ImageVector, on: Boolean, onToggle: () -> Unit) {
    val container by animateColorAsState(
        if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0f), Motion.fade(), label = "toggle",
    )
    val content by animateColorAsState(
        if (on) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant, Motion.fade(), label = "toggle-text",
    )
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier.height(48.dp).toggleable(on, source, indication = null, role = Role.Switch) { onToggle() }.sinks(source, 0.95f),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.height(38.dp).background(container, MaterialTheme.shapes.medium).padding(start = 10.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(icon, null, Modifier.size(19.dp), content)
            Text(label, style = MaterialTheme.typography.labelMedium, color = content)
        }
    }
}

@Composable
private fun AttachmentChip(file: AttachmentUi, onRemove: (Long) -> Unit, modifier: Modifier) {
    Row(
        modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.medium).padding(start = 14.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) {
        if (file.uploading) ClimbingStone(height = 16.dp)
        Text(
            file.name.ifBlank { "…" }, Modifier.widthIn(max = 180.dp), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        IconButton(onClick = { onRemove(file.localId) }) {
            Icon(Icons.Outlined.Close, stringResource(R.string.chat_attach_remove), Modifier.size(18.dp), MaterialTheme.stone.muted)
        }
    }
}
