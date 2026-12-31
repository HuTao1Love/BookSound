package com.zyagodin.booksound.server

import com.zyagodin.booksound.server.auth.Authentik
import com.zyagodin.booksound.server.auth.SsoConfig

internal val testConfig = SsoConfig("https://id.test/application/o/books/", "https://books.test", "client", "secret", "subject-1", null)

internal fun testSso(clock: () -> Long = System::currentTimeMillis) = Authentik(testConfig, { request ->
    when (request.uri().path) {
        "/application/o/books/.well-known/openid-configuration" -> """
            {"issuer":"https://id.test/application/o/books/",
             "authorization_endpoint":"https://id.test/application/o/authorize/",
             "token_endpoint":"https://id.test/application/o/token/",
             "userinfo_endpoint":"https://id.test/application/o/userinfo/"}
        """
        "/application/o/token/" -> {
            check(request.method() == "POST")
            """{"access_token":"from-provider"}"""
        }
        "/application/o/userinfo/" -> {
            check(request.headers().firstValue("Authorization").get() == "Bearer from-provider")
            """{"sub":"subject-1","preferred_username":"someone-else"}"""
        }
        else -> error("Unexpected provider endpoint")
    }
}, clock)
