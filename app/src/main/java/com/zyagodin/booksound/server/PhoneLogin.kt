package com.zyagodin.booksound.server

import com.zyagodin.booksound.api.ApiPaths
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Only the initiating phone knows the verifier. Never take the server URL from an incoming intent. */
internal class PhoneLogin(val origin: String, val state: String, val verifier: String, val started: Long) {
    val browserUrl: String get() {
        val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        return "$origin${ApiPaths.PHONE_START}?state=$state&code_challenge=$challenge"
    }

    fun code(callback: String, now: Long): String? {
        if (now - started !in 0L..360_000L) return null
        val prefix = "${ApiPaths.PHONE_CALLBACK}?state=$state&code="
        if (!callback.startsWith(prefix)) return null
        return callback.removePrefix(prefix).takeIf { it.matches(Regex("[A-Za-z0-9_-]{43}")) }
    }

    companion object {
        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun start(input: String, now: Long): PhoneLogin {
            val text = input.trim()
            val uri = URI.create(if ("://" in text) text else "https://$text")
            require(uri.scheme.equals("https", true) && uri.host != null && uri.rawUserInfo == null &&
                uri.rawPath in listOf("", "/") && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.port == -1 || uri.port in 1..65535))
            val random = SecureRandom()
            fun secret() = encode(ByteArray(32).also(random::nextBytes))
            return PhoneLogin("https://${uri.rawAuthority}", secret(), secret(), now)
        }
    }
}
