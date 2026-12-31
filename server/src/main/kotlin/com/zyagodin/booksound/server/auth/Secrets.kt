package com.zyagodin.booksound.server.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Random tokens. */
object Secrets {
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    /** A random 256-bit token, URL-safe. */
    fun token(): String = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

    /** Tokens are stored only as hashes, so a copy of the database grants no access. */
    fun tokenHash(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }
}
