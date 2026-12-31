package com.zyagodin.booksound.server.http

import com.zyagodin.booksound.api.ApiPaths
import com.zyagodin.booksound.api.ErrorCodes
import com.zyagodin.booksound.api.RefreshRequest
import com.zyagodin.booksound.api.SessionDto
import com.zyagodin.booksound.api.StatusDto
import com.zyagodin.booksound.api.WatchDeviceRequest
import com.zyagodin.booksound.api.API_VERSION
import com.zyagodin.booksound.server.ServerContext
import com.zyagodin.booksound.server.auth.AuthException
import com.zyagodin.booksound.api.PhoneExchangeRequest
import com.zyagodin.booksound.server.auth.Authentik
import io.ktor.server.response.respondRedirect
import io.ktor.http.Cookie
import io.ktor.http.parseQueryString
import io.ktor.server.request.contentType
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@kotlinx.serialization.Serializable
private data class SsoStartRequest(val confirmation: String? = null)

// Exception messages may contain raw HTTP responses, authorization codes or token payloads.
private suspend fun <T> ApplicationCall.oidc(stage: String, block: () -> T): T? = try {
    io(block)
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    application.environment.log.warn("OIDC {} failed ({})", stage, e.javaClass.simpleName)
    null
}

private fun ApplicationCall.setState(state: String) {
    response.headers.append("Cache-Control", "no-store")
    response.cookies.append(Cookie("__Host-bs_state", state, maxAge = 300, path = "/",
        httpOnly = true, secure = true, extensions = mapOf("SameSite" to "Lax")))
}

