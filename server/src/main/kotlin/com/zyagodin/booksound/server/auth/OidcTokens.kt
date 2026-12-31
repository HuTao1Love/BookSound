package com.zyagodin.booksound.server.auth

import kotlinx.serialization.json.*
import org.jose4j.jwa.AlgorithmConstraints
import org.jose4j.jwk.JsonWebKeySet
import org.jose4j.jws.JsonWebSignature
import java.security.interfaces.RSAPublicKey

internal data class Identity(val subject: String, val sid: String?)
internal data class Logout(val subject: String?, val sid: String?, val id: String)

internal fun JsonObject.string(key: String): String {
    val value = getValue(key).jsonPrimitive
    require(value.isString && value.content.isNotBlank())
    return value.content
}

private fun JsonObject.optional(key: String) = if (containsKey(key)) string(key) else null
private fun JsonObject.seconds(key: String) = getValue(key).jsonPrimitive.also { require(!it.isString) }.long

/** Only accept the configured provider's RSA signing keys. No key URLs from incoming tokens. */
internal class OidcTokens(
    private val config: SsoConfig,
    private val clock: () -> Long,
    private val fetchKeys: () -> String,
) {
    private var keys: JsonWebKeySet? = null
    private var loadedAt = 0L

    @Synchronized
    private fun signingKey(kid: String): RSAPublicKey {
        val age = clock() - loadedAt
        if (keys == null || age >= 300_000 || (age >= 10_000 && keys!!.jsonWebKeys.none { it.keyId == kid })) {
            keys = JsonWebKeySet(fetchKeys())
            loadedAt = clock()
        }
        val jwk = keys!!.jsonWebKeys.single {
            it.keyId == kid && it.use in listOf(null, "sig") && it.algorithm in listOf(null, "RS256")
        }
        return (jwk.key as RSAPublicKey).also { require(it.modulus.bitLength() >= 2048) }
    }

    private fun verify(raw: String, logout: Boolean): JsonObject {
        require(raw.length in 1..16384 && raw.count { it == '.' } == 2)
        val jws = JsonWebSignature()
        jws.setAlgorithmConstraints(AlgorithmConstraints(AlgorithmConstraints.ConstraintType.PERMIT, "RS256"))
        jws.compactSerialization = raw
        require(jws.algorithmHeaderValue == "RS256")
        jws.key = signingKey(requireNotNull(jws.keyIdHeaderValue))
        require(jws.verifySignature())
        val claims = Json.parseToJsonElement(jws.payload).jsonObject
        require(claims.string("iss") == config.issuer)
        val aud = claims.getValue("aud")
        val audiences = if (aud is JsonArray) aud.map {
            it.jsonPrimitive.also { value -> require(value.isString) }.content
        } else listOf(claims.string("aud"))
        require(audiences == listOf(config.clientId))
        claims.optional("azp")?.let { require(it == config.clientId) }
        val now = clock() / 1000
        require(claims.seconds("iat") in (now - 300)..(now + 30))
        // Some authentik releases omit exp on logout. The five-minute iat window always applies.
        if (!logout || "exp" in claims) require(claims.seconds("exp") > now)
        if ("nbf" in claims) require(claims.seconds("nbf") <= now + 30)
        return claims
    }

    fun identity(raw: String, nonce: String): Identity {
        val claims = verify(raw, logout = false)
        require("events" !in claims && claims.string("nonce") == nonce)
        return Identity(claims.string("sub"), claims.optional("sid"))
    }

    fun logout(raw: String): Logout {
        val claims = verify(raw, logout = true)
        require("nonce" !in claims)
        val events = claims.getValue("events").jsonObject
        events.getValue("http://schemas.openid.net/event/backchannel-logout").jsonObject
        val message = Logout(claims.optional("sub"), claims.optional("sid"), claims.string("jti"))
        require(message.subject != null || message.sid != null)
        return message
    }
}
