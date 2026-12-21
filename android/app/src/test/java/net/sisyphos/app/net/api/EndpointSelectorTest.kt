package net.sisyphos.app.net.api

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointSelectorTest {
    private fun selector(winners: MutableList<EndpointKind> = mutableListOf()) =
        EndpointSelector(onWinner = { winners += it }).also {
            it.configure("example.net:25565", "192.168.1.5:25565", null)
        }

    @Test
    fun publicFirstWhenNothingIsRemembered() {
        val c = selector().candidates()
        assertEquals(listOf(EndpointKind.PUBLIC, EndpointKind.LAN), c.map { it.kind })
        assertEquals("https://example.net:25565/", c[0].url.toString())
        assertEquals("https://192.168.1.5:25565/", c[1].url.toString())
    }

    @Test
    fun lastWinnerGoesFirstAndBecomesTheRestBase() {
        val winners = mutableListOf<EndpointKind>()
        val s = selector(winners)
        s.markSuccess(EndpointKind.LAN)
        assertEquals(listOf(EndpointKind.LAN, EndpointKind.PUBLIC), s.candidates().map { it.kind })
        assertEquals("192.168.1.5", s.current().host)
        s.markSuccess(EndpointKind.LAN) // unchanged: not persisted again
        assertEquals(listOf(EndpointKind.LAN), winners)
    }

    @Test
    fun rememberedWinnerSurvivesConfigure() {
        val s = EndpointSelector()
        s.configure("a.example:1", "10.0.0.2:2", EndpointKind.LAN)
        assertEquals("10.0.0.2", s.current().host)
    }

    @Test
    fun sameAddressIsOneCandidate() {
        val s = EndpointSelector()
        s.configure("10.0.0.2:2", "10.0.0.2:2", null)
        assertEquals(1, s.candidates().size)
    }

    @Test
    fun ipv6LiteralsKeepTheirBrackets() {
        val s = EndpointSelector()
        s.configure("[fd00::1]:25565", "10.0.0.2:2", null)
        assertEquals("https://[fd00::1]:25565/", s.current().toString())
    }

    @Test
    fun notConfiguredHasNoCandidates() {
        val s = EndpointSelector()
        assertTrue(s.candidates().isEmpty())
        assertFalse(s.isConfigured)
    }

    @Test
    fun unreachableMeansTryTheOther() {
        assertTrue(EndpointSelector.shouldTryNext(ConnectException("refused")))
        assertTrue(EndpointSelector.shouldTryNext(SocketTimeoutException("timeout")))
        assertTrue(EndpointSelector.shouldTryNext(UnknownHostException("x")))
        assertTrue(EndpointSelector.shouldTryNext(IOException("reset")))
    }

    @Test
    fun tlsAndCertificateErrorsAreSurfaced() {
        assertFalse(EndpointSelector.shouldTryNext(SSLHandshakeException("bad cert")))
        assertFalse(EndpointSelector.shouldTryNext(IOException("wrapped", CertificateException("untrusted"))))
        assertFalse(EndpointSelector.shouldTryNext(IllegalStateException("bug")))
    }
}
