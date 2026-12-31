package com.zyagodin.booksound.server

import com.zyagodin.booksound.api.DeviceKind
import com.zyagodin.booksound.server.auth.AuthException
import com.zyagodin.booksound.server.auth.Identity
import com.zyagodin.booksound.server.auth.AuthService
import com.zyagodin.booksound.server.db.Database
import com.zyagodin.booksound.server.db.Schema
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AuthServiceTest {

    @Test
    fun `optional claims tolerate null or blank but reject wrong types and missing logout target`() {
        val provider = testSso(change = { it.replace(""""sid":"browser"""", """"sid":null,"azp":" """") })
        val (state, url) = provider.begin()
        assertNull(provider.finish(state, state, nonce(url)).identity.sid)
        assertEquals("browser", provider.logout(logoutToken(target = """"sub":null,"sid":"browser"""")).sid)
        for (invalid in listOf(""""sub":null,"sid":" """", """"sub":42,"sid":"browser""""))
            assertTrue(runCatching { provider.logout(logoutToken(target = invalid)) }.isFailure)
    }

    @Test
    fun `pending login eviction preserves new requests`() {
        val provider = testSso { 0L }
        val first = provider.begin()
        repeat(4095) { provider.begin() }
        val last = provider.begin()
        assertTrue(runCatching { provider.finish(first.first, first.first, nonce(first.second)) }.isFailure)
        assertEquals("subject-1", provider.finish(last.first, last.first, nonce(last.second)).identity.subject)
    }

    @Test
    fun `unknown key refresh is throttled and does not block cached signing keys`() {
        var now = 1_000_000L
        var calls = 0
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val tokens = com.zyagodin.booksound.server.auth.OidcTokens(testConfig, { now }) {
            if (++calls > 1) {
                started.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
            }
            val key = signingKey.toJson(org.jose4j.jwk.JsonWebKey.OutputControlLevel.PUBLIC_ONLY)
            """{"keys":[$key,{"kty":"oct","kid":"test","k":"AQID"}]}"""
        }
        val claims = """{"iss":"${testConfig.issuer}","aud":"client","sub":"ok","iat":1000,"exp":1300,"nonce":"abc"}"""
        val valid = signed(claims)
        val unknown = signed(claims, kid = "unknown")
        assertEquals("ok", tokens.identity(valid, "abc").subject)
        now += 59_999
        assertTrue(runCatching { tokens.identity(unknown, "abc") }.isFailure)
        assertEquals(1, calls)
        now++
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val miss = executor.submit<Boolean> { runCatching { tokens.identity(unknown, "abc") }.isFailure }
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val hit = executor.submit<String> { tokens.identity(valid, "abc").subject }
            assertEquals("ok", hit.get(3, java.util.concurrent.TimeUnit.SECONDS))
            release.countDown()
            assertTrue(miss.get())
            assertEquals(2, calls)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `a replaced refresh token used after the grace window revokes the device`() {
        val dir = Files.createTempDirectory("auth").toFile()
        var now = 1_000_000L
        try {
            Database(File(dir, "db")).use { db ->
                val auth = AuthService(db) { now }
                val user = auth.createUser("anna", testConfig.issuer, "sub", isAdmin = false)
                val device = auth.createDevice(user.id, "Watch", DeviceKind.WATCH, null)
                val first = auth.issueTokens(device, user)
                val second = auth.refresh(first.refreshToken)

                now += AuthService.LOST_REFRESH_GRACE_MS + 1
                val e = runCatching { auth.refresh(first.refreshToken) }.exceptionOrNull()
                assertEquals("unauthorized", (e as AuthException).code)
                // Revoked: the tokens it was given no longer work either.
                assertNull(auth.authenticate(second.accessToken, viaCookie = false))
                assertNotNull(runCatching { auth.refresh(second.refreshToken) }.exceptionOrNull())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `migration keeps existing admin ID, invalidates old credentials and never rebinds`() {
        val dir = Files.createTempDirectory("auth").toFile()
        try {
            val file = File(dir, "db")
            DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
                connection.createStatement().use { sql ->
                    sql.execute("CREATE TABLE schema_version (version INTEGER NOT NULL)")
                    sql.execute("INSERT INTO schema_version VALUES (3)")
                    Schema.migrations.take(3).flatMap { it.split(';') }.filter { it.isNotBlank() }.forEach { sql.execute(it) }
                    sql.execute("INSERT INTO users (id,name,is_admin,password_hash,created_at) VALUES ('old','HuTao',1,'hash',0)")
                    sql.execute("INSERT INTO playback VALUES ('old','book',12345,1.0,0,NULL,1,1,'phone',0,1)")
                }
            }
            Database(file).use { db ->
                val auth = AuthService(db)
                val device = auth.createDevice("old", "browser", DeviceKind.WEB, null)
                val old = auth.issueSession(device)
                assertNull(auth.authenticate(old, true))
                val phone = auth.createDevice("old", "phone", DeviceKind.PHONE, null)
                val tokens = auth.issueTokens(phone, auth.users().single())
                assertTrue(runCatching { auth.refresh(tokens.refreshToken) }.isFailure)
                auth.init(testConfig)
                assertTrue(runCatching { auth.signIn(testConfig, Identity("other", null), "Web") }.isFailure)
                assertTrue(auth.setupRequired)
                assertEquals("hash", db.tx { queryOne("SELECT password_hash FROM users") { it.getString(1) } })
                auth.signIn(testConfig, Identity("subject-1", null), "Web")
                assertNull(auth.authenticate(tokens.accessToken, false))
                assertTrue(runCatching { auth.refresh(tokens.refreshToken) }.isFailure)
                assertEquals(12345, db.tx { queryOne("SELECT position_ms FROM playback WHERE user_id = 'old'") { it.getInt(1) } })
                val user = auth.identity(testConfig.issuer, "subject-1")
                assertEquals("old", user.id)
                assertTrue(user.isAdmin)
                assertEquals("HuTao", user.name)
                assertNull(auth.authenticate(old, true))
                assertEquals("", db.tx { queryOne("SELECT password_hash FROM users") { it.getString(1) } })
                auth.init(testConfig)
                assertTrue(runCatching { auth.identity(testConfig.issuer, "HuTao") }.isFailure)
                assertTrue(runCatching { auth.identity("another", "subject-1") }.isFailure)
                assertTrue(runCatching { auth.createUser("HuTao", testConfig.issuer, "other", true) }.isFailure)
                assertTrue(runCatching { auth.deleteUser(user.id) }.isFailure)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `SSO state requires matching cookie, expires and cannot be replayed`() {
        var now = 0L
        val sso = testSso { now }
        val (state, url) = sso.begin()
        assertTrue(runCatching { sso.finish("other", state, "abc") }.isFailure)
        assertEquals("subject-1", sso.finish(state, state, nonce(url)).identity.subject)
        assertTrue(runCatching { sso.finish(state, state, "abc") }.isFailure)
        val expired = sso.begin().first
        now += 300_000
        assertTrue(runCatching { sso.finish(expired, expired, "abc") }.isFailure)
    }

    @Test
    fun `invalid signatures and mismatched OIDC claims are rejected`() {
        fun rejected(change: (String) -> String = { it }, wrongKey: Boolean = false) {
            val provider = testSso(change, wrongKey) { 1_000_000L }
            val (state, url) = provider.begin()
            assertTrue(runCatching { provider.finish(state, state, nonce(url)) }.isFailure)
        }
        rejected(wrongKey = true)
        rejected({ it.replace("subject-1", "another-user") })
        rejected({ it.replace("id.test", "other.test") })
        rejected({ it.replace("client", "other-client") })
        rejected({ it.replace("nonce", "missing") })
        rejected({ it.replace("1300", "999") })
        rejected({ it.replace("1000", "2000") })
    }

    @Test
    fun `logout rejects stale events, wrong event type, nonce and missing subject and sid`() {
        val provider = testSso { 1_000_000L }
        assertEquals("subject-1", provider.logout(logoutToken(1000)).subject)
        for (invalid in listOf(
            logoutToken(699),
            logoutToken(1000, target = """"other":"value""""),
            logoutToken(1000, extra = ""","nonce":"invalid""""),
            logoutToken(1000, extra = ""","exp":999"""),
            signed("""{"iss":"${testConfig.issuer}","aud":"client","sub":"subject-1","iat":1000,"jti":"a","events":{}}"""),
        )) assertTrue(runCatching { provider.logout(invalid) }.isFailure)
    }

    @Test
    fun `phone exchange is bound to the verifier, single use and revocable before redemption`() {
        val dir = Files.createTempDirectory("auth").toFile()
        var now = 0L
        try {
            Database(File(dir, "db")).use { db ->
                val auth = AuthService(db) { now }
                auth.init(testConfig)
                val who = Identity("subject-1", "phone-session")
                auth.signIn(testConfig, who.copy(sid = "web"), "Web")
                val user = auth.users().single()
                val phone = com.zyagodin.booksound.server.auth.Authentik.Phone("a".repeat(43), challenge)
                fun grant() = auth.phoneCode(testConfig.issuer, who, phone)
                fun exchange(code: String, proof: String = verifier) =
                    auth.exchangePhone(com.zyagodin.booksound.api.PhoneExchangeRequest(code, proof, "Pixel"))
                val first = grant()
                assertTrue(runCatching { exchange(first, "b".repeat(43)) }.isFailure)
                val login = exchange(first)
                assertEquals(user, login.user)
                assertTrue(runCatching { exchange(first) }.isFailure)
                val expired = grant()
                now += 60_000
                assertTrue(runCatching { exchange(expired) }.isFailure)
                // A backwards clock adjustment must not resurrect an already rejected grant.
                now--
                assertTrue(runCatching { exchange(expired) }.isFailure)
                val concurrent = grant()
                val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
                try {
                    val results = List(2) { pool.submit<Boolean> { runCatching { exchange(concurrent) }.isSuccess } }
                    assertEquals(1, results.count { it.get(5, java.util.concurrent.TimeUnit.SECONDS) })
                } finally {
                    pool.shutdownNow()
                }
                val revoked = grant()
                auth.backchannel(testConfig.issuer, com.zyagodin.booksound.server.auth.Logout(null, who.sid, "event"))
                assertTrue(runCatching { exchange(revoked) }.isFailure)
                assertNull(auth.authenticate(login.accessToken, false))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
