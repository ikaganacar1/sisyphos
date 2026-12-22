package net.sisyphos.app.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.sisyphos.app.R
import net.sisyphos.app.ui.components.MiniSpinner
import net.sisyphos.app.ui.components.Tones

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
    onAttach: () -> Unit,
    onRemoveAttachment: (Long) -> Unit,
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
            .background(MaterialTheme.colorScheme.surface)
            .navigationBarsPadding()
            .imePadding()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (state.attachments.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.attachments, key = { it.localId }) { AttachmentChip(it, onRemoveAttachment) }
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .background(MaterialTheme.colorScheme.background, RoundedCornerShape(24.dp))
                .border(1.dp, Tones.ChipBorder, RoundedCornerShape(24.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            CompositionLocalProvider(LocalClipboard provides watched) {
            BasicTextField(
                value = text,
                onValueChange = {
                    text = it
                    val pasted = lastRead[0] != 0L && System.nanoTime() - lastRead[0] < PASTE_WINDOW_NS
                    lastRead[0] = 0L
                    onDraft(it, pasted)
                },
                modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, color = Tones.BodyText),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                maxLines = 6,
                decorationBox = { inner ->
                    if (text.isEmpty()) {
                        Text(
                            stringResource(R.string.chat_input_hint),
                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    inner()
                },
            )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IconButton(onClick = onAttach, modifier = Modifier.size(44.dp)) {
                Icon(Icons.Outlined.AttachFile, stringResource(R.string.chat_attach), tint = Tones.SoftText)
            }
            WebToggle(state.web, onToggleWeb)
            if (state.toolsAvailable) ToolsToggle(state.tools, onToggleTools)
            Box(Modifier.weight(1f))
            if (state.activeRunId != null) {
                RoundButton(onClick = onStop, enabled = true, label = stringResource(R.string.chat_stop)) {
                    Icon(Icons.Filled.Stop, null, modifier = Modifier.size(22.dp))
                }
            } else {
                RoundButton(
                    onClick = {
                        onDraft(text, false)
                        onSend()
                    },
                    enabled = text.isNotBlank() && !state.running && state.attachments.none { it.uploading },
                    label = stringResource(R.string.chat_send),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Send, null, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun RoundButton(onClick: () -> Unit, enabled: Boolean, label: String, icon: @Composable () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label },
        shape = CircleShape,
        color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Box(contentAlignment = Alignment.Center) { icon() }
    }
}

@Composable
private fun WebToggle(on: Boolean, onToggle: () -> Unit) {
    val label = stringResource(R.string.chat_web)
    Box(
        Modifier
            .height(44.dp)
            // One switch for the screen reader: its name is the label inside, its state on/off.
            .toggleable(value = on, role = Role.Switch, onValueChange = { onToggle() }),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.height(34.dp),
            shape = RoundedCornerShape(17.dp),
            color = if (on) Tones.AmberSurface else Color.Transparent,
            border = BorderStroke(1.dp, if (on) Tones.AmberBorder else Tones.ChipBorder),
        ) {
            Row(
                Modifier.padding(start = 10.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Outlined.Language,
                    null,
                    tint = if (on) MaterialTheme.colorScheme.primary else Tones.SoftText,
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                    color = if (on) MaterialTheme.colorScheme.primary else Tones.SoftText,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun ToolsToggle(on: Boolean, onToggle: () -> Unit) {
    val label = stringResource(R.string.composer_tools)
    Box(
        Modifier
            .height(44.dp)
            // One switch for the screen reader: its name is the label inside, its state on/off.
            .toggleable(value = on, role = Role.Switch, onValueChange = { onToggle() }),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.height(34.dp),
            shape = RoundedCornerShape(17.dp),
            color = if (on) Tones.AmberSurface else Color.Transparent,
            border = BorderStroke(1.dp, if (on) Tones.AmberBorder else Tones.ChipBorder),
        ) {
            Row(
                Modifier.padding(start = 10.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Outlined.Build,
                    null,
                    tint = if (on) MaterialTheme.colorScheme.primary else Tones.SoftText,
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                    color = if (on) MaterialTheme.colorScheme.primary else Tones.SoftText,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun AttachmentChip(file: AttachmentUi, onRemove: (Long) -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.background,
        border = BorderStroke(1.dp, Tones.CardBorder),
    ) {
        Row(
            Modifier.height(40.dp).padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (file.uploading) MiniSpinner()
            Text(
                file.name.ifBlank { "…" },
                style = MaterialTheme.typography.bodySmall,
                color = Tones.SoftText,
                maxLines = 1,
                modifier = Modifier.widthIn(max = 160.dp),
            )
            IconButton(onClick = { onRemove(file.localId) }, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Outlined.Close, stringResource(R.string.chat_attach_remove), modifier = Modifier.size(16.dp))
            }
        }
    }
}
