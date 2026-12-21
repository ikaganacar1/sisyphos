package net.sisyphos.app.pairing

import java.security.MessageDigest
import java.security.PublicKey

/** The server's `pair.key_summary`: first 16 hex digits of SHA-256(SubjectPublicKeyInfo DER), in 4 groups of 4. */
fun keySummary(publicKey: PublicKey): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
    val hex = digest.joinToString("") { "%02x".format(it) }
    return (0 until 16 step 4).joinToString(":") { hex.substring(it, it + 4) }
}
