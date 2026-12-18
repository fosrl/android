package net.pangolin.Pangolin.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchDomainEditingTest {
    @Test
    fun serversWithAndWithoutPorts() {
        assertEquals(true, DnsServerAddress.serverIsIPv4("10.0.0.53"))
        assertEquals(true, DnsServerAddress.serverIsIPv4(" 10.0.0.53:5353 "))
        assertEquals(false, DnsServerAddress.serverIsIPv4("fd00::1"))
        assertEquals(false, DnsServerAddress.serverIsIPv4("[fd00::1]:53"))
        assertEquals(false, DnsServerAddress.serverIsIPv4("[fd00::1]"))
        assertNull(DnsServerAddress.serverIsIPv4("dns.example.com"))
        assertNull(DnsServerAddress.serverIsIPv4("10.0.0.53:0"))
        assertNull(DnsServerAddress.serverIsIPv4("10.0.0.53:99999"))
        assertNull(DnsServerAddress.serverIsIPv4("fd00::1:53x"))
        assertNull(DnsServerAddress.serverIsIPv4("[fd00::1]53"))
    }

    @Test
    fun validInput() {
        assertEquals(
            MatchDomainInput.Valid(MatchDomain("*.corp.internal", listOf("10.0.0.53", "10.0.0.54:5353"), true)),
            parseMatchDomainInput(" *.corp.internal ", "10.0.0.53, 10.0.0.54:5353", true)
        )
        // Without servers or a tunnel setting the entry stays plain, so it's saved as a bare string.
        val plain = parseMatchDomainInput("*.lan", "  ", null)
        assertEquals(MatchDomainInput.Valid(MatchDomain("*.lan")), plain)
        assertTrue((plain as MatchDomainInput.Valid).entry.isPlain)
        assertEquals(
            MatchDomainInput.Valid(MatchDomain("*.lan", listOf("fd00::1"), false)),
            parseMatchDomainInput("*.lan", "fd00::1", false)
        )
    }

    @Test
    fun sendOverTunnelCheckbox() {
        assertEquals(true, matchDomainTunnel(sendOverTunnel = true, hasServers = true, stored = null))
        assertEquals(true, matchDomainTunnel(sendOverTunnel = true, hasServers = true, stored = false))
        assertNull(matchDomainTunnel(sendOverTunnel = false, hasServers = true, stored = null))
        assertNull(matchDomainTunnel(sendOverTunnel = false, hasServers = true, stored = true))
        // The box only applies to the entry's own servers.
        assertNull(matchDomainTunnel(sendOverTunnel = true, hasServers = false, stored = null))
        // Local network can't be chosen in Settings yet, but editing such an entry keeps it.
        assertEquals(false, matchDomainTunnel(sendOverTunnel = false, hasServers = true, stored = false))
    }

    @Test
    fun invalidInput() {
        fun field(domain: String, servers: String, tunnel: Boolean? = null) =
            (parseMatchDomainInput(domain, servers, tunnel) as MatchDomainInput.Invalid).field

        assertEquals(MatchDomainInput.Field.DOMAIN, field("", "10.0.0.53"))
        assertEquals(MatchDomainInput.Field.DOMAIN, field("*.a, *.b", ""))
        assertEquals(MatchDomainInput.Field.SERVERS, field("*.a", "dns.example.com"))
        assertEquals(MatchDomainInput.Field.SERVERS, field("*.a", "fd00::1", true))
    }

    @Test
    fun summaries() {
        assertEquals("All names", matchDomainsSummary(emptyList()))
        assertEquals("*.lan", matchDomainsSummary(listOf(MatchDomain("*.lan"))))
        assertEquals("2 names", matchDomainsSummary(listOf(MatchDomain("*.lan"), MatchDomain("*.corp"))))
        assertEquals("Upstream DNS servers · Follows DNS Over Tunnel", matchDomainDetail(MatchDomain("*.lan")))
        assertEquals(
            "10.0.0.53 · Over tunnel",
            matchDomainDetail(MatchDomain("*.corp", listOf("10.0.0.53"), true))
        )
    }
}
