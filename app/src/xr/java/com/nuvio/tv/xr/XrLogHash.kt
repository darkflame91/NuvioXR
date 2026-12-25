package com.nuvio.tv.xr

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * How the log names a host or a title without naming it. The hash is mixed with a random value of this process, so a
 * guessed name cannot be confirmed from a log; lines of one process stay comparable. Not for anything that is stored.
 */
internal object XrLogHash {
    private val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }

    /** The first [bytes] bytes of the salted SHA-256 of [text], in hex. */
    fun of(text: String, bytes: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        return digest.digest(text.toByteArray(Charsets.UTF_8)).take(bytes).joinToString("") { "%02x".format(it) }
    }
}
