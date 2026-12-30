package net.pangolin.Pangolin.util

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// MARK: - Configuration

@Serializable
data class Config(
    val dnsOverrideEnabled: Boolean? = null,
    val dnsTunnelEnabled: Boolean? = null,
    val primaryDNSServer: String? = null,
    val secondaryDNSServer: String? = null,
    val mtu: Int? = null,
    val persistentVpnNotification: Boolean = false,
    val exitNodeTakesPrecedence: Boolean? = null,
    // FQDN wildcard patterns the DNS proxy resolves; other names go to the system's DNS. Empty
    // matches everything. An entry can name its own DNS servers (see [MatchDomain]). Set on the
    // Connection screen, or by the server or the org's section of pangolin.json.
    val matchDomains: List<MatchDomain>? = null,
    // Package names of apps whose traffic bypasses the VPN (in-app exclusion list)
    val excludedApplications: Set<String> = emptySet()
)

/**
 * The `orgs` section of pangolin.json: the settings of [Config] that can be set per org, plus
 * [exitNodeResourceId]. An exit node only means something within one org, so it has no global
 * equivalent.
 */
@Serializable
data class OrgConfig(
    val dnsOverrideEnabled: Boolean? = null,
    val dnsTunnelEnabled: Boolean? = null,
    val primaryDNSServer: String? = null,
    val secondaryDNSServer: String? = null,
    val mtu: Int? = null,
    val exitNodeTakesPrecedence: Boolean? = null,
    val exitNodeResourceId: Int? = null,
    val matchDomains: List<MatchDomain>? = null
) {
    val isEmpty: Boolean
        get() = this == OrgConfig()

    /**
     * Whether the org has its own values for the settings the user switches between the ones for
     * all organizations and the org's own. Its exit node and match domains don't count. Match
     * domains are copied and removed with those settings, but a list of its own (for example one
     * written into pangolin.json by hand) doesn't give the org its own settings.
     */
    val hasOwnSettings: Boolean
        get() = dnsOverrideEnabled != null || dnsTunnelEnabled != null || primaryDNSServer != null ||
            secondaryDNSServer != null || mtu != null || exitNodeTakesPrecedence != null

    /** This org's section without its own settings or match domains, keeping its exit node. */
    fun withoutOwnSettings(): OrgConfig = OrgConfig(exitNodeResourceId = exitNodeResourceId)
}

/**
 * One entry of the match domains list. In JSON it is either a bare pattern ("*.corp.internal") or
 * an object that also names the DNS servers for the pattern and whether to reach them through the
 * tunnel. An entry without servers uses the upstream DNS servers and the tunnel DNS setting.
 * Matches olm's dns.MatchDomain.
 */
@Serializable(with = MatchDomainSerializer::class)
data class MatchDomain(
    val domain: String,
    val servers: List<String>? = null,
    val tunnel: Boolean? = null
) {
    /** Whether the entry is only a pattern, so it can be written as a bare string. */
    val isPlain: Boolean
        get() = servers.isNullOrEmpty() && tunnel == null
}

@Serializable
private data class MatchDomainObject(
    val domain: String,
    val servers: List<String>? = null,
    val tunnel: Boolean? = null
)

object MatchDomainSerializer : KSerializer<MatchDomain> {
    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    override fun deserialize(decoder: Decoder): MatchDomain {
        val input = decoder as? JsonDecoder
            ?: throw SerializationException("MatchDomain can only be read from JSON")
        return when (val element = input.decodeJsonElement()) {
            is JsonPrimitive -> {
                if (!element.isString) throw SerializationException("match domain must be a string or an object")
                MatchDomain(element.content)
            }
            is JsonObject -> {
                val o = input.json.decodeFromJsonElement(MatchDomainObject.serializer(), element)
                MatchDomain(o.domain, o.servers, o.tunnel)
            }
            else -> throw SerializationException("match domain must be a string or an object")
        }
    }

    override fun serialize(encoder: Encoder, value: MatchDomain) {
        val output = encoder as? JsonEncoder
            ?: throw SerializationException("MatchDomain can only be written as JSON")
        if (value.isPlain) {
            output.encodeJsonElement(JsonPrimitive(value.domain))
        } else {
            output.encodeSerializableValue(
                MatchDomainObject.serializer(),
                MatchDomainObject(value.domain, value.servers?.takeIf { it.isNotEmpty() }, value.tunnel)
            )
        }
    }
}

