package net.sisyphos.app.ui.components.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import net.sisyphos.app.R
import net.sisyphos.app.net.tls.CertificateExpiry
import net.sisyphos.app.ui.theme.Amber
import net.sisyphos.app.ui.theme.ErrorRed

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
    InfoCard(borderColor = (if (expired) ErrorRed else Amber).copy(alpha = 0.5f)) {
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
