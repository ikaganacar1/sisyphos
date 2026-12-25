package net.sisyphos.app.ui.chat

import android.content.ClipData
import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.compose.MarkdownElement
import com.mikepenz.markdown.compose.components.MarkdownComponent
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import com.mikepenz.markdown.compose.elements.MarkdownParagraph
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.model.rememberMarkdownState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.sisyphos.app.R
import net.sisyphos.app.data.ChatRepository
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.ReadStatus
import net.sisyphos.app.net.api.RunStage
import net.sisyphos.app.net.api.SourceDto
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.components.sinks
import net.sisyphos.app.ui.server.HealthCard
import net.sisyphos.app.ui.server.HealthFooter
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.theme.Carved
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.Mono
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

private val UserShape = RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp)

@Composable
fun UserBubble(
    item: ChatItem.User,
    onResend: (String) -> Unit,
    onEdit: (String) -> Unit = {},
    onDiscard: (String) -> Unit = {},
) {
    val failed = item.delivery == UserDelivery.FAILED
    // A message the owner has just sent rises from the composer; one that was here before is simply here.
    val still = LocalStill.current
    val arrive = remember(item.key) { Animatable(if (item.delivery == UserDelivery.SENDING && !still) 0f else 1f) }
    LaunchedEffect(item.key) { arrive.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 300f)) }
    Column(
        Modifier.fillMaxWidth().graphicsLayer {
            translationY = (1 - arrive.value) * 56.dp.toPx()
            alpha = arrive.value.coerceIn(0f, 1f)
        },
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (item.attachmentCount > 0) {
            Row(
                Modifier
                    .background(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.shapes.medium)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.InsertDriveFile, null, Modifier.size(18.dp), MaterialTheme.stone.muted)
                Text(
                    stringResource(R.string.chat_attachment_count, item.attachmentCount), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            item.message.text,
            Modifier
                .widthIn(max = 316.dp)
                .background(if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh, UserShape)
                .padding(horizontal = 16.dp, vertical = 11.dp),
            style = MaterialTheme.typography.bodyLarge,
            color = if (failed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
        )
        when (item.delivery) {
            UserDelivery.SENDING -> Text(
                stringResource(R.string.chat_sending), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted,
            )
            UserDelivery.WAITING -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.chat_waiting), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted)
                // It is queued behind a message that did not go: the owner may take it out of the queue.
                TextButton(onClick = { onDiscard(item.message.id) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.chat_discard))
                }
            }
            UserDelivery.FAILED -> FailedSend(item, onResend, onEdit, onDiscard)
            UserDelivery.SENT -> Unit
        }
    }
}

/** The gateway's answers that the same message would get again. Any other failure is worth another try. */
internal val FINAL_REFUSALS = setOf(
    "empty_message", "invalid_request", "too_large", "model_not_found", "upload_not_found", "no_vision_model",
    "conversation_not_found", "idempotency_conflict",
)

/** Why a message did not go (the gateway's own Turkish reason when it refused it), and what can be done. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FailedSend(
    item: ChatItem.User,
    onResend: (String) -> Unit,
    onEdit: (String) -> Unit,
    onDiscard: (String) -> Unit,
) {
    val refused = item.message.errorCode in FINAL_REFUSALS
    val reason = item.message.errorMessage?.takeIf { it.isNotBlank() }
        ?: stringResource(if (refused) R.string.chat_send_refused else R.string.chat_send_unreachable)
    // What the network kept back goes by itself (ChatRepository.resumePending); the button is only for the impatient.
    val later = if (item.message.errorCode == ChatRepository.NETWORK_ERROR) stringResource(R.string.chat_send_later) else null
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(horizontalAlignment = Alignment.End) {
            Text(stringResource(R.string.chat_send_failed), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
            Text(
                listOfNotNull(reason, later).joinToString(" "), Modifier.widthIn(max = 316.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StoneButton(stringResource(R.string.chat_discard), { onDiscard(item.message.id) }, kind = ButtonKind.QUIET)
            if (item.attachmentCount == 0) {
                StoneButton(stringResource(R.string.chat_edit), { onEdit(item.message.id) }, kind = ButtonKind.QUIET)
            }
            // Only a final refusal comes back the same way; everything else (no network, a busy or restarting
            // server) can work the next time.
            if (!refused) StoneButton(stringResource(R.string.chat_resend), { onResend(item.message.id) }, icon = Icons.Outlined.Refresh)
        }
    }
}

private const val NEW_ANSWER_CHARS = 200

/** Above this many characters even a finished answer is parsed in the background (the main thread must not stall). */
internal const val IMMEDIATE_MAX_CHARS = 60_000

