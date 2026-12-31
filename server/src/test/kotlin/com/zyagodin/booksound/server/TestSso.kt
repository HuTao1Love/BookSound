package com.zyagodin.booksound.server

import com.zyagodin.booksound.server.auth.Authentik
import com.zyagodin.booksound.server.auth.SsoConfig
import org.jose4j.jwk.JsonWebKey
import org.jose4j.jwk.RsaJwkGenerator
import org.jose4j.jws.JsonWebSignature
import java.net.URI
import java.net.http.HttpResponse
import java.util.concurrent.Flow
import java.nio.ByteBuffer

// RFC 7636 Appendix B
internal const val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
internal const val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"

internal val testConfig = SsoConfig("https://id.test/application/o/books/", "https://books.test", "client", "secret",
    "subject-1", null, "test-owner-confirmation-only-for-tests")
internal val signingKey by lazy { RsaJwkGenerator.generateJwk(2048).apply { keyId = "test" } }
private val otherKey by lazy { RsaJwkGenerator.generateJwk(2048).apply { keyId = "test" } }

internal fun signed(claims: String, wrongKey: Boolean = false, kid: String = "test"): String = JsonWebSignature().apply {
    algorithmHeaderValue = "RS256"
    keyIdHeaderValue = kid
    key = if (wrongKey) otherKey.privateKey else signingKey.privateKey
    payload = claims
}.compactSerialization

internal fun logoutToken(
    now: Long = System.currentTimeMillis() / 1000,
    target: String = """"sub":"subject-1"""",
    id: String = "receipt",
    extra: String = "",
) = signed("""{"iss":"${testConfig.issuer}","aud":"client","iat":$now,"jti":"$id",$target,
    "events":{"http://schemas.openid.net/event/backchannel-logout":{}}$extra}""")

internal fun nonce(url: String) = URI(url).rawQuery.split('&').single { it.startsWith("nonce=") }.substringAfter('=')

internal fun testSso(
    change: (String) -> String = { it },
    wrongKey: Boolean = false,
    clock: () -> Long = System::currentTimeMillis,
) = Authentik(testConfig, { request ->
    when (request.uri().path) {
        "/application/o/books/.well-known/openid-configuration" -> """
            {"issuer":"https://id.test/application/o/books/",
             "authorization_endpoint":"https://id.test/application/o/authorize/",
             "token_endpoint":"https://id.test/application/o/token/",
             "jwks_uri":"https://id.test/application/o/books/jwks/",
             "userinfo_endpoint":"https://id.test/application/o/userinfo/"}
        """
        "/application/o/books/jwks/" -> """{"keys":[${signingKey.toJson(JsonWebKey.OutputControlLevel.PUBLIC_ONLY)}]}"""
        "/application/o/token/" -> {
            check(request.method() == "POST")
            val subscriber = HttpResponse.BodySubscribers.ofString(Charsets.UTF_8)
            request.bodyPublisher().get().subscribe(object : Flow.Subscriber<ByteBuffer> {
                override fun onSubscribe(subscription: Flow.Subscription) = subscriber.onSubscribe(subscription)
                override fun onNext(item: ByteBuffer) = subscriber.onNext(listOf(item))
                override fun onError(error: Throwable) = subscriber.onError(error)
                override fun onComplete() = subscriber.onComplete()
            })
            // Test authorization codes carry the nonce observed on the authorization URL.
            val nonce = subscriber.body.toCompletableFuture().get().split('&').single { it.startsWith("code=") }.substringAfter('=')
            val now = clock() / 1000
            val claims = """{"iss":"${testConfig.issuer}","aud":"client","sub":"subject-1","sid":"browser",
                "nonce":"$nonce","iat":$now,"exp":${now + 300}}"""
            """{"access_token":"from-provider","id_token":"${signed(change(claims), wrongKey)}"}"""
        }
        "/application/o/userinfo/" -> {
            check(request.headers().firstValue("Authorization").get() == "Bearer from-provider")
            """{"sub":"subject-1","preferred_username":"someone-else"}"""
        }
        else -> error("Unexpected provider endpoint")
    }
}, clock)
