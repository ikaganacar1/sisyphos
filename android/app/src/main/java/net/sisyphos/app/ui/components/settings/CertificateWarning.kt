package net.sisyphos.app.ui.components.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import net.sisyphos.app.R
import net.sisyphos.app.net.tls.CertificateExpiry

private val DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale("tr"))

private fun CertificateExpiry.due(notAfter: Long?): Long? =
    notAfter?.takeIf { it - now <= TimeUnit.DAYS.toMillis(CertificateExpiry.WARN_DAYS) }

/** The card that warns before the device or the server certificate ends; nothing at all while both are far off. */
@Composable
fun CertificateWarning(expiry: CertificateExpiry, zone: ZoneId = ZoneId.systemDefault()) {
    if (!expiry.expiresSoon) return
    val device = expiry.due(expiry.deviceNotAfter)
    val server = expiry.due(expiry.serverNotAfter)
    val expired = listOfNotNull(device, server).any { it <= expiry.now }
    fun date(ms: Long) = DATE.format(Instant.ofEpochMilli(ms).atZone(zone))
    val scheme = MaterialTheme.colorScheme
    Surface(
        Modifier.fillMaxWidth(), MaterialTheme.shapes.large, if (expired) scheme.errorContainer else scheme.tertiaryContainer,
        if (expired) scheme.onErrorContainer else scheme.onTertiaryContainer,
    ) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(if (expired) R.string.cert_warn_title_expired else R.string.cert_warn_title),
            style = MaterialTheme.typography.titleMedium,
        )
        device?.let {
            Text(
                stringResource(
                    if (it <= expiry.now) R.string.cert_warn_device_expired else R.string.cert_warn_device,
                    date(it),
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        server?.let {
            Text(
                stringResource(
                    if (it <= expiry.now) R.string.cert_warn_server_expired else R.string.cert_warn_server,
                    date(it),
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        }
    }
}