@Composable
fun AssistantBlock(
    item: ChatItem.Assistant,
    labels: StageLabels,
    onRetry: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onShowSources: (List<SourceDto>) -> Unit,
    onAllow: (String) -> Unit,
    onDeny: (String) -> Unit,
    places: BlockPlaces = remember { BlockPlaces() },
    onShowHealth: (HealthDto) -> Unit = {},
    aloud: ReadAloud? = null,
) {
    val text = item.message.text
    val live = item.live
    val streaming = live != null && live.stage == RunStage.GENERATING
    Column(Modifier.fillMaxWidth().onPlaced { places.item = it }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item.health?.let { health -> HealthCard(health) { onShowHealth(health) } }
        if (item.sources.isNotEmpty()) SourcesSummary(item.sources)
        if (text.isNotBlank()) {
            val shown = remember(text, item.sources) { Citations.literalBlockHtml(Citations.linkify(text, item.sources)) }
            // A finished answer is parsed in the first composition: its height is known when it enters the list. In
            // the background it would be 0 for a moment and then jump, pushing the text being read away.
            val body = @Composable {
                AnswerMarkdown(
                    rememberThrottled(shown, active = streaming),
                    immediate = live == null && shown.length <= IMMEDIATE_MAX_CHARS, places = places,
                    // A command here may have been put into the model's mouth by a log line: not one tap away.
                    copyCode = item.health == null,
                    writing = streaming,
                )
            }
            // Words can be picked out once they no longer change under the finger.
            if (live == null) SelectionContainer(content = body) else body()
        }
        if (live != null) {
            // The words say what is happening until the answer itself does; then only the stone goes on.
            val words = live.showsSpinner || text.isBlank()
            val status = live.text(labels)
            Row(
                Modifier.padding(top = 4.dp).semantics(mergeDescendants = true) { if (!words) contentDescription = status },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ClimbingStone(height = if (words) 26.dp else 18.dp)
                if (words) Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.stone.working)
            }
        }
        if (item.truncated) {
            Text(
                stringResource(R.string.chat_truncated),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.stone.working,
            )
        }
        item.proposals.forEach { ProposalCardView(it, onAllow, onDeny) }
        if (item.failed) FailedAnswer(item, onRetry)
        if (item.cancelled) {
            Text(
                stringResource(R.string.chat_answer_cancelled),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.stone.muted,
            )
        }
        if (live == null && text.isNotBlank()) item.health?.let { HealthFooter(it) }
        if (live == null && text.isNotBlank()) AnswerActions(text, item.message.id, aloud)
        // An answer to a spoken question is read while it is written: it can be silenced from the first word.
        else if (aloud?.reading == item.message.id) Row(Modifier.offset(x = (-12).dp)) { ReadButton(item.message.id, aloud) }
        if (item.sources.isNotEmpty()) SourceCards(item.sources, onOpenUrl, onShowSources)
    }
}

/**
 * [value], but while [active] it is taken over only every [windowMs]: a long answer is parsed again for every new
 * text, and the gateway sends about ten deltas a second. The newest value arrives at the next tick, and at once
 * when [active] ends (or begins).
 */
@Composable
internal fun rememberThrottled(value: String, active: Boolean, windowMs: Long = 250L): String {
    val latest by rememberUpdatedState(value)
    var shown by remember { mutableStateOf(value) }
    LaunchedEffect(active) {
        shown = latest
        while (active) {
            delay(windowMs)
            shown = latest
        }
    }
    return if (active) shown else value
}

/** The renderer drops inline HTML (`List<String>`, `a<br>b`); an answer is text, so it shows as written. */
internal val LiteralHtmlAnnotator = markdownAnnotator { content, child ->
    if (child.type == MarkdownTokenTypes.HTML_TAG) {
        append(child.getTextInNode(content).toString())
        true
    } else {
        false
    }
}

/** Reading aloud, as the answers see it: which one is being read, and the two taps. */
class ReadAloud(val reading: String?, val read: (String) -> Unit, val stop: () -> Unit)