/** Global settings live in SharedPreferences, so pangolin.json only holds the org section. */
@Serializable
data class PangolinFile(
    val orgs: Map<String, OrgConfig> = emptyMap()
)

/** The server's GET /org/:orgId/my-client-settings response. A null field isn't managed by it. */
@Serializable
data class ClientSettings(
    val overrideDns: Boolean? = null,
    val mtu: Int? = null,
    val tunnelDns: Boolean? = null,
    val primaryDns: String? = null,
    val secondaryDns: String? = null,
    val exitNodeTakesPrecedence: Boolean? = null,
    val exitNodeSiteResourceId: Int? = null,
    val exitNodeLocked: Boolean? = null,
    // Plain patterns, sent for clients that only understand strings.
    val matchDomains: List<String>? = null,
    // The same list with each entry's DNS servers and tunnel choice. Newer servers send it.
    val matchDomainRoutes: List<MatchDomain>? = null,
    val preferLocalRoutes: Boolean? = null
) {
    /** The match domains the server manages, or null if it manages none. */
    val managedMatchDomains: List<MatchDomain>?
        get() = matchDomainRoutes?.takeIf { it.isNotEmpty() } ?: matchDomains?.map { MatchDomain(it) }

    /** The exit node the server forces, or null if it forces none. */
    val lockedExitNode: Int?
        get() = if (exitNodeLocked == true) exitNodeSiteResourceId else null

    /** The upstream DNS servers are managed together, since they form one list. */
    val managesUpstreamDns: Boolean
        get() = primaryDns != null || secondaryDns != null
}

@Serializable
data class MyClientSettingsResponse(
    val settings: ClientSettings? = null
)

/** Where a change to a setting that can differ per org is saved. */
enum class SettingsScope { GLOBAL, ORG }

/** The org the settings screen and tunnel resolve for, and what its server manages. */
data class ActiveOrg(
    val id: String,
    val name: String,
    val serverSettings: ClientSettings?
)

/**
 * Resolves the settings for an org. Precedence: what the server manages, then the org's section
 * of pangolin.json, then the global settings.
 */
fun effectiveConfig(global: Config, org: OrgConfig?, server: ClientSettings?): Config {
    val managesDns = server?.managesUpstreamDns == true
    return global.copy(
        dnsOverrideEnabled = server?.overrideDns ?: org?.dnsOverrideEnabled ?: global.dnsOverrideEnabled,
        dnsTunnelEnabled = server?.tunnelDns ?: org?.dnsTunnelEnabled ?: global.dnsTunnelEnabled,
        primaryDNSServer = if (managesDns) server?.primaryDns.orEmpty() else org?.primaryDNSServer ?: global.primaryDNSServer,
        secondaryDNSServer = if (managesDns) server?.secondaryDns.orEmpty() else org?.secondaryDNSServer ?: global.secondaryDNSServer,
        mtu = server?.mtu ?: org?.mtu ?: global.mtu,
        exitNodeTakesPrecedence = server?.exitNodeTakesPrecedence ?: org?.exitNodeTakesPrecedence ?: global.exitNodeTakesPrecedence,
        matchDomains = server?.managedMatchDomains ?: org?.matchDomains ?: global.matchDomains
    )
}

/**
 * Picks the exit node for an org: one the server locks always wins; next the user's own
 * selection, then the org's section of pangolin.json, and last the server's default.
 */
fun effectiveExitNode(server: ClientSettings?, saved: Int?, org: OrgConfig?): Int? {
    return server?.lockedExitNode ?: saved ?: org?.exitNodeResourceId ?: server?.exitNodeSiteResourceId
}

// MARK: - Account Types

