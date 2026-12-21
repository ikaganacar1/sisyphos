package net.sisyphos.app.pairing

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import net.sisyphos.app.R
import net.sisyphos.app.ui.components.PlaceholderScreen

/** Replaced by the real pairing screen in Task 4. */
@Composable
fun PairingPlaceholderScreen() =
    PlaceholderScreen(stringResource(R.string.pairing_title), stringResource(R.string.pairing_placeholder))
