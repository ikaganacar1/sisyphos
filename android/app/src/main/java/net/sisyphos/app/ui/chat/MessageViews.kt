package net.sisyphos.app.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.rememberMarkdownState
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import net.sisyphos.app.R
import net.sisyphos.app.data.ChatRepository
import net.sisyphos.app.net.api.ReadStatus
import net.sisyphos.app.net.api.RunStage
import net.sisyphos.app.net.api.SourceDto
import net.sisyphos.app.ui.components.MiniSpinner
import net.sisyphos.app.ui.components.Tones
import net.sisyphos.app.ui.theme.TextMuted

private val UserShape = RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp)

@Composable
fun UserBubble(
    item: ChatItem.User,
    onResend: (String) -> Unit,
    onEdit: (String) -> Unit = {},
    onDiscard: (String) -> Unit = {},
) {
    val failed = item.delivery == UserDelivery.FAILED
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (item.attachmentCount > 0) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, Tones.CardBorder),
            ) {
                Row(
                    Modifier.height(44.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Outlined.InsertDriveFile, null, tint = Tones.SoftText, modifier = Modifier.size(18.dp))
                    Text(
                        stringResource(R.string.chat_attachment_count, item.attachmentCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = Tones.SoftText,
                    )
                }
            }
        }
        Box(
            Modifier
                .widthIn(max = 300.dp)
                .alpha(if (item.delivery == UserDelivery.SENDING) 0.6f else 1f)
                .background(MaterialTheme.colorScheme.surfaceVariant, UserShape)
                .then(if (failed) Modifier.border(1.dp, Tones.RedBorder, UserShape) else Modifier)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(
                item.message.text,
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
                color = Tones.BodyText,
            )
        }
        when (item.delivery) {
            UserDelivery.SENDING -> Text(
                stringResource(R.string.chat_sending),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            UserDelivery.WAITING -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.chat_waiting),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // It is queued behind a message that did not go: the owner may take it out of the queue.
                TextButton(onClick = { onDiscard(item.message.id) }, modifier = Modifier.heightIn(min = 44.dp)) {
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
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Outlined.ErrorOutline, null, tint = Tones.Red, modifier = Modifier.size(16.dp))
            Text(stringResource(R.string.chat_send_failed), style = MaterialTheme.typography.bodySmall,
                color = Tones.Red)
        }
        Text(
            reason,
            modifier = Modifier.widthIn(max = 300.dp),
            style = MaterialTheme.typography.bodySmall,
            color = Tones.SoftText,
            textAlign = TextAlign.End,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            // Only a final refusal comes back the same way; everything else (no network, a busy or restarting
            // server) can work the next time.
            if (!refused) {
                OutlinedButton(
                    onClick = { onResend(item.message.id) },
                    modifier = Modifier.heightIn(min = 44.dp),
                    border = BorderStroke(1.dp, Tones.RedBorder),
                ) {
                    Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(16.dp))
                    Text(stringResource(R.string.chat_resend), modifier = Modifier.padding(start = 6.dp))
                }
            }
            if (item.attachmentCount == 0) {
                OutlinedButton(
                    onClick = { onEdit(item.message.id) },
                    modifier = Modifier.heightIn(min = 44.dp),
                    border = BorderStroke(1.dp, Tones.ChipBorder),
                ) { Text(stringResource(R.string.chat_edit)) }
            }
            OutlinedButton(
                onClick = { onDiscard(item.message.id) },
                modifier = Modifier.heightIn(min = 44.dp),
                border = BorderStroke(1.dp, Tones.ChipBorder),
            ) { Text(stringResource(R.string.chat_discard)) }
        }
    }
}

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
) {
    val text = item.message.text
    val live = item.live
    val streaming = live != null && live.stage == RunStage.GENERATING
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (item.sources.isNotEmpty()) SourcesSummary(item.sources)
        if (text.isNotBlank()) {
            val shown = remember(text, item.sources, streaming) {
                val linked = Citations.literalBlockHtml(Citations.linkify(text, item.sources))
                if (streaming && !linked.hasOpenFence()) "$linked ▍" else linked
            }
            // A finished answer is parsed in the first composition: its height is known when it enters the list. In
            // the background it would be 0 for a moment and then jump, pushing the text being read away.
            AnswerMarkdown(
                rememberThrottled(shown, active = streaming),
                immediate = live == null && shown.length <= IMMEDIATE_MAX_CHARS,
            )
        }
        if (live != null && (live.showsSpinner || text.isBlank())) {
            Row(
                Modifier.padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MiniSpinner(size = 18.dp)
                Text(
                    live.text(labels),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
        }
        if (item.truncated) {
            Text(
                stringResource(R.string.chat_truncated),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        item.proposals.forEach { ProposalCardView(it, onAllow, onDeny) }
        if (item.failed) FailedAnswer(item, onRetry)
        if (item.cancelled) {
            Text(
                stringResource(R.string.chat_answer_cancelled),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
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

private fun String.hasOpenFence(): Boolean = Regex("```").findAll(this).count() % 2 == 1

@Composable
internal fun AnswerMarkdown(text: String, immediate: Boolean = false) {
    val body = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp, color = Tones.BodyText)
    val mono = body.copy(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp)
    val context = LocalContext.current
    val webOnly = remember(context) { WebOnlyUriHandler { openWebUrl(context, it) } }
    // retainState: while a longer text is parsed in the background the last rendered one stays, instead of an empty
    // box (which blanked the answer at every delta and threw a reader scrolled up to the end).
    val flavour = remember { GFMFlavourDescriptor() }
    val parser = remember(flavour) { MarkdownParser(flavour) }
    val markdown = rememberMarkdownState(content = text, retainState = true, immediate = immediate, flavour = flavour, parser = parser)
    CompositionLocalProvider(LocalUriHandler provides webOnly) {
    Markdown(
        markdownState = markdown,
        annotator = LiteralHtmlAnnotator,
        colors = markdownColor(
            text = Tones.BodyText,
            codeBackground = Tones.CodeBackground,
            inlineCodeBackground = MaterialTheme.colorScheme.surfaceVariant,
            dividerColor = Tones.CodeBorder,
        ),
        typography = markdownTypography(
            h1 = body.copy(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
            h2 = body.copy(fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
            h3 = body.copy(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
            h4 = body.copy(fontWeight = FontWeight.SemiBold),
            text = body,
            paragraph = body,
            code = mono.copy(color = Color(0xFFD6DAE3), lineHeight = 19.sp),
            inlineCode = mono,
            textLink = TextLinkStyles(
                style = SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.None),
            ),
        ),
        modifier = Modifier.fillMaxWidth(),
    )
    }
}

@Composable
private fun SourcesSummary(sources: List<SourceDto>) {
    // Only pages that were read count as read; a source the gateway has just a search snippet of is said apart.
    val snippets = sources.count { it.readStatusValue == ReadStatus.SNIPPET }
    val read = sources.size - snippets
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Outlined.Language, null, tint = TextMuted, modifier = Modifier.size(14.dp))
        Text(
            when {
                snippets == 0 -> stringResource(R.string.chat_sources_read, read)
                read == 0 -> stringResource(R.string.chat_sources_snippets_only, snippets)
                else -> stringResource(R.string.chat_sources_read_snippets, read, snippets)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FailedAnswer(item: ChatItem.Assistant, onRetry: (String) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
            .background(Tones.RedSurface, RoundedCornerShape(12.dp))
            .border(1.dp, Tones.RedBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Outlined.ErrorOutline, null, tint = Tones.Red,
                modifier = Modifier.padding(top = 1.dp).size(20.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.chat_answer_failed),
                    style = MaterialTheme.typography.labelLarge,
                    color = Tones.Red,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    item.message.errorMessage?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.chat_answer_failed_body),
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = Tones.SoftText,
                )
            }
        }
        if (item.canRetry) OutlinedButton(
            onClick = { onRetry(item.message.id) },
            modifier = Modifier.heightIn(min = 44.dp),
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(1.dp, Color(0xFF323845)),
            colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onBackground,
            ),
        ) {
            Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.chat_retry), modifier = Modifier.padding(start = 8.dp),
                fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SourceCards(sources: List<SourceDto>, onOpenUrl: (String) -> Unit,
    onShowSources: (List<SourceDto>) -> Unit) {
    Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.chat_sources, sources.size),
            modifier = Modifier.heightIn(min = 32.dp).clickable { onShowSources(sources) },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sources, key = { it.n }) { SourceCard(it, Modifier.width(150.dp), onOpenUrl) }
        }
    }
}

@Composable
fun SourceCard(source: SourceDto, modifier: Modifier, onOpenUrl: (String) -> Unit) {
    val date = Citations.publishedLabel(source.published)
    Column(
        modifier
            .heightIn(min = 88.dp)
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp))
            .border(1.dp, Tones.CardBorder, RoundedCornerShape(12.dp))
            .clickable { onOpenUrl(source.url) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            NumberBadge(source.n)
            Text(
                source.domain,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            source.title.ifBlank { source.url },
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 18.sp,
                fontWeight = FontWeight.Medium),
            color = Tones.BodyText,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        SourceMeta(source, date)
    }
}

@Composable
fun SourceMeta(source: SourceDto, date: String?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (date != null) {
            Text(date, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (source.readStatusValue == ReadStatus.SNIPPET) {
            Text(
                stringResource(R.string.chat_source_snippet),
                modifier = Modifier
                    .border(1.dp, Color(0xFF3A404D), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp),
                style = MaterialTheme.typography.labelSmall,
                color = Tones.SoftText,
            )
        }
    }
}

@Composable
fun NumberBadge(n: Int) {
    Box(
        Modifier.heightIn(min = 18.dp).widthIn(min = 18.dp).background(Tones.Badge, RoundedCornerShape(5.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            n.toString(),
            modifier = Modifier.padding(horizontal = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = Tones.BodyText,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
