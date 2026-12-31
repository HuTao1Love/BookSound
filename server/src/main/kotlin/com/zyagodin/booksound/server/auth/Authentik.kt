package com.zyagodin.booksound.server.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64

internal fun sameSecret(expected: String, actual: String) =
    MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))

class SsoConfig(
    val issuer: String,
    val publicUrl: String,
    val clientId: String,
    val secret: String,
    val adminSubject: String?,
    val adminName: String?,
    val confirmation: String? = null,
) {
    val callback = "$publicUrl/api/auth/callback"

    init {
        for (url in listOf(issuer, publicUrl)) {
            val uri = URI(url)
            require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
                uri.query == null && uri.fragment == null) { "Expected HTTPS URL" }
        }
        require(URI(publicUrl).path.isEmpty())
        require(clientId.isNotBlank() && secret.isNotBlank())
        require(adminSubject == null || (adminSubject.isNotBlank() && adminSubject.length <= 255))
    }

    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): SsoConfig {
            fun optional(key: String) = env["BOOKSOUND_$key"]?.trim()?.takeIf { it.isNotEmpty() }
            fun required(key: String) = requireNotNull(optional(key)) { "Missing BOOKSOUND_$key" }
            return SsoConfig(required("ISSUER"), required("PUBLIC_URL").trimEnd('/'), required("CLIENT_ID"),
                required("CLIENT_SECRET"), optional("ADMIN_SUB"), optional("ADMIN_NAME"), optional("ADMIN_CONFIRMATION"))
        }
    }
}

/** Authentik authorization code flow. The signed identity and HTTPS UserInfo must agree. */
class Authentik(
    val config: SsoConfig,
    private val request: (HttpRequest) -> String = ::send,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    internal data class Phone(val state: String, val challenge: String) {
        init {
            val token = Regex("[A-Za-z0-9_-]{43}")
            require(token.matches(state) && token.matches(challenge))
        }
    }

    internal data class Result(val identity: Identity, val phone: Phone?)
    private data class Pending(val verifier: String, val nonce: String, val expires: Long, val phone: Phone?)
    private val pending = LinkedHashMap<String, Pending>()
    private val origin = URI(config.issuer)
    private val endpoints by lazy {
        val discovery = config.issuer.trimEnd('/') + "/.well-known/openid-configuration"
        val metadata = fetch(builder(URI(discovery)))
        require(metadata.string("issuer") == config.issuer)
        listOf("authorization", "token", "userinfo", "jwks").associateWith { key ->
            val uri = URI(metadata.string(if (key == "jwks") "jwks_uri" else key + "_endpoint"))
            require(uri.scheme == origin.scheme && uri.rawAuthority == origin.rawAuthority)
            uri
        }
    }

    private val tokens = OidcTokens(config, clock) { request(builder(endpoints.getValue("jwks")).build()) }

    internal fun logout(raw: String) = tokens.logout(raw)

    internal fun begin(bootstrap: Boolean = false, confirmation: String? = null, phone: Phone? = null): Pair<String, String> {
        if (bootstrap) {
            val expected = requireNotNull(config.confirmation)
            require(expected.length >= 32 && confirmation != null &&
                sameSecret(expected, confirmation))
        }
        val endpoint = endpoints.getValue("authorization")
        val state = Secrets.token()
        val verifier = Secrets.token()
        val nonce = Secrets.token()
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        synchronized(pending) {
            pending.values.removeIf { it.expires <= clock() }
            if (pending.size >= 4096) pending.remove(pending.keys.first())
            pending[state] = Pending(verifier, nonce, clock() + 300_000, phone)
        }
        return state to ("$endpoint?" + form("client_id" to config.clientId, "redirect_uri" to config.callback,
            "response_type" to "code", "scope" to "openid profile", "state" to state, "nonce" to nonce,
            "code_challenge_method" to "S256", "code_challenge" to challenge))
    }

    /** Only a matching browser cookie and OIDC state can select an app error destination. */
    internal fun phoneState(cookie: String?, state: String?): String? {
        if (state == null || cookie == null || !sameSecret(cookie, state)) return null
        return synchronized(pending) { pending[state]?.phone?.state }
    }

    internal fun finish(cookie: String?, state: String?, code: String?): Result {
        require(state != null && cookie != null && sameSecret(cookie, state))
        val flow = requireNotNull(synchronized(pending) { pending.remove(state) })
        require(flow.expires > clock() && !code.isNullOrBlank())
        val body = form("grant_type" to "authorization_code", "code" to code, "redirect_uri" to config.callback,
            "client_id" to config.clientId, "client_secret" to config.secret, "code_verifier" to flow.verifier)
        val response = fetch(builder(endpoints.getValue("token")).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body)))
        val token = response.string("access_token")
        val identity = tokens.identity(response.string("id_token"), flow.nonce)
        val subject = fetch(builder(endpoints.getValue("userinfo")).header("Authorization", "Bearer $token")).string("sub")
        require(subject == identity.subject)
        return Result(identity, flow.phone)
    }

    private fun builder(uri: URI) = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).header("Accept", "application/json")
    private fun fetch(builder: HttpRequest.Builder) = Json.parseToJsonElement(request(builder.build())).jsonObject
    private fun form(vararg fields: Pair<String, String>) = fields.joinToString("&") { (k, v) ->
        k + "=" + URLEncoder.encode(v, Charsets.UTF_8)
    }

    companion object {
        private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5)).build()
        private fun send(req: HttpRequest): String {
            val response = client.send(req, HttpResponse.BodyHandlers.ofString())
            require(response.statusCode() == 200)
            return response.body()
        }
    }
}
