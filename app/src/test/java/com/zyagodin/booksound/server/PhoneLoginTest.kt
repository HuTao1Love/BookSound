package com.zyagodin.booksound.server

import com.zyagodin.booksound.api.ApiPaths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PhoneLoginTest {
    @Test fun exchangingBlocksRepeatedStartsAndResetsAfterFailure() = runBlocking {
        val gate = PhoneLoginGate()
        val response = CompletableDeferred<Unit>()
        val exchange = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.runIfIdle { response.await() }
        }
        assertTrue(gate.exchanging.value)
        assertNull(gate.runIfIdle<String> { error("Repeated login started") })
        response.complete(Unit)
        exchange.join()
        assertFalse(gate.exchanging.value)
        assertTrue(runCatching { gate.runIfIdle<Unit> { error("Network failure") } }.isFailure)
        assertFalse(gate.exchanging.value)
        assertEquals("retry", gate.runIfIdle { "retry" })
    }

    @Test fun startUsesHttpsAndKeepsTheVerifierLocal() {
        val flow = PhoneLogin.start("books.test:8443/", 10)
        assertEquals("https://books.test:8443", flow.origin)
        assertFalse(flow.browserUrl.contains(flow.verifier))
        assertNotEquals(flow.state, PhoneLogin.start("books.test", 10).state)
        for (invalid in listOf("http://books.test", "https://a@b", "host/path", "host?server=x", "host#x", "")) {
            assertTrue(runCatching { PhoneLogin.start(invalid, 0) }.isFailure)
        }
    }

    @Test fun onlyExactUnexpiredCallbackMatches() {
        val flow = PhoneLogin("https://books.test", "a".repeat(43), "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk", 10)
        assertTrue(flow.browserUrl.endsWith("code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"))
        val code = "c".repeat(43)
        val uri = "${ApiPaths.PHONE_CALLBACK}?state=${flow.state}&code=$code"
        assertEquals(code, flow.code(uri, 11))
        assertEquals(code, flow.code(uri, 360_010))
        assertNull(flow.code(uri, 360_011))
        assertNull(flow.code(uri, 9))
        assertFalse(flow.matches(uri.replace(flow.state, "b".repeat(43))))
        assertTrue(flow.matches("${ApiPaths.PHONE_CALLBACK}?state=${flow.state}&error=denied"))
        assertNull(flow.code(uri.replace(flow.state, "other"), 11))
        assertNull(flow.code(uri.replace("oauth2redirect", "other"), 11))
        assertNull(flow.code("$uri&code=$code", 11))
    }
}