@Composable
private fun ReadButton(messageId: String, aloud: ReadAloud) {
    val reading = aloud.reading == messageId
    IconButton(onClick = { if (reading) aloud.stop() else aloud.read(messageId) }) {
        Icon(
            if (reading) Icons.Outlined.StopCircle else Icons.AutoMirrored.Outlined.VolumeUp,
            stringResource(if (reading) R.string.chat_read_stop else R.string.chat_read),
            Modifier.size(if (reading) 22.dp else 20.dp), if (reading) MaterialTheme.colorScheme.primary else MaterialTheme.stone.muted,
        )
    }
}

/** Copy, share and read aloud, quiet under a finished answer. The text goes out as it was written, without the source links. */
@Composable
private fun AnswerActions(text: String, messageId: String, aloud: ReadAloud?) {
    val context = LocalContext.current
    Row(Modifier.offset(x = (-12).dp)) {
        CopyButton(text, stringResource(R.string.chat_copy))
        IconButton(onClick = {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            runCatching { context.startActivity(Intent.createChooser(send, null)) }
        }) { Icon(Icons.Outlined.Share, stringResource(R.string.chat_share), Modifier.size(19.dp), MaterialTheme.stone.muted) }
        aloud?.let { ReadButton(messageId, it) }
    }
}

/** Turns into a tick for a moment. Android 13 and later also show what was copied. */
@Composable
private fun CopyButton(text: String, label: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(done) {
        if (done) {
            delay(1_600)
            done = false
        }
    }
    IconButton(onClick = {
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, text)))
            done = true
        }
    }) {
        AnimatedContent(
            done, label = "copied",
            transitionSpec = { (scaleIn(Motion.quick(), 0.6f) + fadeIn(Motion.fade())) togetherWith fadeOut(Motion.fade()) },
        ) { copied ->
            Icon(
                if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                stringResource(if (copied) R.string.chat_copied else R.string.chat_copy).takeIf { copied } ?: label,
                Modifier.size(19.dp), if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.stone.muted,
            )
        }
    }
}

/** A block of code: its language, a button that copies it, and lines that scroll sideways instead of wrapping. */
@Composable
private fun CodeBlock(code: String, language: String?, style: TextStyle, copy: Boolean) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(MaterialTheme.shapes.medium).background(MaterialTheme.stone.code),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            DisableSelection {
                Text(
                    language.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall.copy(fontFamily = Mono),
                    color = MaterialTheme.stone.muted,
                )
                if (copy) CopyButton(code, stringResource(R.string.chat_copy_code))
            }
        }
        Text(
            code, Modifier.horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            style = style, softWrap = false,
        )
    }
}

