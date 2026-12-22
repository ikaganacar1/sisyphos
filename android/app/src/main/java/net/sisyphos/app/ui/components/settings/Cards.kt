package net.sisyphos.app.ui.components.settings

import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import net.sisyphos.app.ui.components.LabelRow

/**
 * A title and a description on the left, a switch on the right. The whole row is the switch: the screen reader says the
 * title and on/off, and a tap anywhere on the row flips it.
 */
@Composable
fun SwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    LabelRow(title, modifier.toggleable(checked, role = Role.Switch, onValueChange = onCheckedChange), description) {
        Switch(checked = checked, onCheckedChange = null)
    }
}
