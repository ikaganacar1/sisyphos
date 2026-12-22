package net.sisyphos.app.ui.nav

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.sisyphos.app.R
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.stone.Hillside
import net.sisyphos.app.ui.stone.SkyUnderStatusBar

/** Shown when the server no longer accepts this device (revoked or unknown) or its certificate has expired: the stone is
 * back at the foot of the hill. */
@Composable
fun RepairScreen(expired: Boolean = false, onRepair: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            SkyUnderStatusBar()
            Hillside({ 0f }, Modifier.fillMaxWidth().height(380.dp))
            Column(Modifier.padding(horizontal = 24.dp)) {
                Text(
                    stringResource(if (expired) R.string.repair_expired_title else R.string.repair_title),
                    style = MaterialTheme.typography.headlineMedium,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(if (expired) R.string.repair_expired_body else R.string.repair_body),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(24.dp))
                StoneButton(stringResource(R.string.repair_button), onRepair, Modifier.fillMaxWidth())
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