@Composable
internal fun AnswerMarkdown(
    text: String,
    immediate: Boolean = false,
    places: BlockPlaces = remember { BlockPlaces() },
    copyCode: Boolean = true,
    writing: Boolean = false,
) {
    val body = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onBackground)
    val title = body.copy(fontFamily = Carved, fontWeight = FontWeight.Medium)
    val mono = body.copy(fontFamily = Mono, fontSize = 13.5.sp)
    val context = LocalContext.current
    val webOnly = remember(context) { WebOnlyUriHandler { openWebUrl(context, it) } }
    // retainState: while a longer text is parsed in the background the last rendered one stays, instead of an empty
    // box (which blanked the answer at every delta and threw a reader scrolled up to the end).
    val flavour = remember { GFMFlavourDescriptor() }
    val parser = remember(flavour) { MarkdownParser(flavour) }
    val markdown = rememberMarkdownState(content = text, retainState = true, immediate = immediate, flavour = flavour, parser = parser)
    // An answer that was already long when the page was opened does not write itself again.
    var wet by remember { mutableStateOf(text.length < NEW_ANSWER_CHARS) }
    // The last words dry too, after the answer is done.
    var drying by remember { mutableStateOf(writing) }
    LaunchedEffect(writing) {
        if (!writing) delay(Ink.DRY_MS)
        drying = writing
    }
    val inked = (writing || drying) && !LocalStill.current
    val paragraph: MarkdownComponent = remember(inked) {
        if (inked) ({ model -> FreshParagraph(model) { wet } }) else ({ model -> MarkdownParagraph(model.content, model.node, style = model.typography.paragraph) })
    }
    CompositionLocalProvider(LocalUriHandler provides webOnly) {
    Markdown(
        markdownState = markdown,
        annotator = LiteralHtmlAnnotator,
        colors = markdownColor(
            text = MaterialTheme.colorScheme.onBackground,
            codeBackground = MaterialTheme.stone.code,
            inlineCodeBackground = MaterialTheme.colorScheme.surfaceContainerHigh,
            dividerColor = MaterialTheme.stone.hairline,
        ),
        typography = markdownTypography(
            h1 = title.copy(fontSize = 24.sp, lineHeight = 31.sp),
            h2 = title.copy(fontSize = 21.sp, lineHeight = 28.sp),
            h3 = title.copy(fontSize = 18.sp, lineHeight = 25.sp),
            h4 = body.copy(fontWeight = FontWeight.SemiBold),
            text = body,
            paragraph = body,
            code = mono.copy(color = MaterialTheme.stone.codeText, lineHeight = 20.sp),
            inlineCode = mono,
            textLink = TextLinkStyles(
                style = SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.None),
            ),
        ),
        components = markdownComponents(
            paragraph = paragraph,
            codeFence = { model -> MarkdownCodeFence(model.content, model.node, model.typography.code) { code, language, style -> CodeBlock(code, language, style, copyCode) } },
            codeBlock = { model -> MarkdownCodeBlock(model.content, model.node, model.typography.code) { code, language, style -> CodeBlock(code, language, style, copyCode) } },
        ),
        success = { state, components, modifier ->
            LaunchedEffect(Unit) { wet = true } // from the first text that is on the page
            PlacedBlocks(places, modifier) {
                state.node.children.forEach { MarkdownElement(it, components, state.content) }
            }
        },
        padding = markdownPadding(block = 6.dp), // paragraphs a breath apart, not line under line
        modifier = Modifier.fillMaxWidth(),
    )
    }
}

@Composable
private fun SourcesSummary(sources: List<SourceDto>) {
    // Only pages that were read count as read; a source the gateway has just a search snippet of is said apart.
    val snippets = sources.count { it.readStatusValue == ReadStatus.SNIPPET }
    val read = sources.size - snippets
    Text(
        when {
            snippets == 0 -> stringResource(R.string.chat_sources_read, read)
            read == 0 -> stringResource(R.string.chat_sources_snippets_only, snippets)
            else -> stringResource(R.string.chat_sources_read_snippets, read, snippets)
        },
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted,
    )
}

@Composable
private fun FailedAnswer(item: ChatItem.Assistant, onRetry: (String) -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer, MaterialTheme.shapes.large).padding(16.dp),
        Arrangement.spacedBy(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(R.string.chat_answer_failed), style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                item.message.errorMessage?.takeIf { it.isNotBlank() } ?: stringResource(R.string.chat_answer_failed_body),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
        if (item.canRetry) {
            StoneButton(stringResource(R.string.chat_retry), { onRetry(item.message.id) }, kind = ButtonKind.QUIET, icon = Icons.Outlined.Refresh)
        }
    }
}

@Composable
private fun SourceCards(sources: List<SourceDto>, onOpenUrl: (String) -> Unit, onShowSources: (List<SourceDto>) -> Unit) {
    Column {
        Row(
            Modifier.heightIn(min = 48.dp).clip(MaterialTheme.shapes.small).clickable { onShowSources(sources) }.padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.chat_sources, sources.size), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(20.dp), MaterialTheme.stone.muted)
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sources, key = { it.n }) { SourceCard(it, Modifier.width(196.dp), onOpenUrl) }
        }
    }
}

@Composable
fun SourceCard(source: SourceDto, modifier: Modifier, onOpenUrl: (String) -> Unit) {
    val date = Citations.publishedLabel(source.published)
    val press = remember { MutableInteractionSource() }
    Column(
        modifier
            .sinks(press)
            .heightIn(min = 92.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(press, ripple()) { onOpenUrl(source.url) }
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // The same number as in the text.
            Text(source.n.toString(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(
                source.domain, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.stone.muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            source.title.ifBlank { source.url }, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
        val meta = listOfNotNull(date, if (source.readStatusValue == ReadStatus.SNIPPET) stringResource(R.string.chat_source_snippet) else null)
        if (meta.isNotEmpty()) Text(meta.joinToString(", "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.stone.muted)
    }
}
