package net.pangolin.Pangolin.util

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientSettingsTest {
    private val global = Config(
        dnsOverrideEnabled = true,
        dnsTunnelEnabled = false,
        primaryDNSServer = "1.1.1.1",
        mtu = 1400
    )

    @Test
    fun orgOverridesGlobalAndServerOverridesOrg() {
        val org = OrgConfig(mtu = 1300, dnsOverrideEnabled = false)

        assertEquals(1400, effectiveConfig(global, null, null).mtu)
        assertEquals(1300, effectiveConfig(global, org, null).mtu)
        assertEquals(1200, effectiveConfig(global, org, ClientSettings(mtu = 1200)).mtu)
        assertEquals(false, effectiveConfig(global, org, null).dnsOverrideEnabled)
        assertEquals(true, effectiveConfig(global, null, ClientSettings(overrideDns = true)).dnsOverrideEnabled)
    }

    @Test
    fun orgCanClearAGlobalDnsServer() {
        assertEquals("", effectiveConfig(global, OrgConfig(primaryDNSServer = ""), null).primaryDNSServer)
    }

    @Test
    fun serverManagesDnsServersAsAPair() {
        val config = effectiveConfig(global, null, ClientSettings(secondaryDns = "9.9.9.9"))

        // Managing only the secondary also clears the user's primary, as on the other clients.
        assertEquals("", config.primaryDNSServer)
        assertEquals("9.9.9.9", config.secondaryDNSServer)
    }

    @Test
    fun orgSectionIsOverriddenByServerOnlyForManagedFields() {
        val org = OrgConfig(mtu = 1300, dnsTunnelEnabled = true)
        val config = effectiveConfig(global, org, ClientSettings(mtu = 1200))

        assertEquals(1200, config.mtu)
        assertEquals(true, config.dnsTunnelEnabled)
    }

    @Test
    fun matchDomainsFollowTheSamePrecedence() {
        val org = OrgConfig(matchDomains = listOf(MatchDomain("*.org.internal")))

        assertNull(effectiveConfig(global, null, null).matchDomains)
        assertEquals(listOf(MatchDomain("*.org.internal")), effectiveConfig(global, org, null).matchDomains)
        assertEquals(
            listOf(MatchDomain("*.corp.internal")),
            effectiveConfig(global, org, ClientSettings(matchDomains = listOf("*.corp.internal"))).matchDomains
        )
    }

    @Test
    fun serverRoutesWinOverPlainMatchDomains() {
        val routes = listOf(
            MatchDomain("*.corp.internal", servers = listOf("10.0.0.53"), tunnel = true),
            MatchDomain("*.lan")
        )
        val server = ClientSettings(matchDomains = listOf("*.corp.internal", "*.lan"), matchDomainRoutes = routes)
        assertEquals(routes, effectiveConfig(global, null, server).matchDomains)

        // An older server sends only the plain list.
        assertEquals(
            listOf(MatchDomain("*.lan")),
            ClientSettings(matchDomains = listOf("*.lan"), matchDomainRoutes = emptyList()).managedMatchDomains
        )
        assertNull(ClientSettings().managedMatchDomains)
    }

    @Test
    fun matchDomainsReadStringsAndObjects() {
        val json = Json { ignoreUnknownKeys = true }
        val parsed = json.decodeFromString<OrgConfig>(
            """{"matchDomains":["*.lan",{"domain":"*.corp.internal","servers":["10.0.0.53"],"tunnel":true},""" +
                """{"domain":"*.home.arpa","servers":["192.168.1.1:5353"],"tunnel":false},{"domain":"*.only"}]}"""
        )
        assertEquals(
            listOf(
                MatchDomain("*.lan"),
                MatchDomain("*.corp.internal", listOf("10.0.0.53"), true),
                MatchDomain("*.home.arpa", listOf("192.168.1.1:5353"), false),
                MatchDomain("*.only")
            ),
            parsed.matchDomains
        )

        // Plain entries are written back as bare strings, so older versions can still read them.
        assertEquals(
            """{"matchDomains":["*.lan",{"domain":"*.corp.internal","servers":["10.0.0.53"],"tunnel":true},""" +
                """{"domain":"*.home.arpa","servers":["192.168.1.1:5353"],"tunnel":false},"*.only"]}""",
            json.encodeToString(OrgConfig.serializer(), parsed)
        )
    }

    @Test
    fun decodesServerMatchDomainRoutes() {
        val json = Json { ignoreUnknownKeys = true }
        val parsed = json.decodeFromString<MyClientSettingsResponse>(
            """{"settings":{"matchDomains":["*.corp.internal"],""" +
                """"matchDomainRoutes":[{"domain":"*.corp.internal","servers":["10.0.0.53"]}]}}"""
        )
        assertEquals(
            listOf(MatchDomain("*.corp.internal", listOf("10.0.0.53"))),
            parsed.settings?.managedMatchDomains
        )
    }

    @Test
    fun decodesTheServerResponse() {
        val json = Json { ignoreUnknownKeys = true }
        val parsed = json.decodeFromString<MyClientSettingsResponse>(
            """{"settings":{"mtu":1300,"tunnelDns":true,"somethingNew":1}}"""
        )
        assertEquals(1300, parsed.settings?.mtu)
        assertEquals(true, parsed.settings?.tunnelDns)
        assertNull(json.decodeFromString<MyClientSettingsResponse>("""{"settings":null}""").settings)
    }

    @Test
    fun serverSettingsKeepAnOrgEntryAlive() {
        assertTrue(Account.OrgSettings().isEmpty)
        assertEquals(false, Account.OrgSettings(serverSettings = ClientSettings(mtu = 1280)).isEmpty)
    }

    @Test
    fun exitNodePrecedence() {
        val org = OrgConfig(exitNodeResourceId = 30)
        val default = ClientSettings(exitNodeSiteResourceId = 10)
        val locked = ClientSettings(exitNodeSiteResourceId = 10, exitNodeLocked = true)

        assertNull(effectiveExitNode(null, null, null))
        assertEquals(10, effectiveExitNode(default, null, null))
        assertEquals(30, effectiveExitNode(default, null, org))
        assertEquals(20, effectiveExitNode(default, 20, org))
        assertEquals(10, effectiveExitNode(locked, 20, org))
    }

    @Test
    fun exitNodeAndMatchDomainsAreNotTheOrgsOwnSettings() {
        val org = OrgConfig(exitNodeResourceId = 7, matchDomains = listOf(MatchDomain("*.internal")))
        assertEquals(false, org.hasOwnSettings)
        assertEquals(true, org.copy(mtu = 1300).hasOwnSettings)
        assertEquals(true, OrgConfig(primaryDNSServer = "").hasOwnSettings)
    }

    @Test
    fun resettingKeepsExitNodeButNotMatchDomains() {
        val org = OrgConfig(
            dnsOverrideEnabled = false,
            mtu = 1300,
            exitNodeResourceId = 7,
            matchDomains = listOf(MatchDomain("*.internal"))
        )
        val reset = org.withoutOwnSettings()
        assertEquals(false, reset.hasOwnSettings)
        assertEquals(7, reset.exitNodeResourceId)
        assertNull(reset.matchDomains)
        assertTrue(OrgConfig(mtu = 1300).withoutOwnSettings().isEmpty)
    }

    @Test
    fun anEmptyOrgListMatchesEverythingOverTheGlobalOne() {
        val withGlobal = global.copy(matchDomains = listOf(MatchDomain("*.corp.internal")))
        val org = OrgConfig(matchDomains = emptyList())
        assertEquals(emptyList<MatchDomain>(), effectiveConfig(withGlobal, org, null).matchDomains)

        // It survives pangolin.json, unlike a list that was never set.
        val json = Json { ignoreUnknownKeys = true }
        val text = json.encodeToString(PangolinFile.serializer(), PangolinFile(mapOf("a" to org)))
        assertEquals(emptyList<MatchDomain>(), json.decodeFromString<PangolinFile>(text).orgs["a"]?.matchDomains)
        assertNull(json.decodeFromString<PangolinFile>("""{"orgs":{"a":{"mtu":1300}}}""").orgs["a"]?.matchDomains)
    }
}
