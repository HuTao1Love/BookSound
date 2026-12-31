package com.zyagodin.booksound.server.auth

import com.zyagodin.booksound.api.DeviceDto
import com.zyagodin.booksound.api.DeviceKind
import com.zyagodin.booksound.api.PhoneExchangeRequest
import com.zyagodin.booksound.api.TokenResponse
import com.zyagodin.booksound.api.UserDto
import com.zyagodin.booksound.server.db.Database
import com.zyagodin.booksound.server.db.Tx
import com.zyagodin.booksound.server.db.bool
import com.zyagodin.booksound.server.db.long
import com.zyagodin.booksound.server.db.str
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Who made a request: a user, from one of their devices. */
data class Principal(val userId: String, val userName: String, val isAdmin: Boolean, val deviceId: String, val viaCookie: Boolean) {
    val user get() = UserDto(userId, userName, isAdmin)
}

class AuthException(val code: String, message: String? = null) : Exception(message ?: code)

/**
 * Accounts, devices and tokens. Every token is a random secret stored only as a hash. Apps get a
 * short-lived access token and a refresh token that is replaced on every use; the web app gets a
 * session cookie. Revoking a device ends all of them.
 */
class AuthService(private val db: Database, private val clock: () -> Long = System::currentTimeMillis) {
    private val log = LoggerFactory.getLogger(AuthService::class.java)

    private data class Cached(val principal: Principal, val expiresAt: Long, val checkedAt: Long, val epoch: Long)

    private val cache = ConcurrentHashMap<String, Cached>()
    private val epoch = java.util.concurrent.atomic.AtomicLong()

    private fun invalidateCache() {
        epoch.incrementAndGet()
        cache.clear()
    }

    val setupRequired: Boolean get() = db.tx {
        queryOne("SELECT 1 FROM users WHERE subject IS NOT NULL LIMIT 1") { true } != true
    }

    /** Startup checks are read-only. Legacy credentials cannot authenticate while binding is pending. */
    fun init(config: SsoConfig) = db.tx {
        val existing = users()
        val bound = query("SELECT issuer FROM users WHERE subject IS NOT NULL") { it.str("issuer") }
        if (bound.isNotEmpty()) {
            require(bound.all { it == config.issuer }) { "SSO issuer changed. Check BOOKSOUND_ISSUER." }
        } else {
            requireNotNull(config.adminSubject) { "Set BOOKSOUND_ADMIN_SUB for initial binding" }
            require((config.confirmation?.length ?: 0) >= 32) { "Set a random BOOKSOUND_ADMIN_CONFIRMATION (32+ characters)" }
            if (existing.isNotEmpty()) existing.admin(config)
        }
        invalidateCache()
    }

    private fun List<UserDto>.admin(config: SsoConfig) = requireNotNull(singleOrNull {
        it.isAdmin && (config.adminName == null || config.adminName == it.name)
    }) { "Set BOOKSOUND_ADMIN_NAME to the exact existing administrator name" }

    internal fun signIn(config: SsoConfig, identity: Identity, browser: String): String = db.tx {
        if (setupRequired) {
            if (identity.subject != config.adminSubject) throw AuthException("forbidden")
            val existing = users()
            if (existing.isEmpty()) {
                createUser(config.adminName ?: "admin", config.issuer, identity.subject, true)
            } else {
                val admin = existing.admin(config)
                update("UPDATE users SET issuer = ?, subject = ? WHERE id = ?", config.issuer, identity.subject, admin.id)
                update("UPDATE users SET password_hash = ''")
                update("DELETE FROM tokens")
                update("UPDATE devices SET revoked_at = ?, previous_refresh_hash = NULL WHERE revoked_at IS NULL", clock())
            }
            invalidateCache()
        }
        val user = this@AuthService.identity(config.issuer, identity.subject)
        val device = createDevice(user.id, browser, DeviceKind.WEB, null)
        update("UPDATE devices SET oidc_sid = ? WHERE id = ?", identity.sid, device)
        issueSession(device)
    }

    fun revokeAll(userId: String) = db.tx {
        if (queryOne("SELECT 1 FROM users WHERE id = ?", userId) { 1 } == null) throw AuthException("not_found")
        update("UPDATE devices SET revoked_at = ?, previous_refresh_hash = NULL WHERE user_id = ? AND revoked_at IS NULL", clock(), userId)
        update("DELETE FROM tokens WHERE device_id IN (SELECT id FROM devices WHERE user_id = ?)", userId)
        synchronized(grants) { grants.values.removeIf { it.userId == userId } }
        invalidateCache()
        Unit
    }

