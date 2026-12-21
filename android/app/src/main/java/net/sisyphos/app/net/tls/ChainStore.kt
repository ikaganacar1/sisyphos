package net.sisyphos.app.net.tls

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.cert.X509Certificate

/** The device certificate and the pinned CA, in app-private files (`filesDir/pki/`, A5). */
class ChainStore(private val dir: File) {
    private val deviceFile get() = File(dir, "device.crt")
    private val caFile get() = File(dir, "ca.crt")

    fun isPaired(): Boolean = deviceFile.isFile && caFile.isFile

    /** Writes the CA first and the device certificate last, so `isPaired` is true only when both are in place. */
    @Synchronized
    fun save(device: X509Certificate, ca: X509Certificate) {
        dir.mkdirs()
        writeAtomic(caFile, Pem.encode(ca))
        writeAtomic(deviceFile, Pem.encode(device))
    }

    fun device(): X509Certificate? = read(deviceFile)

    fun ca(): X509Certificate? = read(caFile)

    /** Device certificate followed by the CA, or null when not paired. */
    fun chain(): List<X509Certificate>? {
        val device = device() ?: return null
        val ca = ca() ?: return null
        return listOf(device, ca)
    }

    /** True when the stored device certificate is past its `notAfter` (it is valid for 2 years). */
    fun isDeviceExpired(now: Long = System.currentTimeMillis()): Boolean =
        runCatching { device() }.getOrNull()?.let { now > it.notAfter.time } ?: false

    @Synchronized
    fun clear() {
        deviceFile.delete()
        caFile.delete()
    }

    private fun read(file: File): X509Certificate? =
        if (file.isFile) Pem.certificates(file.readText()).first() else null

    private fun writeAtomic(target: File, text: String) {
        val temp = File.createTempFile(target.name, ".tmp", dir)
        try {
            FileOutputStream(temp).use { out ->
                out.write(text.toByteArray())
                out.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
    }
}
