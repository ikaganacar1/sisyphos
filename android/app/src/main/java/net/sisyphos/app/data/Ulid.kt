package net.sisyphos.app.data

import java.security.SecureRandom
import java.util.Random

/** ULID generation for `client_msg_id` (A12): 26 Crockford base32 characters, 48 bit time then 80 bit random. */
object Ulid {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val secureRandom = SecureRandom()

    fun generate(timeMillis: Long = System.currentTimeMillis(), random: Random = secureRandom): String {
        val out = CharArray(26)
        var time = timeMillis
        for (i in 9 downTo 0) {
            out[i] = ALPHABET[(time and 31).toInt()]
            time = time shr 5
        }
        for (i in 10 until 26) out[i] = ALPHABET[random.nextInt(32)]
        return String(out)
    }
}
