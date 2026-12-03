package net.pangolin.Pangolin.util

import kotlinx.serialization.Serializable
import java.net.URI

// MARK: - Resource Launcher

@Serializable
data class LauncherLabel(
    val labelId: Int,
    val name: String,
    val color: String = ""
)

@Serializable
data class LauncherSiteInfo(
    val siteId: Int,
    val name: String,
    val niceId: String = "",
    val type: String = "",
    val online: Boolean? = null
)

/**
 * A resource from the launcher API. [resourceType] is "site" for private resources and
 * "public" for public ones.
 */
@Serializable
data class LauncherResource(
    val launcherResourceKey: String,
    val resourceType: String,
    val resourceId: Int,
    val siteResourceId: Int? = null,
    val niceId: String,
    val name: String,
    val accessDisplay: String = "",
    val accessCopyValue: String = "",
    val accessUrl: String? = null,
    val enabled: Boolean = true,
    val mode: String = "",
    /** Private resources only, and missing from older servers. */
    val alias: String? = null,
    /** "push" means SSH takes no user prefix. Missing from older servers. */
    val pamMode: String? = null,
    val labels: List<LauncherLabel> = emptyList(),
    val sites: List<LauncherSiteInfo> = emptyList()
) {
    val id: String get() = launcherResourceKey

    val isPrivate: Boolean get() = resourceType == "site"

    /** Exit nodes route all traffic, so they have no address of their own. */
    val isExitNode: Boolean get() = mode == "gateway"

    /**
     * The command that opens an SSH session to this resource, as the web launcher shows it:
     * `pangolin ssh [user@]<alias or identifier>`. Null unless it's an SSH resource.
     */
    val sshCommand: String?
        get() {
            if (mode != "ssh") return null
            val target = alias?.trim()?.takeIf { it.isNotEmpty() } ?: niceId
            return "pangolin ssh " + if (pamMode == "push") target else "user@$target"
        }

    /** The address to show, or null when there's none. */
    val displayAddress: String?
        get() = when {
            isExitNode -> "Routes all traffic"
            accessDisplay.isEmpty() -> null
            else -> accessDisplay
        }

    /** A web link to open in the browser. Other kinds of address are only copied. */
    val browserUrl: String?
        get() {
            val url = accessUrl ?: return null
            val scheme = try {
                URI(url).scheme?.lowercase()
            } catch (e: Exception) {
                null
            }
            return if (scheme == "http" || scheme == "https") url else null
        }

    /** Sites as listed in the details: online first, then by name. */
    val sitesForDisplay: List<LauncherSiteInfo>
        get() = sites.sortedWith(
            compareBy<LauncherSiteInfo> { it.online != true }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        )

    val onlineSiteCount: Int get() = sites.count { it.online == true }

    /** "3 Sites · 2 Online", or "Sites" when there are none. */
    val sitesSummary: String
        get() {
            if (sites.isEmpty()) return "Sites"
            val noun = if (sites.size == 1) "1 Site" else "${sites.size} Sites"
            return "$noun · $onlineSiteCount Online"
        }

    /**
     * This resource as an exit node to select, or null if it isn't one. The org's exit node
     * list ([available]) is what the picker connects with; the launcher's copy of the resource
     * stands in only until that list has loaded.
     */
    fun exitNode(available: List<SiteResource>): SiteResource? {
        if (!isExitNode) return null
        val id = siteResourceId ?: return null
        return available.firstOrNull { it.siteResourceId == id }
            ?: SiteResource(
                siteResourceId = id,
                niceId = niceId,
                name = name,
                mode = mode,
                enabled = enabled,
                siteIds = sites.map { it.siteId }
            )
    }
}

@Serializable
data class LauncherPagination(
    val total: Int,
    val page: Int,
    val pageSize: Int
)

@Serializable
data class ListLauncherResourcesResponse(
    val resources: List<LauncherResource>,
    val pagination: LauncherPagination
)

/** Display names for private resource modes. */
object PrivateResourceMode {
    fun label(mode: String): String = when (mode) {
        "host" -> "Host"
        "cidr" -> "CIDR Range"
        "http" -> "HTTP"
        "ssh" -> "SSH"
        "inference" -> "AI Inference"
        "gateway" -> "Exit Node"
        else -> if (mode.isEmpty()) "—" else mode.replaceFirstChar { it.uppercase() }
    }
}