    internal fun backchannel(issuer: String, message: Logout) = db.tx {
        update("DELETE FROM logout_receipts WHERE expires_at <= ?", clock())
        if (update("INSERT OR IGNORE INTO logout_receipts VALUES (?, ?)", Secrets.tokenHash(message.id), clock() + 600_000) == 0)
            return@tx
        // End all derived phone and watch grants too, even when the browser already signed out.
        val id = if (message.subject != null) {
            queryOne("SELECT id FROM users WHERE issuer = ? AND subject = ?", issuer, message.subject) { it.getString(1) }
        } else {
            queryOne("SELECT u.id FROM users u JOIN devices d ON u.id = d.user_id WHERE u.issuer = ? AND d.oidc_sid = ?",
                issuer, message.sid) { it.getString(1) }
                ?: synchronized(grants) {
                    grants.values.firstOrNull { it.issuer == issuer && it.identity.sid == message.sid }?.userId
                }
        }
        if (id != null) revokeAll(id)
    }

    fun issueWatch(p: Principal, name: String, syncId: String?): TokenResponse = db.tx {
        val active = queryOne("SELECT 1 FROM devices WHERE id = ? AND user_id = ? AND kind = 'PHONE' AND revoked_at IS NULL",
            p.deviceId, p.userId) { true }
        if (p.viaCookie || active != true) throw AuthException("forbidden")
        issueTokens(createDevice(p.userId, name, DeviceKind.WATCH, syncId), p.user)
    }

    fun identity(issuer: String, subject: String): UserDto = db.tx {
        queryOne("SELECT id, name, is_admin FROM users WHERE issuer = ? AND subject = ?", issuer, subject) {
            UserDto(it.str("id")!!, it.str("name")!!, it.bool("is_admin"))
        } ?: throw AuthException("forbidden")
    }

    fun createUser(name: String, issuer: String, subject: String, isAdmin: Boolean): UserDto = db.tx {
        val clean = name.trim()
        if (clean.isEmpty() || clean.length > 64 || subject.isBlank() || subject.length > 255) throw AuthException("bad_request")
        if (queryOne("SELECT 1 FROM users WHERE issuer = ? AND subject = ?", issuer, subject) { 1 } != null)
            throw AuthException("conflict")
        val previous = queryOne("SELECT id, subject FROM users WHERE name = ?", clean) {
            it.str("id")!! to it.str("subject")
        }
        if (previous != null) {
            if (previous.second != null) throw AuthException("conflict")
            update("UPDATE users SET issuer = ?, subject = ? WHERE id = ?", issuer, subject, previous.first)
            return@tx identity(issuer, subject)
        }
        val id = UUID.randomUUID().toString()
        update("INSERT INTO users (id,name,password_hash,is_admin,created_at,issuer,subject) VALUES (?,?,'',?,?,?,?)",
            id, clean, isAdmin, clock(), issuer, subject)
        UserDto(id, clean, isAdmin)
    }

    fun users(): List<UserDto> = db.tx {
        query("SELECT id, name, is_admin FROM users ORDER BY name") { UserDto(it.str("id")!!, it.str("name")!!, it.bool("is_admin")) }
    }

    fun updateUser(id: String, isAdmin: Boolean?) {
        db.tx {
            if (isAdmin == false) requireAnotherAdmin(id)
            if (isAdmin == null) throw AuthException("bad_request")
            if (update("UPDATE users SET is_admin = ? WHERE id = ?", isAdmin, id) == 0) throw AuthException("not_found")
        }
        invalidateCache()
    }

    fun deleteUser(id: String) {
        db.tx {
            requireAnotherAdmin(id)
            update("DELETE FROM users WHERE id = ?", id)
        }
        invalidateCache()
    }

    private fun Tx.requireAnotherAdmin(userId: String) {
        val admins = query("SELECT id FROM users WHERE is_admin = 1 AND subject IS NOT NULL") { it.str("id")!! }
        if (admins == listOf(userId)) throw AuthException("conflict", "The last admin can't be removed")
    }

    // Always take the database transaction lock before the grants lock, including during revocation.
    private data class Grant(
        val userId: String, val issuer: String, val identity: Identity, val challenge: String, val expires: Long,
    )
    private val grants = LinkedHashMap<String, Grant>()

    internal fun phoneCode(issuer: String, identity: Identity, phone: Authentik.Phone): String = db.tx {
        val user = this@AuthService.identity(issuer, identity.subject)
        val now = clock()
        val code = Secrets.token()
        synchronized(grants) {
            grants.values.removeIf { it.expires <= now }
            if (grants.size >= 4096) grants.remove(grants.keys.first())
            grants[Secrets.tokenHash(code)] = Grant(user.id, issuer, identity, phone.challenge, now + 60_000)
        }
        code
    }