@Serializable
data class Account(
    val userId: String,
    val hostname: String,
    val email: String,
    var orgId: String,
    var username: String? = null,
    var name: String? = null,
    // Per-org settings keyed by org ID. Org IDs are only unique within the account's server, so
    // the map lives on the account.
    val orgSettings: Map<String, OrgSettings>? = null
) {
    @Serializable
    data class OrgSettings(
        // The exit node (a gateway-mode site resource) selected for this org, re-applied on the
        // next connect. Only the resource ID is stored (not the niceId, which can be renamed);
        // its sites are looked up from the server on every connect so they can't go stale.
        val exitNodeResourceId: Int? = null,
        // The settings the org's server manages for this user, as last fetched from it. Refreshed
        // on every connect and when Settings opens; only kept here so they still apply if the
        // server can't be reached.
        val serverSettings: ClientSettings? = null
    ) {
        val isEmpty: Boolean
            get() = exitNodeResourceId == null && serverSettings == null
    }
}

@Serializable
data class AccountStore(
    var activeUserId: String = "",
    var accounts: Map<String, Account> = emptyMap()
)

// MARK: - API Response Types

@Serializable
data class APIResponse<T>(
    val data: T? = null,
    val success: Boolean? = null,
    val error: Boolean? = null,
    val message: String? = null,
    val status: Int? = null,
    val stack: String? = null
)

@Serializable
class EmptyResponse

// MARK: - Authentication

@Serializable
data class LoginRequest(
    val email: String,
    val password: String,
    val code: String? = null
)

@Serializable
data class LoginResponse(
    val codeRequested: Boolean? = null,
    val emailVerificationRequired: Boolean? = null,
    val useSecurityKey: Boolean? = null,
    val twoFactorSetupRequired: Boolean? = null
)

@Serializable
data class DeviceAuthStartRequest(
    val applicationName: String,
    val deviceName: String? = null
)

@Serializable
data class DeviceAuthStartResponse(
    val code: String,
    val expiresInSeconds: Long
)

@Serializable
data class DeviceAuthPollResponse(
    val verified: Boolean,
    val message: String? = null,
    val token: String? = null
)

// MARK: - Server Info

@Serializable
data class ServerInfo(
    val version: String,
    val supporterStatusValid: Boolean,
    val build: String, // "oss" | "enterprise" | "saas"
    val enterpriseLicenseValid: Boolean,
    val enterpriseLicenseType: String? = null
)

// MARK: - User

@Serializable
data class User(
    val userId: String,
    val email: String,
    val username: String? = null,
    val name: String? = null,
    val type: String? = null,
    val twoFactorEnabled: Boolean? = null,
    val emailVerified: Boolean? = null,
    val serverAdmin: Boolean? = null,
    val idpName: String? = null,
    val idpId: Int? = null
)

// MARK: - Organizations

@Serializable
data class Organization(
    val orgId: String,
    val name: String,
    val isOwner: Boolean? = null
)

@Serializable
data class Org(
    val orgId: String,
    val name: String
)

@Serializable
data class GetOrgResponse(
    val org: Org
)

@Serializable
data class ListUserOrgsResponse(
    val orgs: List<Organization>,
    val pagination: Pagination? = null
)

// MARK: - Organization Access Policy

@Serializable
data class MaxSessionLengthPolicy(
    val compliant: Boolean,
    val maxSessionLengthHours: Int,
    val sessionAgeHours: Double
)

@Serializable
data class PasswordAgePolicy(
    val compliant: Boolean,
    val maxPasswordAgeDays: Int,
    val passwordAgeDays: Double
)

@Serializable
data class OrgAccessPolicies(
    val requiredTwoFactor: Boolean? = null,
    val maxSessionLength: MaxSessionLengthPolicy? = null,
    val passwordAge: PasswordAgePolicy? = null
)

@Serializable
data class CheckOrgUserAccessResponse(
    val allowed: Boolean,
    val error: String? = null,
    val policies: OrgAccessPolicies? = null
)

// MARK: - Client

@Serializable
data class GetClientResponse(
    val siteIds: List<Int>,
    val clientId: Int,
    val orgId: String,
    val exitNodeId: Int? = null,
    val userId: String? = null,
    val name: String,
    val pubKey: String? = null,
    val olmId: String? = null,
    val subnet: String,
    val megabytesIn: Int? = null,
    val megabytesOut: Int? = null,
    val lastBandwidthUpdate: String? = null,
    val lastPing: Int? = null,
    val type: String,
    val online: Boolean,
    val lastHolePunch: Int? = null
)

