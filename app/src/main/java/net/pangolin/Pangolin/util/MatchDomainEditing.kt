package net.pangolin.Pangolin.util

/**
 * The tunnel setting to save for an entry edited in Settings.
 *
 * A match domain's tunnel setting is true to send its queries through the tunnel, null to
 * follow the DNS Over Tunnel setting, or false to send them over the local network. Settings
 * offers one checkbox, Send Over Tunnel: checked is true, unchecked is null. The box only applies
 * to the entry's own DNS servers, so it's off and can't be checked while the entry has none
 * ([hasServers]). False can only be set in the config file for now; such an entry shows unchecked
 * and keeps false ([stored]) unless the box is checked.
 */
fun matchDomainTunnel(sendOverTunnel: Boolean, hasServers: Boolean, stored: Boolean?): Boolean? = when {
    sendOverTunnel && hasServers -> true
    stored == false -> false
    else -> null
}

/** Splits DNS servers typed into the editor on commas and whitespace. */
fun matchDomainServers(servers: String): List<String> =
    servers.split(',', ' ', '\t', '\n').map { it.trim() }.filter { it.isNotEmpty() }

/** The name of the match domains setting, on the Connection screen and its own screen. */
const val MATCH_DOMAINS_TITLE = "Match and Route Names"

/** What the Match and Route Names row on the Connection screen says it does. */
const val MATCH_DOMAINS_SETTING_DESCRIPTION =
    "Optionally list the names Pangolin should look up, and add DNS servers to ask for each one. " +
        "If the list is empty, Pangolin looks up every name."

/** What the match domains editor says it does, above its notes on routing. */
const val MATCH_DOMAINS_DESCRIPTION =
    "List the names Pangolin should look up, and optionally the DNS servers to ask for each one. " +
        "If the list is empty, Pangolin looks up every name."

/** The title of the editor's notes on how lookups are routed. */
const val MATCH_DOMAINS_ROUTING_TITLE = "How lookups are routed"

/** How lookups are routed, one note per item, for the editor. */
val MATCH_DOMAINS_ROUTING_NOTES = listOf(
    "If no names are entered, all names are captured by Pangolin and routed to the upstream " +
        "servers (default configuration). If names are entered, a name that doesn't match any " +
        "name here skips Pangolin and goes to your device's own DNS servers.",
    "Names are checked top to bottom, and the first match is used.",
    "To give a name more than one DNS server, separate them with commas, like " +
        "10.0.0.53, 10.0.0.54. A name with no DNS servers uses the Primary and Secondary " +
        "Upstream DNS Servers.",
    "Send Over Tunnel sends lookups to that name's DNS servers through the tunnel, so it needs " +
        "at least one server. Left unchecked, the name follows the DNS Over Tunnel setting. " +
        "Servers reached through the tunnel must be IPv4 addresses that a Pangolin resource covers.",
    "* matches any characters, so *.corp.internal matches vpn.corp.internal but not " +
        "corp.internal itself.",
    "? matches exactly one character, so host-0?.corp.internal matches host-01.corp.internal " +
        "but not host-10.corp.internal.",
)

/** A short summary of a match domains list, for the Connection screen. */
fun matchDomainsSummary(entries: List<MatchDomain>): String = when (entries.size) {
    0 -> "All names"
    1 -> entries[0].domain
    else -> "${entries.size} names"
}

/** One entry's DNS servers and where its queries go, for its row in the editor. */
fun matchDomainDetail(entry: MatchDomain): String {
    val servers = entry.servers?.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "Upstream DNS servers"
    val route = when (entry.tunnel) {
        true -> "Over tunnel"
        false -> "Local network"
        null -> "Follows DNS Over Tunnel"
    }
    return "$servers · $route"
}

/** The outcome of checking a match domain typed into the editor. */
sealed interface MatchDomainInput {
    data class Valid(val entry: MatchDomain) : MatchDomainInput
    data class Invalid(val field: Field, val message: String) : MatchDomainInput

    enum class Field { DOMAIN, SERVERS }
}

/**
 * Checks a match domain typed into the editor. [servers] is a list of IP addresses, each with
 * an optional port, separated by commas or spaces; empty uses the upstream DNS servers.
 */
fun parseMatchDomainInput(domain: String, servers: String, tunnel: Boolean?): MatchDomainInput {
    val pattern = domain.trim()
    if (pattern.isEmpty()) {
        return MatchDomainInput.Invalid(MatchDomainInput.Field.DOMAIN, "Enter a domain, like *.corp.internal")
    }
    if (pattern.any { it == ',' || it.isWhitespace() }) {
        return MatchDomainInput.Invalid(
            MatchDomainInput.Field.DOMAIN,
            "Enter one domain, like *.corp.internal. Add another entry for each other domain."
        )
    }
    val list = matchDomainServers(servers)
    for (server in list) {
        val isIPv4 = DnsServerAddress.serverIsIPv4(server)
            ?: return MatchDomainInput.Invalid(
                MatchDomainInput.Field.SERVERS,
                "\"$server\" isn't an IP address (e.g., 10.0.0.53 or 10.0.0.53:5353)"
            )
        if (tunnel == true && !isIPv4) {
            return MatchDomainInput.Invalid(
                MatchDomainInput.Field.SERVERS,
                "DNS servers reached through the tunnel must be IPv4 addresses"
            )
        }
    }
    return MatchDomainInput.Valid(MatchDomain(pattern, list.ifEmpty { null }, tunnel))
}