    internal fun exchangePhone(body: PhoneExchangeRequest): TokenResponse = db.tx {
        if (body.code.length != 43 || body.verifier.length != 43) throw AuthException("invalid_credentials")
        val hash = Secrets.tokenHash(body.code)
        val challenge = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(body.verifier.toByteArray(Charsets.UTF_8)))
        val grant = synchronized(grants) {
            val current = grants[hash] ?: throw AuthException("invalid_credentials")
            if (current.expires <= clock()) {
                grants.remove(hash)
                throw AuthException("invalid_credentials")
            }
            if (!sameSecret(current.challenge, challenge)) throw AuthException("invalid_credentials")
            grants.remove(hash)
            current
        }
        val user = identity(grant.issuer, grant.identity.subject)
        if (user.id != grant.userId) throw AuthException("invalid_credentials")
        val device = createDevice(user.id, body.deviceName, DeviceKind.PHONE, body.deviceId)
        update("UPDATE devices SET oidc_sid = ? WHERE id = ?", grant.identity.sid, device)
        issueTokens(device, user)
    }

    // ----------------------------------------------------------------------------------- devices

    fun createDevice(userId: String, name: String, kind: DeviceKind, syncId: String?): String {
        val id = UUID.randomUUID().toString()
        db.tx {
            update(
                "INSERT INTO devices (id, user_id, name, kind, sync_id, created_at, last_seen_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, userId, name.trim().take(80).ifEmpty { kind.name.lowercase() }, kind, syncId?.take(80), clock(), clock(),
            )
        }
        return id
    }

    /** Access and refresh tokens for an app on [deviceId]. */
    fun issueTokens(deviceId: String, user: UserDto): TokenResponse {
        val access = Secrets.token()
        val refresh = Secrets.token()
        val expires = clock() + ACCESS_TTL_MS
        db.tx {
            if (queryOne("SELECT 1 FROM devices WHERE id = ? AND user_id = ? AND revoked_at IS NULL", deviceId, user.id) { true } != true)
                throw AuthException("unauthorized")
            update("DELETE FROM tokens WHERE device_id = ?", deviceId)
            update("INSERT INTO tokens (hash, device_id, kind, expires_at) VALUES (?, ?, 'ACCESS', ?)", Secrets.tokenHash(access), deviceId, expires)
            update("INSERT INTO tokens (hash, device_id, kind, expires_at) VALUES (?, ?, 'REFRESH', ?)", Secrets.tokenHash(refresh), deviceId, clock() + REFRESH_TTL_MS)
        }
        invalidateCache()
        return TokenResponse(access, expires, refresh, deviceId, user)
    }

    /**
     * Replaces a refresh token with a new pair. A token that was already replaced revokes the device (it leaked),
     * except shortly after the replacement: then the answer most likely never reached the device (a watch on a
     * flaky link) and it retries, so it gets a fresh pair and the one it never saw stops working.
     */
    @Synchronized
    fun refresh(refreshToken: String): TokenResponse {
        val hash = Secrets.tokenHash(refreshToken)
        val now = clock()
        val found = db.tx {
            queryOne(
                """SELECT d.id AS device_id, u.id AS user_id, u.name, u.is_admin FROM tokens t
                   JOIN devices d ON d.id = t.device_id JOIN users u ON u.id = d.user_id
                   WHERE t.hash = ? AND t.kind = 'REFRESH' AND t.expires_at > ? AND d.revoked_at IS NULL AND u.subject IS NOT NULL""",
                hash, now,
            ) { it.str("device_id")!! to UserDto(it.str("user_id")!!, it.str("name")!!, it.bool("is_admin")) }
        }
        if (found == null) {
            data class Replaced(val deviceId: String, val refreshedAt: Long?, val user: UserDto)
            val replaced = db.tx {
                queryOne(
                    """SELECT d.id AS device_id, d.refreshed_at, u.id AS user_id, u.name, u.is_admin FROM devices d
                       JOIN users u ON u.id = d.user_id WHERE d.previous_refresh_hash = ? AND d.revoked_at IS NULL AND u.subject IS NOT NULL""",
                    hash,
                ) { Replaced(it.str("device_id")!!, it.long("refreshed_at"), UserDto(it.str("user_id")!!, it.str("name")!!, it.bool("is_admin"))) }
            } ?: throw AuthException("unauthorized")
            if (replaced.refreshedAt != null && now - replaced.refreshedAt <= LOST_REFRESH_GRACE_MS) {
                // The window doesn't move: a token can be retried only within it of its first replacement.
                return issueTokens(replaced.deviceId, replaced.user)
            }
            log.warn("A replaced refresh token was used again; revoking device {}", replaced.deviceId)
            revokeDevice(replaced.deviceId)
            throw AuthException("unauthorized")
        }
        val (deviceId, user) = found
        db.tx {
            update("UPDATE devices SET previous_refresh_hash = ?, refreshed_at = ?, last_seen_at = ? WHERE id = ?", hash, now, now, deviceId)
        }
        return issueTokens(deviceId, user)
    }

    /** A web session: one long-lived token kept in an HttpOnly cookie, extended while it is used. */
    fun issueSession(deviceId: String): String {
        val token = Secrets.token()
        db.tx { update("INSERT INTO tokens (hash, device_id, kind, expires_at) VALUES (?, ?, 'SESSION', ?)", Secrets.tokenHash(token), deviceId, clock() + SESSION_TTL_MS) }
        return token
    }

    /** The principal for an access token or session cookie, or null. */
    fun authenticate(token: String, viaCookie: Boolean): Principal? = db.tx {
        val hash = Secrets.tokenHash(token)
        val now = clock()
        val generation = epoch.get()
        cache[hash]?.let { c ->
            if (c.epoch == generation && c.principal.viaCookie == viaCookie && c.expiresAt > now && now - c.checkedAt < CACHE_MS) return@tx c.principal
        }
        val kind = if (viaCookie) "SESSION" else "ACCESS"
        data class Row(val principal: Principal, val expiresAt: Long)
        val row = db.tx {
            queryOne(
                """SELECT d.id AS device_id, u.id AS user_id, u.name, u.is_admin, t.expires_at FROM tokens t
                   JOIN devices d ON d.id = t.device_id JOIN users u ON u.id = d.user_id
                   WHERE t.hash = ? AND t.kind = ? AND t.expires_at > ? AND d.revoked_at IS NULL AND u.subject IS NOT NULL""",
                hash, kind, now,
            ) { Row(Principal(it.str("user_id")!!, it.str("name")!!, it.bool("is_admin"), it.str("device_id")!!, viaCookie), it.long("expires_at")!!) }
        } ?: run {
            cache.remove(hash)
            return@tx null
        }
        var expiresAt = row.expiresAt
        db.tx {
            update("UPDATE devices SET last_seen_at = ? WHERE id = ?", now, row.principal.deviceId)
            if (viaCookie && row.expiresAt - now < SESSION_TTL_MS / 2) {
                expiresAt = now + SESSION_TTL_MS
                update("UPDATE tokens SET expires_at = ? WHERE hash = ?", expiresAt, hash)
            }
        }
        if (epoch.get() != generation) return@tx null
        cache[hash] = Cached(row.principal, expiresAt, now, generation)
        row.principal
    }

    fun logout(principal: Principal) = revokeDevice(principal.deviceId)

    fun active(deviceId: String): Boolean = db.tx {
        queryOne("""SELECT 1 FROM tokens t JOIN devices d ON t.device_id = d.id
            WHERE d.id = ? AND d.revoked_at IS NULL AND t.kind IN ('SESSION','ACCESS') AND t.expires_at > ?""",
            deviceId, clock()) { true } == true
    }

    fun devices(principal: Principal): List<DeviceDto> = db.tx {
        query(
            "SELECT * FROM devices WHERE user_id = ? AND revoked_at IS NULL ORDER BY COALESCE(last_seen_at, created_at) DESC",
            principal.userId,
        ) {
            DeviceDto(
                it.str("id")!!, it.str("name")!!, DeviceKind.valueOf(it.str("kind")!!),
                it.long("created_at")!!, it.long("last_seen_at"), it.str("id") == principal.deviceId,
            )
        }
    }

    fun revokeDevice(principal: Principal, deviceId: String) {
        val owner = db.tx { queryOne("SELECT user_id FROM devices WHERE id = ?", deviceId) { it.str("user_id") } }
        if (owner != principal.userId && !principal.isAdmin) throw AuthException("not_found")
        revokeDevice(deviceId)
    }

    private fun revokeDevice(deviceId: String) {
        db.tx {
            update("UPDATE devices SET revoked_at = ? WHERE id = ?", clock(), deviceId)
            update("DELETE FROM tokens WHERE device_id = ?", deviceId)
        }
        invalidateCache()
    }

    companion object {
        const val ACCESS_TTL_MS = 60 * 60 * 1000L
        const val REFRESH_TTL_MS = 180L * 24 * 60 * 60 * 1000
        const val SESSION_TTL_MS = 30L * 24 * 60 * 60 * 1000
        /** How long a replaced refresh token may be retried, for an answer lost on the way. */
        const val LOST_REFRESH_GRACE_MS = 2 * 60 * 1000L
        private const val CACHE_MS = 30_000L
    }
}