@Serializable
data class Pagination(
    val total: Int? = null,
    val limit: Int? = null,
    val offset: Int? = null
)

// MARK: - OLM

@Serializable
data class Olm(
    val olmId: String,
    val userId: String,
    val name: String? = null,
    val secret: String? = null
)

@Serializable
data class CreateOlmRequest(
    val name: String
)

@Serializable
data class CreateOlmResponse(
    val olmId: String,
    val secret: String
)

@Serializable
data class RecoverOlmRequest(
    val platformFingerprint: String
)

@Serializable
data class RecoverOlmResponse(
    val olmId: String,
    val secret: String
)

// MARK: - Tunnel Status

@Serializable
enum class TunnelStatus {
    @SerialName("Disconnected") DISCONNECTED,
    @SerialName("Connecting...") CONNECTING,
    @SerialName("Registering...") REGISTERING,
    @SerialName("Connected") CONNECTED,
    @SerialName("Reconnecting...") RECONNECTING,
    @SerialName("Disconnecting...") DISCONNECTING,
    @SerialName("Invalid") INVALID,
    @SerialName("Error") ERROR;

    val displayText: String
        get() = when (this) {
            DISCONNECTED -> "Disconnected"
            CONNECTING -> "Connecting..."
            REGISTERING -> "Registering..."
            CONNECTED -> "Connected"
            RECONNECTING -> "Reconnecting..."
            DISCONNECTING -> "Disconnecting..."
            INVALID -> "Invalid"
            ERROR -> "Error"
        }
}

// MARK: - Socket API

// MARK: - OLM Error

@Serializable
data class OlmError(
    val code: String,
    val message: String,
    // The organization's device posture requirements this device doesn't meet, when that is
    // the reason.
    val checks: List<PostureCheck>? = null
)

@Serializable
data class PostureCheck(
    // "platform", "osVersion", or the name of a value in Postures.
    val id: String,
    val label: String,
    // "fail", or "unknown" when the check couldn't be read.
    val status: String,
    // What is wrong and how to fix it.
    val message: String
)

@Serializable
data class SocketStatusResponse(
    val status: String? = null,
    val connected: Boolean,
    val terminated: Boolean,
    val tunnelIP: String? = null,
    val version: String? = null,
    val agent: String? = null,
    val peers: Map<String, SocketPeer>? = null,
    val registered: Boolean? = null,
    val orgId: String? = null,
    val networkSettings: NetworkSettings? = null,
    val error: OlmError? = null,
    val exitNode: ExitNode? = null,
    // Whether all traffic is routed through a gateway (exit node), the gateway site resource it
    // was selected from, and the sites currently in use for it.
    val gatewayActive: Boolean? = null,
    val gatewaySiteResourceId: Int? = null,
    val gatewaySiteIds: List<Int>? = null
)

@Serializable
data class SocketPeer(
    val siteId: Int? = null,
    val name: String? = null,
    val connected: Boolean? = null,
    val rtt: Long? = null,  // nanoseconds
    val lastSeen: String? = null,
    val endpoint: String? = null,
    val isRelay: Boolean? = null,
    val isLocal: Boolean? = null
)

// ExitNode represents the connectivity status of the client's own exit node
// connection (used for site resources hosted on the exit node).
@Serializable
data class ExitNode(
    val connected: Boolean? = null,
    val rtt: Long? = null,  // nanoseconds
    val lastSeen: String? = null,
    val endpoint: String? = null
)

@Serializable
data class NetworkSettings(
    @SerialName("tunnel_remote_address") val tunnelRemoteAddress: String? = null,
    val mtu: Int? = null,
    @SerialName("dns_servers") val dnsServers: List<String>? = null,
    @SerialName("ipv4_addresses") val ipv4Addresses: List<String>? = null,
    @SerialName("ipv4_subnet_masks") val ipv4SubnetMasks: List<String>? = null,
    @SerialName("ipv4_included_routes") val ipv4IncludedRoutes: List<IPv4Route>? = null,
    @SerialName("ipv4_excluded_routes") val ipv4ExcludedRoutes: List<IPv4Route>? = null,
    @SerialName("ipv6_addresses") val ipv6Addresses: List<String>? = null,
    @SerialName("ipv6_network_prefixes") val ipv6NetworkPrefixes: List<String>? = null,
    @SerialName("ipv6_included_routes") val ipv6IncludedRoutes: List<IPv6Route>? = null,
    @SerialName("ipv6_excluded_routes") val ipv6ExcludedRoutes: List<IPv6Route>? = null
)

