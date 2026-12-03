package net.pangolin.Pangolin.util

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherResourceTest {

    private fun resource(
        mode: String = "host",
        alias: String? = null,
        pamMode: String? = null,
        accessDisplay: String = "10.0.0.5",
        accessUrl: String? = null,
        siteResourceId: Int? = 7,
        sites: List<LauncherSiteInfo> = emptyList()
    ) = LauncherResource(
        launcherResourceKey = "site:1",
        resourceType = "site",
        resourceId = 1,
        siteResourceId = siteResourceId,
        niceId = "db",
        name = "Database",
        accessDisplay = accessDisplay,
        accessCopyValue = accessDisplay,
        accessUrl = accessUrl,
        mode = mode,
        alias = alias,
        pamMode = pamMode,
        sites = sites
    )

    @Test
    fun sshCommandPrefersAliasAndHonorsPushMode() {
        assertNull(resource(mode = "host").sshCommand)
        assertEquals("pangolin ssh user@db", resource(mode = "ssh").sshCommand)
        assertEquals("pangolin ssh user@db.internal", resource(mode = "ssh", alias = " db.internal ").sshCommand)
        assertEquals("pangolin ssh user@db", resource(mode = "ssh", alias = "  ").sshCommand)
        assertEquals("pangolin ssh db", resource(mode = "ssh", pamMode = "push").sshCommand)
    }

    @Test
    fun addressAndBrowserLink() {
        assertEquals("Routes all traffic", resource(mode = "gateway").displayAddress)
        assertNull(resource(accessDisplay = "").displayAddress)
        assertEquals("https://web.internal", resource(accessUrl = "https://web.internal").browserUrl)
        assertNull(resource(accessUrl = "rdp://host").browserUrl)
        assertNull(resource(accessUrl = null).browserUrl)
    }

    @Test
    fun sitesOnlineFirstThenByName() {
        val r = resource(sites = listOf(
            LauncherSiteInfo(1, "b-off", online = false),
            LauncherSiteInfo(2, "Z-on", online = true),
            LauncherSiteInfo(3, "a-unknown"),
            LauncherSiteInfo(4, "c-on", online = true)
        ))
        assertEquals(listOf("c-on", "Z-on", "a-unknown", "b-off"), r.sitesForDisplay.map { it.name })
        assertEquals("4 Sites · 2 Online", r.sitesSummary)
        assertEquals("Sites", resource().sitesSummary)
        assertEquals("1 Site · 0 Online", resource(sites = listOf(LauncherSiteInfo(1, "a"))).sitesSummary)
    }

    @Test
    fun exitNodePrefersTheOrgsListAndFallsBackToTheLauncherCopy() {
        val gateway = resource(mode = "gateway", siteResourceId = 7, sites = listOf(LauncherSiteInfo(3, "s")))
        val listed = SiteResource(7, "db", "Listed", "gateway", true, listOf(9))
        assertEquals(listed, gateway.exitNode(listOf(listed)))
        assertEquals(listOf(3), gateway.exitNode(emptyList())?.siteIds)
        assertNull(resource(mode = "host").exitNode(listOf(listed)))
        assertNull(resource(mode = "gateway", siteResourceId = null).exitNode(listOf(listed)))
    }

    @Test
    fun decodesOlderServersWithoutOptionalFields() {
        val json = Json { ignoreUnknownKeys = true }
        val r = json.decodeFromString<LauncherResource>(
            """{"launcherResourceKey":"site:2","resourceType":"site","resourceId":2,"niceId":"x","name":"X",
               "accessDisplay":"x","accessCopyValue":"x","enabled":true,"mode":"ssh","labels":[],"sites":[]}"""
        )
        assertNull(r.alias)
        assertNull(r.siteResourceId)
        assertTrue(r.isPrivate)
    }

    @Test
    fun reauthenticationOnlyForSessionErrors() {
        assertTrue(APIError.HttpError(401, null).requiresReauthentication)
        assertTrue(APIError.HttpError(403, "Your session has expired. Log in again.").requiresReauthentication)
        assertTrue(APIError.HttpError(403, "Your session is invalid.").requiresReauthentication)
        assertFalse(APIError.HttpError(403, "User does not have access to this organization").requiresReauthentication)
        assertFalse(APIError.HttpError(403, null).requiresReauthentication)
        assertFalse(APIError.InvalidResponse.requiresReauthentication)
    }
}
