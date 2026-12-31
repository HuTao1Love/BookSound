package com.zyagodin.booksound.server

import com.zyagodin.booksound.api.ApiPaths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Only the initiating phone knows the verifier. Never take the server URL from an incoming intent. */
internal class PhoneLogin(val origin: String, val state: String, val verifier: String, val started: Long) {
    val browserUrl: String get() {
        val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)))
        return "$origin${ApiPaths.PHONE_START}?state=$state&code_challenge=$challenge"
    }

    fun matches(callback: String): Boolean {
        val prefix = "${ApiPaths.PHONE_CALLBACK}?state="
        if (!callback.startsWith(prefix)) return false
        val received = callback.substring(prefix.length).substringBefore('&', missingDelimiterValue = "")
        return MessageDigest.isEqual(state.toByteArray(Charsets.UTF_8), received.toByteArray(Charsets.UTF_8))
    }

    fun code(callback: String, now: Long): String? {
        if (!isFresh(started, now) || !matches(callback)) return null
        val parameter = callback.substringAfter('&')
        if (!parameter.startsWith("code=")) return null
        return parameter.removePrefix("code=").takeIf { it.matches(Regex("[A-Za-z0-9_-]{43}")) }
    }

    companion object {
        fun isFresh(started: Long, now: Long) = now - started in 0L..360_000L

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

/** A second tap or callback must not replace the verifier while a login is in flight. */
internal class PhoneLoginGate {
    private val busy = MutableStateFlow(false)
    val exchanging = busy.asStateFlow()

    suspend fun <T : Any> runIfIdle(action: suspend () -> T): T? {
        if (!busy.compareAndSet(false, true)) return null
        return try {
            action()
        } finally {
            busy.value = false
        }
    }
}