@Serializable
data class IPv4Route(
    @SerialName("destination_address") val destinationAddress: String,
    @SerialName("subnet_mask") val subnetMask: String? = null,
    @SerialName("gateway_address") val gatewayAddress: String? = null,
    @SerialName("is_default") val isDefault: Boolean? = null
)

@Serializable
data class IPv6Route(
    @SerialName("destination_address") val destinationAddress: String,
    @SerialName("network_prefix_length") val networkPrefixLength: Int? = null,
    @SerialName("gateway_address") val gatewayAddress: String? = null,
    @SerialName("is_default") val isDefault: Boolean? = null
)

@Serializable
data class SocketExitResponse(
    val status: String
)

@Serializable
data class SocketSwitchOrgRequest(
    @SerialName("org_id") val orgId: String
)

@Serializable
data class SocketSwitchOrgResponse(
    val status: String
)

@Serializable
data class SocketSelectGatewayRequest(
    val siteResourceId: Int,
    val siteIds: List<Int>
)

@Serializable
data class SocketGatewayResponse(
    val status: String
)

// MARK: - Gateway (Exit Node) Resources

/**
 * A site resource as returned by GET /org/:orgId/site-resources. Only the fields the exit node
 * picker needs are modeled. Gateway-mode resources are what the app calls exit nodes.
 */
@Serializable
data class SiteResource(
    val siteResourceId: Int,
    val niceId: String,
    val name: String,
    val mode: String,
    val enabled: Boolean,
    val siteIds: List<Int> = emptyList(),
    val siteNames: List<String>? = null
)

@Serializable
data class ListSiteResourcesResponse(
    val siteResources: List<SiteResource>
)

// MARK: - Display Name Helpers

/**
 * Returns a display name for a User with precedence: email > name > username > "User"
 */
fun userDisplayName(user: User): String {
    return when {
        user.email.isNotEmpty() -> user.email
        !user.name.isNullOrEmpty() -> user.name!!
        !user.username.isNullOrEmpty() -> user.username!!
        else -> "User"
    }
}

/**
 * Returns a display name for an Account with precedence: email > name > username > "Account"
 */
fun accountDisplayName(account: Account): String {
    return when {
        account.email.isNotEmpty() -> account.email
        !account.name.isNullOrEmpty() -> account.name!!
        !account.username.isNullOrEmpty() -> account.username!!
        else -> "Account"
    }
}

@Serializable
data class UpdateMetadataRequest(
    val postures: Postures
)

@Serializable
data class UpdateMetadataResponse(
    val status: String,
)

@Serializable
data class Fingerprint(
    val username: String,
    val hostname: String,
    val platform: String,
    val osVersion: String,
    val kernelVersion: String,
    val arch: String,
    val deviceModel: String,
    val serialNumber: String,
    val platformFingerprint: String
)

fun Fingerprint.toMap(): Map<String, Any> = mapOf(
    "username" to username,
    "hostname" to hostname,
    "platform" to platform,
    "osVersion" to osVersion,
    "kernelVersion" to kernelVersion,
    "arch" to arch,
    "deviceModel" to deviceModel,
    "serialNumber" to serialNumber,
    "platformFingerprint" to platformFingerprint
)

/** A null value is left out of the report: the check couldn't be read on this device. */
@Serializable
data class Postures(
    val autoUpdatesEnabled: Boolean? = null,
    val biometricsEnabled: Boolean? = null,
    val diskEncrypted: Boolean? = null,
    val tpmAvailable: Boolean? = null
)

fun Postures.toMap(): Map<String, Any> = buildMap {
    autoUpdatesEnabled?.let { put("autoUpdatesEnabled", it) }
    biometricsEnabled?.let { put("biometricsEnabled", it) }
    diskEncrypted?.let { put("diskEncrypted", it) }
    tpmAvailable?.let { put("tpmAvailable", it) }
}
