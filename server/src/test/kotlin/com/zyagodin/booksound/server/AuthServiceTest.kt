package com.zyagodin.booksound.server

import com.zyagodin.booksound.api.DeviceKind
import com.zyagodin.booksound.server.auth.AuthException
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
                assertNotNull(auth.authenticate(old, true))
                val phone = auth.createDevice("old", "phone", DeviceKind.PHONE, null)
                val tokens = auth.issueTokens(phone, auth.users().single())
                val rotated = auth.refresh(tokens.refreshToken)
                auth.init(testConfig)
                assertNull(auth.authenticate(rotated.accessToken, false))
                assertTrue(runCatching { auth.refresh(rotated.refreshToken) }.isFailure)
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
        val state = sso.begin().first
        assertTrue(runCatching { sso.finish("other", state, "abc") }.isFailure)
        assertEquals("subject-1", sso.finish(state, state, "abc"))
        assertTrue(runCatching { sso.finish(state, state, "abc") }.isFailure)
        val expired = sso.begin().first
        now += 300_000
        assertTrue(runCatching { sso.finish(expired, expired, "abc") }.isFailure)
    }

    @Test
    fun `pairing requires a live web session, expires and is single use`() {
        val dir = Files.createTempDirectory("auth").toFile()
        var now = 0L
        try {
            Database(File(dir, "db")).use { db ->
                val auth = AuthService(db) { now }
                auth.init(testConfig)
                val user = auth.users().single()
                val token = auth.issueSession(auth.createDevice(user.id, "browser", DeviceKind.WEB, null))
                val web = auth.authenticate(token, true)!!
                assertNull(auth.authenticate(token, false))
                fun pair(code: String) = auth.pair(code, "watch", DeviceKind.WATCH, null)
                val first = auth.pairingCode(web)
                assertEquals(user, pair(first).user)
                assertTrue(runCatching { pair(first) }.isFailure)
                val expired = auth.pairingCode(web)
                now += 300_000
                assertTrue(runCatching { pair(expired) }.isFailure)
                val revoked = auth.pairingCode(web)
                auth.logout(web)
                assertTrue(runCatching { pair(revoked) }.isFailure)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
