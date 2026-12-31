package com.zyagodin.booksound.server

import com.zyagodin.booksound.api.ApiJson
import com.zyagodin.booksound.api.ApiPaths
import com.zyagodin.booksound.api.ChangeSetDto
import com.zyagodin.booksound.api.DeviceKind
import com.zyagodin.booksound.api.LibraryEntryDto
import com.zyagodin.booksound.api.PhoneExchangeRequest
import com.zyagodin.booksound.api.MetadataDto
import com.zyagodin.booksound.api.MetadataPatch
import com.zyagodin.booksound.api.PlaybackDto
import com.zyagodin.booksound.api.PullResponse
import com.zyagodin.booksound.api.PushRequest
import com.zyagodin.booksound.api.PushResponse
import com.zyagodin.booksound.api.RefreshRequest
import com.zyagodin.booksound.api.SessionDto
import com.zyagodin.booksound.api.StampDto
import com.zyagodin.booksound.api.StatusDto
import com.zyagodin.booksound.api.TokenResponse
import com.zyagodin.booksound.api.UploadCreateRequest
import com.zyagodin.booksound.api.UploadDto
import com.zyagodin.booksound.api.UploadKind
import com.zyagodin.booksound.api.UploadResultDto
import com.zyagodin.booksound.api.UserCreateRequest
import com.zyagodin.booksound.core.TestMedia
import com.zyagodin.booksound.core.io.ByteArraySource
import com.zyagodin.booksound.core.io.StreamSink
import com.zyagodin.booksound.core.metadata.AudioProbe
import com.zyagodin.booksound.core.metadata.mp4.Mp4TagSpec
import com.zyagodin.booksound.core.metadata.mp4.Mp4TagWriter
import com.zyagodin.booksound.core.model.BookMetadata
import com.zyagodin.booksound.core.model.Chapter
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.KSerializer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class ServerTest {
    private lateinit var dataDir: File
    private lateinit var ctx: ServerContext

    @Before
    fun setUp() {
        dataDir = Files.createTempDirectory("booksound-test").toFile()
        val config = ServerConfig.fromEnvironment(mapOf("BOOKSOUND_DATA" to dataDir.absolutePath, "BOOKSOUND_TORRENTS" to "off"))
        config.createDirectories()
        ctx = ServerContext(config, testSso())
        ctx.auth.init(testConfig)
        ctx.imports.start()
    }

    @After
    fun tearDown() {
        ctx.close()
        dataDir.deleteRecursively()
    }

    private fun server(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { booksound(ctx) }
        block()
    }

    private suspend inline fun <reified T> HttpResponse.body(serializer: KSerializer<T>): T = ApiJson.decodeFromString(serializer, bodyAsText())

    private fun <T> HttpRequestBuilder.json(serializer: KSerializer<T>, value: T) {
        contentType(ContentType.Application.Json)
        setBody(ApiJson.encodeToString(serializer, value))
    }

    private suspend fun ApplicationTestBuilder.webLogin(): String {
        val browser = createClient { followRedirects = false }
        val start = browser.post("/api/auth/sso") {
            header(ApiPaths.CSRF_HEADER, "1")
            contentType(ContentType.Application.Json)
            setBody("""{"confirmation":"${testConfig.confirmation}"}""")
        }
        val url = ApiJson.decodeFromString<Map<String, String>>(start.bodyAsText()).getValue("url")
        val state = start.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
        assertTrue(url.contains("code_challenge_method=S256"))
        val callback = "/api/auth/callback?state=" + state.substringAfter('=') + "&code=" + nonce(url)
        val login = browser.get(callback) { header(HttpHeaders.Cookie, state) }
        assertEquals("/", login.headers[HttpHeaders.Location])
        val cookie = login.headers.getAll(HttpHeaders.SetCookie)!!.first { it.startsWith("__Host-bs_session=") }
        assertTrue(cookie.contains("HttpOnly") && cookie.contains("Secure"))
        return cookie.substringBefore(';')
    }

    @Test
    fun `trusted proxy prefers real IP and only falls back to the last XFF when absent`() {
        val proxy = "192.168.100.1"
        fun resolve(real: String?, xff: String, trusted: Boolean = true, https: Boolean = true) =
            com.zyagodin.booksound.server.http.clientInfo(proxy, false, io.ktor.http.Headers.build {
                real?.let { append("X-Real-IP", it) }
                append("X-Forwarded-For", xff)
            }, if (trusted) setOf(java.net.InetAddress.getByName(proxy)) else emptySet(), https)
        val result = resolve("203.0.113.1", "192.0.2.3")
        assertTrue(result.https)
        assertEquals("203.0.113.1", result.address)
        assertEquals("192.0.2.3", resolve(null, "203.0.113.1, 192.0.2.3").address)
        assertEquals(resolve("2001:db8::1", ""), resolve(null, "2001:0db8:0:0:0:0:0:1"))
        for (invalid in listOf("localhost", "127.1", "256.0.0.1", "1.2.3.4:80", "fe80::1%1", ""))
            assertEquals(proxy, resolve(invalid, "192.0.2.3").address)
        val direct = resolve("203.0.113.1", "192.0.2.3", trusted = false)
        assertTrue(!direct.https && direct.address == proxy)
        assertTrue(!resolve(null, "bad", https = false).https)
    }

    @Test
    fun `backchannel has a separate rate limit and SSO accepts nullable confirmation after setup`() = server {
        repeat(60) { assertEquals(HttpStatusCode.BadRequest, client.post("/api/auth/backchannel-logout").status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.post("/api/auth/backchannel-logout").status)
        val session = webLogin()
        suspend fun start(body: String) = client.post("/api/auth/sso") {
            header(ApiPaths.CSRF_HEADER, "1")
            contentType(ContentType.Application.Json)
            setBody(body)
        }.status
        assertEquals(HttpStatusCode.OK, start(""))
        assertEquals(HttpStatusCode.OK, start("""{"confirmation":null}"""))
        assertEquals(HttpStatusCode.BadRequest, start("invalid"))
        assertEquals(HttpStatusCode.PayloadTooLarge, start("{}".padEnd(4097)))
        val logout = client.post(ApiPaths.LOGOUT) {
            header(HttpHeaders.Cookie, session)
            header(ApiPaths.CSRF_HEADER, "1")
        }
        val cleared = logout.headers[HttpHeaders.SetCookie]!!
        assertTrue(cleared.startsWith("__Host-bs_session=") && "SameSite=Strict" in cleared && "Secure" in cleared)
        assertEquals(HttpStatusCode.Unauthorized, client.get(ApiPaths.ME) { header(HttpHeaders.Cookie, session) }.status)
    }

    private suspend fun ApplicationTestBuilder.setupAndLogin(): TokenResponse {
        if (ctx.auth.setupRequired) webLogin()
        val browser = createClient { followRedirects = false }
        val state = "a".repeat(43)
        val start = browser.get("${ApiPaths.PHONE_START}?state=$state&code_challenge=$challenge")
        val cookie = start.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
        val url = start.headers[HttpHeaders.Location]!!
        val callback = "/api/auth/callback?state=" + cookie.substringAfter('=') + "&code=" + nonce(url)
        val result = browser.get(callback) { header(HttpHeaders.Cookie, cookie) }
        val redirect = result.headers[HttpHeaders.Location]!!
        assertTrue(redirect.startsWith("${ApiPaths.PHONE_CALLBACK}?state=$state&code="))
        assertTrue(result.headers.getAll(HttpHeaders.SetCookie)!!.none { it.startsWith("__Host-bs_session=") })
        val code = redirect.substringAfter("&code=")
        assertTrue(code.matches(Regex("[A-Za-z0-9_-]{43}")))
        val login = client.post(ApiPaths.PHONE_EXCHANGE) {
            json(PhoneExchangeRequest.serializer(), PhoneExchangeRequest(code, verifier, "Pixel"))
        }
        assertEquals(HttpStatusCode.OK, login.status)
        return login.body(TokenResponse.serializer())
    }

    @Test
    fun `migration requires owner confirmation and a successful callback`() = server {
        val refused = client.post("/api/auth/sso") {
            header(ApiPaths.CSRF_HEADER, "1")
            contentType(ContentType.Application.Json)
            setBody("""{"confirmation":"wrong"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertTrue(ctx.auth.users().isEmpty())
        webLogin()
        assertTrue(!ctx.auth.setupRequired)
        assertTrue(ctx.auth.users().single().isAdmin)
    }

    @Test
    fun `authentik logout revokes web and paired devices and replay leaves the next login intact`() = server {
        val cookie = webLogin()
        val phone = setupAndLogin()
        val rotated = ctx.auth.refresh(phone.refreshToken)
        suspend fun notify(token: String) = client.post("/api/auth/backchannel-logout") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("logout_token=$token")
        }.status
        val token = logoutToken()
        assertEquals(HttpStatusCode.BadRequest, notify("invalid"))
        assertEquals(HttpStatusCode.OK, client.get(ApiPaths.ME) { bearer(rotated) }.status)
        assertEquals(HttpStatusCode.OK, notify(token))
        assertEquals(HttpStatusCode.Unauthorized, client.get(ApiPaths.ME) { bearer(rotated) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get(ApiPaths.ME) { header(HttpHeaders.Cookie, cookie) }.status)
        assertTrue(runCatching { ctx.auth.refresh(phone.refreshToken) }.isFailure)
        assertTrue(runCatching { ctx.auth.refresh(rotated.refreshToken) }.isFailure)
        val newCookie = webLogin()
        assertEquals(HttpStatusCode.OK, notify(token))
        assertEquals(HttpStatusCode.OK, client.get(ApiPaths.ME) { header(HttpHeaders.Cookie, newCookie) }.status)
        assertEquals(HttpStatusCode.OK, notify(logoutToken(target = """"sid":"browser"""", id = "other")))
        assertEquals(HttpStatusCode.Unauthorized, client.get(ApiPaths.ME) { header(HttpHeaders.Cookie, newCookie) }.status)
    }

    @Test
    fun `only an admin can revoke all sessions of a user`() = server {
        val admin = setupAndLogin()
        val user = ctx.auth.createUser("guest", testConfig.issuer, "guest-sub", false)
        val guest = guestTokens()
        val path = ApiPaths.ADMIN_USERS + "/" + user.id + "/revoke"
        assertEquals(HttpStatusCode.Forbidden, client.post(path) { bearer(guest) }.status)
        assertEquals(HttpStatusCode.OK, client.get(ApiPaths.ME) { bearer(guest) }.status)
        assertEquals(HttpStatusCode.NoContent, client.post(path) { bearer(admin) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get(ApiPaths.ME) { bearer(guest) }.status)
        assertEquals(HttpStatusCode.OK, client.get(ApiPaths.ME) { bearer(admin) }.status)
        assertTrue(runCatching { ctx.auth.refresh(guest.refreshToken) }.isFailure)
    }

    private fun guestTokens(): TokenResponse {
        val guest = ctx.auth.identity(testConfig.issuer, "guest-sub")
        return ctx.auth.issueTokens(ctx.auth.createDevice(guest.id, "Guest", DeviceKind.PHONE, null), guest)
    }

    private fun HttpRequestBuilder.bearer(tokens: TokenResponse) = header(HttpHeaders.Authorization, "Bearer ${tokens.accessToken}")

    /** A small BookSound M4B, as the phone writes them. */
    private fun bookFile(id: String, title: String): ByteArray {
        val out = ByteArrayOutputStream()
        val chapters = listOf(Chapter(0, "One", 0, 400), Chapter(1, "Two", 400, 928))
        Mp4TagWriter.write(ByteArraySource(TestMedia.aacMp4()), StreamSink(out), Mp4TagSpec(id, BookMetadata(title, author = "Author"), chapters, null))
        return out.toByteArray()
    }

    @Test
    fun `everything but the status needs a login`() = server {
        val status = client.get(ApiPaths.STATUS).body(StatusDto.serializer())
        assertTrue(status.setupRequired)
        assertEquals(HttpStatusCode.Unauthorized, client.get(ApiPaths.BOOKS).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get(ApiPaths.BOOKS) { header(HttpHeaders.Authorization, "Bearer nonsense") }.status)
        for (route in listOf("setup", "login", "web-login", "password")) {
            assertEquals(HttpStatusCode.NotFound, client.post("/api/auth/$route").status)
        }
    }

    @Test
    fun `login, refresh and revoke`() = server {
        val tokens = setupAndLogin()
        assertEquals(HttpStatusCode.OK, client.get(ApiPaths.BOOKS) { bearer(tokens) }.status)

        val refreshed = client.post(ApiPaths.REFRESH) { json(RefreshRequest.serializer(), RefreshRequest(tokens.refreshToken)) }.body(TokenResponse.serializer())
        // The old access token ends with the refresh.
        assertEquals(HttpStatusCode.Unauthorized, client.get(ApiPaths.BOOKS) { bearer(tokens) }.status)
        assertEquals(HttpStatusCode.OK, client.get(ApiPaths.BOOKS) { bearer(refreshed) }.status)

        // Retrying the replaced token right away (the answer got lost) gives a new pair; the unseen one stops working.
        val retried = client.post(ApiPaths.REFRESH) { json(RefreshRequest.serializer(), RefreshRequest(tokens.refreshToken)) }
        assertEquals(HttpStatusCode.OK, retried.status)
        val again = retried.body(TokenResponse.serializer())
        assertEquals(HttpStatusCode.Unauthorized, client.get(ApiPaths.BOOKS) { bearer(refreshed) }.status)
        assertEquals(HttpStatusCode.OK, client.get(ApiPaths.BOOKS) { bearer(again) }.status)
    }

    @Test
    fun `phone exchange enforces byte limit and strict UTF-8 before checking credentials`() = server {
        suspend fun exchange(bytes: ByteArray) = client.post(ApiPaths.PHONE_EXCHANGE) {
            contentType(ContentType.Application.Json)
            setBody(bytes)
        }.status
        val prefix = """{"code":"${"a".repeat(43)}","verifier":"$verifier","deviceName":"""".toByteArray()
        val suffix = "\"}".toByteArray()
        val valid = prefix + "Pixel".toByteArray() + suffix
        assertEquals(HttpStatusCode.Unauthorized, exchange(valid + ByteArray(4096 - valid.size) { 32 }))
        assertEquals(HttpStatusCode.PayloadTooLarge, exchange(valid + ByteArray(4097 - valid.size) { 32 }))
        assertEquals(HttpStatusCode.BadRequest, exchange(prefix + byteArrayOf(0xc3.toByte()) + suffix))
        assertEquals(HttpStatusCode.BadRequest, exchange(byteArrayOf()))
    }

    @Test
    fun `cancelled phone login returns to the fixed app callback and consumes state`() = server {
        webLogin()
        val browser = createClient { followRedirects = false }
        val state = "a".repeat(43)
        val start = browser.get("${ApiPaths.PHONE_START}?state=$state&code_challenge=$challenge&redirect_uri=https://other.test")
        val cookie = start.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
        val callback = "/api/auth/callback?state=" + cookie.substringAfter('=')
        val denied = browser.get("$callback&error=access_denied") { header(HttpHeaders.Cookie, cookie) }
        assertEquals("${ApiPaths.PHONE_CALLBACK}?state=$state&error=sso", denied.headers[HttpHeaders.Location])
        val replay = browser.get("$callback&code=" + nonce(start.headers[HttpHeaders.Location]!!)) {
            header(HttpHeaders.Cookie, cookie)
        }
        assertEquals("/login?error=sso", replay.headers[HttpHeaders.Location])
    }

    @Test
    fun `only phones provision watches and old pairing routes are disabled`() = server {
        val start = "${ApiPaths.PHONE_START}?state=${"a".repeat(43)}&code_challenge=$challenge"
        assertEquals(HttpStatusCode.Forbidden, client.get(start).status)
        val phone = setupAndLogin()
        assertEquals(HttpStatusCode.BadRequest, client.get("$start&state=duplicate").status)
        assertEquals(HttpStatusCode.BadRequest, client.get(ApiPaths.PHONE_START).status)
        for (path in listOf("/api/auth/pair", "/api/auth/pair-code")) {
            assertEquals(HttpStatusCode.NotFound, client.post(path).status)
        }
        suspend fun provision(token: TokenResponse) = client.post(ApiPaths.WATCH_DEVICE) {
            bearer(token)
            contentType(ContentType.Application.Json)
            setBody("""{"deviceName":"Watch"}""")
        }
        val watch = provision(phone).body(TokenResponse.serializer())
        assertTrue(watch.deviceId != phone.deviceId && watch.user == phone.user)
        assertEquals(HttpStatusCode.Forbidden, provision(watch).status)
    }

    @Test
    fun `web session needs the csrf header to change things`() = server {
        val session = webLogin()
        assertEquals(HttpStatusCode.Unauthorized, client.post(ApiPaths.LOGOUT) { header(HttpHeaders.Cookie, session) }.status)
        assertEquals(HttpStatusCode.OK, client.get(ApiPaths.ME) { header(HttpHeaders.Cookie, session) }.status)
        val push = PushRequest(ChangeSetDto())
        assertEquals(HttpStatusCode.Unauthorized, client.post(ApiPaths.SYNC_PUSH) { header(HttpHeaders.Cookie, session); json(PushRequest.serializer(), push) }.status)
        assertEquals(HttpStatusCode.OK, client.post(ApiPaths.SYNC_PUSH) { header(HttpHeaders.Cookie, session); header(ApiPaths.CSRF_HEADER, "1"); json(PushRequest.serializer(), push) }.status)
    }

    @Test
    fun `uploaded book is served with ranges, synced per user and retagged`() = server {
        val tokens = setupAndLogin()
        val id = "11111111-2222-3333-4444-555555555555"
        val bytes = bookFile(id, "My Book")

        val upload = client.post(ApiPaths.UPLOADS) { bearer(tokens); json(UploadCreateRequest.serializer(), UploadCreateRequest("book.m4b", bytes.size.toLong(), UploadKind.BOOK)) }
            .body(UploadDto.serializer())
        val half = bytes.size / 2
        val first = client.put(ApiPaths.upload(upload.id)) { bearer(tokens); header(HttpHeaders.ContentRange, "bytes 0-${half - 1}/${bytes.size}"); setBody(bytes.copyOfRange(0, half)) }
        assertEquals(HttpStatusCode.OK, first.status)
        // Under way: listed for every device with who sends it and how far it got.
        val underWay = client.get(ApiPaths.UPLOADS) { bearer(tokens) }.bodyAsText()
        assertTrue(underWay, underWay.contains("\"from\":\"admin · Pixel\"") && underWay.contains("\"receivedBytes\":$half"))
        // A chunk that doesn't continue where the server is gets told where to resume.
        val wrong = client.put(ApiPaths.upload(upload.id)) { bearer(tokens); header(HttpHeaders.ContentRange, "bytes 0-9/${bytes.size}"); setBody(bytes.copyOfRange(0, 10)) }
        assertEquals(HttpStatusCode.Conflict, wrong.status)
        assertEquals(half.toString(), wrong.headers["Upload-Offset"])
        client.put(ApiPaths.upload(upload.id)) { bearer(tokens); header(HttpHeaders.ContentRange, "bytes $half-${bytes.size - 1}/${bytes.size}"); setBody(bytes.copyOfRange(half, bytes.size)) }
        val result = client.post(ApiPaths.uploadComplete(upload.id)) { bearer(tokens) }.body(UploadResultDto.serializer())
        val book = result.book!!
        assertEquals(id, book.id)
        assertEquals("Author/My Book.m4b", book.relativePath)
        assertEquals(2, book.chapters.size)

        val whole = client.get(ApiPaths.bookFile(id)) { bearer(tokens) }
        assertArrayEquals(bytes, whole.bodyAsBytes())
        val part = client.get(ApiPaths.bookFile(id)) { bearer(tokens); header(HttpHeaders.Range, "bytes=10-19") }
        assertEquals(HttpStatusCode.PartialContent, part.status)
        assertArrayEquals(bytes.copyOfRange(10, 20), part.bodyAsBytes())

        // Positions belong to a user; a second user starts from nothing.
        val playback = PlaybackDto(id, 300, 1.2f, false, 1_000, StampDto(1, 1_000, "phone"))
        val pushed = client.post(ApiPaths.SYNC_PUSH) { bearer(tokens); json(PushRequest.serializer(), PushRequest(ChangeSetDto(playback = listOf(playback)))) }
            .body(PushResponse.serializer())
        assertTrue("playback:$id" in pushed.accepted)
        val pull = client.get(ApiPaths.SYNC_PULL + "?since=0") { bearer(tokens) }.body(PullResponse.serializer())
        assertEquals(listOf(id), pull.changes.books.map { it.id })
        assertEquals(300L, pull.changes.playback.single().positionMs)
        val again = client.get(ApiPaths.SYNC_PULL + "?since=${pull.cursor}") { bearer(tokens) }.body(PullResponse.serializer())
        assertTrue(again.changes.books.isEmpty() && again.changes.playback.isEmpty())

        client.post(ApiPaths.ADMIN_USERS) { bearer(tokens); json(UserCreateRequest.serializer(), UserCreateRequest("guest", "guest-sub")) }
        val guest = guestTokens()
        val guestPull = client.get(ApiPaths.SYNC_PULL + "?since=0") { bearer(guest) }.body(PullResponse.serializer())
        assertEquals(1, guestPull.changes.books.size)
        assertTrue(guestPull.changes.playback.isEmpty())
        assertEquals(HttpStatusCode.Forbidden, client.get(ApiPaths.ADMIN_USERS) { bearer(guest) }.status)

        // Someone else's book in the shared library can't be replaced by an upload.
        val other = bookFile(id, "Hijacked")
        val guestUpload = client.post(ApiPaths.UPLOADS) { bearer(guest); json(UploadCreateRequest.serializer(), UploadCreateRequest("x.m4b", other.size.toLong(), UploadKind.BOOK)) }
            .body(UploadDto.serializer())
        client.put(ApiPaths.upload(guestUpload.id)) { bearer(guest); header(HttpHeaders.ContentRange, "bytes 0-${other.size - 1}/${other.size}"); setBody(other) }
        assertEquals(HttpStatusCode.Forbidden, client.post(ApiPaths.uploadComplete(guestUpload.id)) { bearer(guest) }.status)

        // A metadata edit is written into the file, which moves to its new place.
        val entry = client.get(ApiPaths.book(id)) { bearer(tokens) }.body(LibraryEntryDto.serializer())
        val patched = client.patch(ApiPaths.book(id)) {
            bearer(tokens)
            json(MetadataPatch.serializer(), MetadataPatch(MetadataDto("Renamed", author = "Writer", series = "Saga", seriesIndex = "2"), entry.book.stamp.revision))
        }
        assertEquals(HttpStatusCode.OK, patched.status)
        val file = File(dataDir, "library/Writer/Saga/02 - Renamed.m4b")
        assertTrue(file.isFile)
        assertTrue(!File(dataDir, "library/Author").exists())
        val parsed = AudioProbe.probe(ByteArraySource(file.readBytes()), file.name)
        assertEquals(id, parsed.bookId)
        assertEquals("Renamed", parsed.tags.title)
        assertNotNull(parsed.stream)
    }

    @Test
    fun `reset playback clears only the caller progress and appears in sync`() = server {
        val admin = setupAndLogin()
        val id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        File(dataDir, "library/Reset.m4b").writeBytes(bookFile(id, "Reset"))
        ctx.library.scan()
        client.post(ApiPaths.ADMIN_USERS) { bearer(admin); json(UserCreateRequest.serializer(), UserCreateRequest("guest", "guest-sub")) }
        val guest = guestTokens()
        val recent = System.currentTimeMillis()
        val original = PlaybackDto(id, 800, 1.5f, true, recent, StampDto(7, recent, "other-device"))
        ctx.library.repo.savePlayback(admin.user.id, original)
        ctx.library.repo.savePlayback(guest.user.id, original)
        val before = ctx.sync.pull(guest.user.id, 0, 500).cursor
        val url = "${ApiPaths.book(id)}/playback/reset"
        assertEquals(HttpStatusCode.Unauthorized, client.post(url).status)
        val response = client.post(url) { bearer(guest) }
        assertEquals(HttpStatusCode.OK, response.status)
        val reset = response.body(PlaybackDto.serializer())
        assertEquals(0L, reset.positionMs)
        assertEquals(false, reset.finished)
        assertEquals(null, reset.lastPlayedAt)
        assertEquals(1.5f, reset.speed)
        assertTrue(reset.stamp.revision > original.stamp.revision)
        assertEquals(guest.deviceId, reset.stamp.updatedBy)
        assertEquals(original, ctx.library.repo.playback(admin.user.id, id))
        val changes = client.get("${ApiPaths.SYNC_PULL}?since=$before") { bearer(guest) }.body(PullResponse.serializer())
        assertEquals(reset, changes.changes.playback.single())
        assertEquals(HttpStatusCode.NotFound, client.post("${ApiPaths.BOOKS}/missing/playback/reset") { bearer(guest) }.status)
    }

    @Test
    fun `books copied into the folder are found by a scan`() = server {
        val tokens = setupAndLogin()
        val dir = File(dataDir, "library/Someone/Series").apply { mkdirs() }
        File(dir, "Found.m4b").writeBytes(bookFile("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", "Found"))
        val result = ctx.library.scan()
        assertEquals(1, result.added)
        val books = client.get(ApiPaths.BOOKS) { bearer(tokens) }.bodyAsText()
        assertTrue(books.contains("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"))
        // Moved by hand: the same book at its new path.
        File(dir, "Found.m4b").renameTo(File(dataDir, "library/Moved.m4b"))
        assertEquals(1, ctx.library.scan().relinked)
        assertEquals("Moved.m4b", ctx.library.repo.book("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")!!.relativePath)
    }
}