fun Route.authRoutes(ctx: ServerContext) {
    val auth = ctx.auth

    get(ApiPaths.STATUS) {
        call.respond(StatusDto(ctx.config.version, API_VERSION, io { auth.setupRequired }, ctx.features))
    }

    rateLimit(LOGIN_LIMIT) {
        post("/api/auth/sso") {
            if (call.request.headers[ApiPaths.CSRF_HEADER] == null) throw AuthException(ErrorCodes.FORBIDDEN)
            val bytes = try {
                call.receiveLimited(4096)
            } catch (_: com.zyagodin.booksound.server.library.LibraryException) {
                return@post call.respond(HttpStatusCode.PayloadTooLarge, com.zyagodin.booksound.api.ErrorDto(ErrorCodes.BAD_REQUEST))
            }
            val body = try {
                if (bytes.isEmpty()) SsoStartRequest()
                else kotlinx.serialization.json.Json.decodeFromString<SsoStartRequest>(bytes.decodeToString(throwOnInvalidSequence = true))
            } catch (_: IllegalArgumentException) {
                throw AuthException(ErrorCodes.BAD_REQUEST)
            } catch (_: java.nio.charset.CharacterCodingException) {
                throw AuthException(ErrorCodes.BAD_REQUEST)
            }
            val start = call.oidc("start") { ctx.sso.begin(auth.setupRequired, body.confirmation) }
                ?: throw AuthException(ErrorCodes.FORBIDDEN)
            call.setState(start.first)
            call.respond(mapOf("url" to start.second))
        }

        get(ApiPaths.PHONE_START) {
            // Initial owner binding still requires the separate confirmation in the web UI.
            if (io { auth.setupRequired }) throw AuthException(ErrorCodes.FORBIDDEN)
            val query = call.request.queryParameters
            val phone = try {
                Authentik.Phone(query.getAll("state")?.singleOrNull().orEmpty(),
                    query.getAll("code_challenge")?.singleOrNull().orEmpty())
            } catch (_: IllegalArgumentException) {
                throw AuthException(ErrorCodes.BAD_REQUEST)
            }
            val start = call.oidc("phone start") { ctx.sso.begin(phone = phone) }
                ?: throw AuthException(ErrorCodes.FORBIDDEN)
            call.setState(start.first)
            call.respondRedirect(start.second)
        }

        get("/api/auth/callback") {
            val query = call.request.queryParameters
            val state = call.request.cookies["__Host-bs_state"]
            call.response.headers.append("Cache-Control", "no-store")
            call.response.cookies.append(Cookie("__Host-bs_state", "", maxAge = 0, path = "/", httpOnly = true, secure = true,
                extensions = mapOf("SameSite" to "Lax")))
            val agent = call.request.headers[HttpHeaders.UserAgent].orEmpty()
            val oidcState = query.getAll("state")?.singleOrNull()
            val phoneState = ctx.sso.phoneState(state, oidcState)
            val providerCode = query.getAll("code")?.singleOrNull()?.takeIf { query["error"] == null }
            val result = call.oidc("callback") { ctx.sso.finish(state, oidcState, providerCode) }
                ?: return@get call.respondRedirect(if (phoneState == null) "/login?error=sso"
                    else "${ApiPaths.PHONE_CALLBACK}?state=$phoneState&error=sso")
            val identity = result.identity
            val phone = result.phone
            if (phone != null) {
                val code = call.oidc("phone account") { auth.phoneCode(ctx.sso.config.issuer, identity, phone) }
                val outcome = if (code == null) "error=denied" else "code=$code"
                // The callback destination is fixed. Neither the provider code nor tokens leave over this URI.
                return@get call.respondRedirect("${ApiPaths.PHONE_CALLBACK}?state=${phone.state}&$outcome")
            }
            val token = call.oidc("account binding") {
                auth.signIn(ctx.sso.config, identity, "Web \u2014 ${browserName(agent)}")
            } ?: return@get call.respondRedirect("/login?error=sso")
            call.response.cookies.append(
                Cookie(
                    name = SESSION_COOKIE,
                    value = token,
                    maxAge = (com.zyagodin.booksound.server.auth.AuthService.SESSION_TTL_MS / 1000).toInt(),
                    path = "/",
                    httpOnly = true,
                    secure = true,
                    extensions = mapOf("SameSite" to "Strict"),
                ),
            )
            call.respondRedirect("/")
        }

        post(ApiPaths.PHONE_EXCHANGE) {
            call.response.headers.append("Cache-Control", "no-store")
            if (!call.request.contentType().match(ContentType.Application.Json)) throw AuthException(ErrorCodes.BAD_REQUEST)
            val body = try {
                kotlinx.serialization.json.Json.decodeFromString<PhoneExchangeRequest>(call.receiveLimited(4096).decodeToString())
            } catch (_: IllegalArgumentException) {
                throw AuthException(ErrorCodes.BAD_REQUEST)
            }
            call.respond(io { auth.exchangePhone(body) })
        }

        post(ApiPaths.REFRESH) {
            val body = call.receive<RefreshRequest>()
            call.respond(io { auth.refresh(body.refreshToken) })
        }

    }


    rateLimit(BACKCHANNEL_LIMIT) {
        post("/api/auth/backchannel-logout") {
            if (!call.request.contentType().match(ContentType.Application.FormUrlEncoded))
                throw AuthException(ErrorCodes.BAD_REQUEST)
            val raw = parseQueryString(call.receiveLimited(24 * 1024).decodeToString()).getAll("logout_token")?.singleOrNull()
                ?: throw AuthException(ErrorCodes.BAD_REQUEST)
            val message = call.oidc("backchannel logout") { ctx.sso.logout(raw) }
                ?: throw AuthException(ErrorCodes.BAD_REQUEST)
            io { auth.backchannel(ctx.sso.config.issuer, message) }
            call.response.headers.append("Cache-Control", "no-store")
            call.respond(HttpStatusCode.OK, "")
        }
    }

    authenticate(AUTH) {
        get(ApiPaths.ME) {
            val p = call.user
            call.respond(SessionDto(p.user, p.deviceId))
        }

        post(ApiPaths.LOGOUT) {
            val p = call.user
            io { auth.logout(p) }
            call.response.cookies.append(Cookie(SESSION_COOKIE, "", maxAge = 0, path = "/", httpOnly = true, secure = true,
                extensions = mapOf("SameSite" to "Strict")))
            call.respond(HttpStatusCode.NoContent)
        }

        get(ApiPaths.DEVICES) {
            val p = call.user
            call.respond(io { auth.devices(p) })
        }

        delete("${ApiPaths.DEVICES}/{id}") {
            val p = call.user
            io { auth.revokeDevice(p, call.parameters["id"]!!) }
            call.respond(HttpStatusCode.NoContent)
        }

        // A phone signs its watch in: the watch gets a device and tokens of its own, sent over the Data Layer.
        post(ApiPaths.WATCH_DEVICE) {
            val body = call.receive<WatchDeviceRequest>()
            val p = call.user
            if (p.viaCookie) throw AuthException(ErrorCodes.FORBIDDEN, "Only the phone app signs in watches")
            call.respond(io { auth.issueWatch(p, body.deviceName, body.deviceId) })
        }
    }
}

private fun browserName(agent: String): String = when {
    "Edg/" in agent -> "Edge"
    "Firefox/" in agent -> "Firefox"
    "Chrome/" in agent -> "Chrome"
    "Safari/" in agent -> "Safari"
    else -> "browser"
} + when {
    "Android" in agent -> " (Android)"
    "iPhone" in agent || "iPad" in agent -> " (iOS)"
    "Windows" in agent -> " (Windows)"
    "Mac OS" in agent -> " (macOS)"
    "Linux" in agent -> " (Linux)"
    else -> ""
}

/** Runs blocking work (the database, files, SSO) off the request threads. */
suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

/** The request body, refused when it is larger than [limit] bytes. */
suspend fun ApplicationCall.receiveLimited(limit: Long): ByteArray {
    val stream = receiveChannel().toInputStream()
    val bytes = io { stream.readNBytes(limit.toInt() + 1) }
    if (bytes.size > limit) throw com.zyagodin.booksound.server.library.LibraryException(ErrorCodes.BAD_REQUEST, "Too large")
    return bytes
}
