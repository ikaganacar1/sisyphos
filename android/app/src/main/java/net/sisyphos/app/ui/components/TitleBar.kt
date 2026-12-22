package net.sisyphos.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone

/** The large title a page begins with. It is part of the page and scrolls away with it; [PageBar] then takes over. */
@Composable
fun PageTitle(
    title: String,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
    line: (@Composable () -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Text(
                title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            line?.invoke()
        }
        actions()
    }
}

/** The small bar over a page whose title is out of sight. Decoration for the screen reader: the title is in the page. */
@Composable
fun PageBar(visible: Boolean, title: String, modifier: Modifier = Modifier, actions: @Composable RowScope.() -> Unit = {}) {
    AnimatedVisibility(visible, modifier, enter = fadeIn(Motion.fade()), exit = fadeOut(Motion.fade())) {
        val line = MaterialTheme.stone.hairline
        Box(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                .drawBehind { drawLine(line, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
                .statusBarsPadding(),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title, Modifier.weight(1f).clearAndSetSemantics {}, style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                actions()
            }
        }
    }
}

/** True once the page has been scrolled past its title. */
@Composable
fun LazyListState.pastTitle(): Boolean {
    val limit = with(LocalDensity.current) { 64.dp.roundToPx() }
    val past by remember(this) { derivedStateOf { firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > limit } }
    return past
}

@Composable
fun ScrollState.pastTitle(): Boolean {
    val limit = with(LocalDensity.current) { 64.dp.roundToPx() }
    val past by remember(this) { derivedStateOf { value > limit } }
    return past
}
