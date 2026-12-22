package net.sisyphos.app.ui.nav

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import net.sisyphos.app.ui.components.sinks
import net.sisyphos.app.ui.stone.drawStone
import net.sisyphos.app.ui.stone.turnAfter
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone

internal data class NavTab(val route: String, val label: String, val icon: ImageVector, val chosen: ImageVector)

/** The four places of the app. The stone lies under the current one and rolls over when another is chosen. */
@Composable
internal fun HillNav(tabs: List<NavTab>, current: Int, onChoose: (NavTab) -> Unit, modifier: Modifier = Modifier) {
    val still = LocalStill.current
    val at = animateFloatAsState(
        current.toFloat(), if (still) snap() else spring(dampingRatio = 0.80f, stiffness = 210f), label = "stone",
    )
    val body = MaterialTheme.colorScheme.primaryContainer
    val light = MaterialTheme.colorScheme.primary.copy(alpha = if (MaterialTheme.stone.dark) 0.16f else 0.20f)
    Row(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .navigationBarsPadding()
            .drawBehind {
                val cell = size.width / tabs.size
                val radius = 23.dp.toPx()
                val x = cell * (at.value + 0.5f)
                drawStone(Offset(x, 31.dp.toPx()), radius, turnAfter(x - cell / 2, radius), body, light)
            }
            .selectableGroup(),
    ) {
        tabs.forEachIndexed { index, tab ->
            val chosen = index == current
            val source = remember { MutableInteractionSource() }
            val icon by animateColorAsState(
                if (chosen) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.stone.muted, Motion.slowFade(),
                label = "tab-icon",
            )
            val text by animateColorAsState(
                if (chosen) MaterialTheme.colorScheme.onSurface else MaterialTheme.stone.muted, Motion.slowFade(), label = "tab-text",
            )
            Column(
                Modifier
                    .weight(1f)
                    .heightIn(min = 76.dp)
                    .selectable(chosen, source, indication = null, role = Role.Tab) { onChoose(tab) }
                    .padding(top = 19.dp, bottom = 8.dp)
                    .sinks(source, 0.92f),
                verticalArrangement = Arrangement.spacedBy(11.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(if (chosen) tab.chosen else tab.icon, null, Modifier.size(24.dp), tint = icon)
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(LARGEST_LABEL))) {
                    Text(tab.label, style = MaterialTheme.typography.labelSmall, color = text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** The names of the tabs grow with the system's letters as far as four of them fit side by side. */
private const val LARGEST_LABEL = 1.5f
