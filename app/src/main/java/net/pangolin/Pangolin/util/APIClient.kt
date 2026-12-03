package net.pangolin.Pangolin.util

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

sealed class APIError : Exception() {
    object InvalidURL : APIError()
    object InvalidResponse : APIError()
    data class HttpError(val status: Int, val body: String?) : APIError()
    data class NetworkError(val originalError: Throwable) : APIError()
    data class DecodingError(val originalError: Throwable) : APIError()

    /**
     * Whether the session is no longer accepted, so the user has to log in again: a 401, or a
     * 403 whose message says the session expired or is invalid. Other 403s (no access to an
     * org, a policy not met) aren't fixed by logging in again.
     */
    val requiresReauthentication: Boolean
        get() {
            if (this !is HttpError) return false
            if (status == 401) return true
            if (status != 403 || body == null) return false
            return body.startsWith("Your session has expired") || body.startsWith("Your session is invalid")
        }

    override val message: String?
        get() = when (this) {
            is InvalidURL -> "Invalid URL"
            is InvalidResponse -> "Invalid response from server"
            is HttpError -> {
                if (!body.isNullOrEmpty()) body else {
                    when (status) {
                        401, 403 -> "Unauthorized"
                        404 -> "Not found"
                        429 -> "Rate limit exceeded"
                        500 -> "Internal server error"
                        else -> "HTTP error $status"
                    }
                }
            }
            is NetworkError -> originalError.localizedMessage
            is DecodingError -> "Failed to decode response: ${originalError.localizedMessage}"
        }
}

class APIClient(
    private var _baseURL: String,
    private var sessionToken: String? = null,
    versionName: String? = null
) {
    private val tag = "APIClient"
    private val sessionCookieName = "p_session_token"
    private val csrfTokenValue = "x-csrf-protection"
    private val agentName = "pangolin-android-${versionName ?: "1.0.0"}"

    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        // Race IPv6 and IPv4 (Happy Eyeballs, RFC 8305) so a broken AAAA record
        // doesn't stall every request for the full connect timeout.
        .fastFallback(true)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    val baseURL: String
        get() = _baseURL
    
    var onUnauthorized: (() -> Unit)? = null

    /** Servers that reject the launcher's `resourceType` filter (they predate it). */
    private val serversWithoutResourceTypeFilter = java.util.Collections.synchronizedSet(HashSet<String>())

    init {
        this._baseURL = normalizeBaseURL(_baseURL)
        Log.i(tag, "APIClient initialized with baseURL: ${this._baseURL}")
    }

    fun updateBaseURL(newBaseURL: String) {
        this._baseURL = normalizeBaseURL(newBaseURL)
    }

    fun updateSessionToken(token: String?) {
        this.sessionToken = token
    }

    private fun normalizeBaseURL(url: String): String {
        var normalized = url.trim()
        if (normalized.isEmpty()) {
            return "https://app.pangolin.net"
        }
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            normalized = "https://$normalized"
        }
        return normalized.removeSuffix("/")
    }

    private fun apiURL(path: String, hostnameOverride: String? = null): HttpUrl? {
        val fullPath = if (path.startsWith("/")) path else "/$path"
        val apiPath = "/api/v1$fullPath"
        val hostname = hostnameOverride ?: _baseURL
        val normalizedHostname = normalizeBaseURL(hostname)
        val fullURL = normalizedHostname + apiPath
        Log.d(tag, "Constructing API URL: $fullURL")
        return fullURL.toHttpUrlOrNull()
    }

    private data class APIRawResponse(
        val code: Int,
        val isSuccessful: Boolean,
        val bodyString: String,
        val cookies: List<String>
    )

    private suspend fun makeRequest(
        method: String,
        path: String,
        body: String? = null,
        hostnameOverride: String? = null
    ): APIRawResponse = withContext(Dispatchers.IO) {
        val url = apiURL(path, hostnameOverride) ?: throw APIError.InvalidURL

        val requestBuilder = Request.Builder()
            .url(url)
            .method(method, body?.toRequestBody("application/json".toMediaType()))
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
            .addHeader("User-Agent", agentName)
            .addHeader("X-CSRF-Token", csrfTokenValue)

        sessionToken?.let { token ->
            requestBuilder.addHeader("Cookie", "$sessionCookieName=$token")
        }

        try {
            Log.d(tag, "Making request to: $url")
            client.newCall(requestBuilder.build()).execute().use { response ->
                APIRawResponse(
                    code = response.code,
                    isSuccessful = response.isSuccessful,
                    bodyString = response.body?.string() ?: "",
                    cookies = response.headers("Set-Cookie")
                )
            }
        } catch (e: IOException) {
            Log.e(tag, "Network error: ${e.message}")
            throw APIError.NetworkError(e)
        }
    }

    private inline fun <reified T> parseResponse(response: APIRawResponse): T {
        val bodyString = response.bodyString

        if (!response.isSuccessful) {
            var errorMessage: String? = null
            try {
                val errorResponse = json.decodeFromString<APIResponse<EmptyResponse>>(bodyString)
                errorMessage = errorResponse.message
            } catch (e: Exception) {
                // Ignore decoding error for error response
            }
            
            if (response.code == 401 && sessionToken != null) {
                Log.w(tag, "Authenticated request returned 401 - invoking unauthorized callback")
                onUnauthorized?.invoke()
            }
            
            throw APIError.HttpError(response.code, errorMessage)
        }

        Log.d(tag, "Parsing response body: $bodyString")

        if (bodyString.isEmpty() || bodyString == "{}") {
            if (T::class == EmptyResponse::class) {
                return EmptyResponse() as T
            }
            throw APIError.InvalidResponse
        }

        return try {
            val apiResponse = json.decodeFromString<APIResponse<T>>(bodyString)

            if (apiResponse.success == false || apiResponse.error == true) {
                val message = apiResponse.message ?: "Request failed"
                val status = apiResponse.status ?: response.code
                throw APIError.HttpError(status, message)
            }

            apiResponse.data ?: run {
                if (T::class == EmptyResponse::class) {
                    EmptyResponse() as T
                } else {
                    throw APIError.InvalidResponse
                }
            }
        } catch (e: Exception) {
            if (e is APIError) throw e
            Log.e(tag, "Decoding error: ${e.message}")
            throw APIError.DecodingError(e)
        }
    }

    private fun extractCookie(response: APIRawResponse, name: String): String? {
        val cookies = response.cookies
        for (cookie in cookies) {
            val parts = cookie.split(";")
            for (part in parts) {
                val kv = part.trim().split("=")
                if (kv.size == 2 && kv[0] == name) {
                    return kv[1]
                }
            }
        }
        return null
    }

    // MARK: - Authentication

    suspend fun login(email: String, password: String, code: String?): Pair<LoginResponse, String> {
        val requestBody = json.encodeToString(LoginRequest(email, password, code))
        val response = makeRequest("POST", "/auth/login", requestBody)

        val loginResponse: LoginResponse = parseResponse(response)

        val token = extractCookie(response, sessionCookieName)
            ?: extractCookie(response, "p_session")
            ?: throw APIError.InvalidResponse

        return Pair(loginResponse, token)
    }

    suspend fun startDeviceAuth(applicationName: String, deviceName: String?, hostnameOverride: String? = null): DeviceAuthStartResponse {
        val requestBody = json.encodeToString(DeviceAuthStartRequest(applicationName, deviceName))
        val response = makeRequest("POST", "/auth/device-web-auth/start", requestBody, hostnameOverride)
        return parseResponse(response)
    }

    suspend fun pollDeviceAuth(code: String, hostnameOverride: String? = null): Pair<DeviceAuthPollResponse, String?> {
        val response = makeRequest("GET", "/auth/device-web-auth/poll/$code", hostnameOverride = hostnameOverride)
        val pollResponse: DeviceAuthPollResponse = parseResponse(response)

        val token = if (pollResponse.verified && pollResponse.token != null) {
            pollResponse.token
        } else {
            extractCookie(response, sessionCookieName) ?: extractCookie(response, "p_session")
        }

        return Pair(pollResponse, token)
    }

    suspend fun logout() {
        val response = makeRequest("POST", "/auth/logout", "")
        parseResponse<EmptyResponse>(response)
    }

    // MARK: - Server Info

    suspend fun getServerInfo(hostnameOverride: String? = null): ServerInfo {
        val response = makeRequest("GET", "/server-info", hostnameOverride = hostnameOverride)
        return parseResponse(response)
    }

    // MARK: - User

    suspend fun getUser(): User {
        val response = makeRequest("GET", "/user")
        return parseResponse(response)
    }

    suspend fun listUserOrgs(userId: String): ListUserOrgsResponse {
        val response = makeRequest("GET", "/user/$userId/orgs")
        return parseResponse(response)
    }

    /**
     * The settings the org manages for the current user, or null if it manages none. Servers
     * that predate client settings answer 404, which means the same thing.
     */
    suspend fun getMyClientSettings(orgId: String): ClientSettings? {
        val response = makeRequest("GET", "/org/$orgId/my-client-settings")
        if (response.code == 404) return null
        val result: MyClientSettingsResponse = parseResponse(response)
        return result.settings
    }

    /**
     * Every gateway-mode site resource (exit node) in the org that can be selected, fetching all
     * pages. Disabled resources and ones with no sites are dropped since they can't carry traffic.
     */
    suspend fun listGatewayResources(orgId: String): List<SiteResource> {
        val pageSize = 100
        val gateways = mutableListOf<SiteResource>()
        var page = 1
        while (true) {
            val response = makeRequest(
                "GET",
                "/org/$orgId/site-resources?mode=gateway&page=$page&pageSize=$pageSize"
            )
            val result: ListSiteResourcesResponse = parseResponse(response)

            // Servers that predate gateway mode ignore the unknown filter value and return
            // every resource, so filter again here.
            gateways.addAll(
                result.siteResources.filter {
                    it.mode == "gateway" && it.enabled && it.siteIds.isNotEmpty()
                }
            )

            if (result.siteResources.size < pageSize) break
            page++
        }
        return gateways
    }

    /**
     * One page of the private resources the current user can reach in the org, as the launcher
     * lists them: searched and paginated on the server, sorted by name.
     *
     * Servers that predate the `resourceType` filter reject it as an unknown parameter (400).
     * Those get the unfiltered list, with public resources dropped here, so a page may hold
     * fewer than [pageSize] items while `pagination` still counts every resource.
     */
    suspend fun listLauncherPrivateResources(
        orgId: String,
        query: String,
        page: Int,
        pageSize: Int
    ): ListLauncherResourcesResponse {
        val params = linkedMapOf(
            "groupBy" to "none",
            "groupKey" to "__all__",
            "sort_by" to "name",
            "order" to "asc",
            "page" to page.toString(),
            "pageSize" to pageSize.toString()
        )
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) params["query"] = trimmed

        val path = "/org/${encode(orgId)}/launcher/resources"
        val server = _baseURL
        val result: ListLauncherResourcesResponse = if (server in serversWithoutResourceTypeFilter) {
            parseResponse(makeRequest("GET", withQuery(path, params)))
        } else {
            try {
                parseResponse(makeRequest("GET", withQuery(path, params + ("resourceType" to "site"))))
            } catch (e: APIError.HttpError) {
                if (e.status != 400) throw e
                val unfiltered: ListLauncherResourcesResponse = parseResponse(makeRequest("GET", withQuery(path, params)))
                serversWithoutResourceTypeFilter.add(server)
                unfiltered
            }
        }
        return result.copy(resources = result.resources.filter { it.isPrivate })
    }

    /**
     * Drops the server's cached launcher results for this user, so the next list request
     * reflects changes made in the last minute. Same as the web launcher's refresh.
     */
    suspend fun invalidateLauncherCache(orgId: String) {
        val response = makeRequest("POST", "/org/${encode(orgId)}/launcher/invalidate-cache", "")
        parseResponse<EmptyResponse>(response)
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun withQuery(path: String, params: Map<String, String>): String =
        path + "?" + params.entries.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }

    suspend fun createOlm(userId: String, name: String): CreateOlmResponse {
        val requestBody = json.encodeToString(CreateOlmRequest(name))
        val response = makeRequest("PUT", "/user/$userId/olm", requestBody)
        return parseResponse(response)
    }

    suspend fun getUserOlm(userId: String, olmId: String): Olm {
        val response = makeRequest("GET", "/user/$userId/olm/$olmId")
        return parseResponse(response)
    }

    suspend fun recoverOlmWithFingerprint(userId: String, platformFingerprint: String): RecoverOlmResponse {
        val requestBody = json.encodeToString(RecoverOlmRequest(platformFingerprint))
        val response = makeRequest("POST", "/user/$userId/olm/recover", requestBody)
        return parseResponse(response)
    }

    // MARK: - Organization

    suspend fun getOrg(orgId: String): GetOrgResponse {
        val response = makeRequest("GET", "/org/$orgId")
        return parseResponse(response)
    }

    suspend fun checkOrgUserAccess(orgId: String, userId: String): CheckOrgUserAccessResponse {
        val response = makeRequest("GET", "/org/$orgId/user/$userId/check")
        return parseResponse(response)
    }

    // MARK: - Client

    suspend fun getClient(clientId: Int): GetClientResponse {
        val response = makeRequest("GET", "/client/$clientId")
        return parseResponse(response)
    }

    // MARK: - Connection Test

    suspend fun testConnection(): Boolean = withContext(Dispatchers.IO) {
        val url = _baseURL.toHttpUrlOrNull() ?: return@withContext false
        val request = Request.Builder()
            .url(url)
            .method("HEAD", null)
            .header("User-Agent", agentName)
            .build()

        try {
            client.newCall(request).execute().use { response ->
                response.isSuccessful || response.code == 404
            }
        } catch (e: Exception) {
            false
        }
    }

    // MARK: - Health Check

    suspend fun checkHealth(hostnameOverride: String? = null): Boolean = withContext(Dispatchers.IO) {
        val hostname = hostnameOverride ?: _baseURL
        val normalizedHostname = normalizeBaseURL(hostname)
        val healthUrl = "$normalizedHostname/api/v1/"

        Log.d(tag, "Checking server health: $healthUrl")

        val url = healthUrl.toHttpUrlOrNull() ?: return@withContext false

        val request = Request.Builder()
            .url(url)
            .method("GET", null)
            .addHeader("Accept", "application/json")
            .addHeader("User-Agent", agentName)
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val isHealthy = response.code in 200..299 || response.code == 401 || response.code == 403
                Log.d(tag, "Health check result: ${response.code}, healthy: $isHealthy")
                isHealthy
            }
        } catch (e: Exception) {
            Log.e(tag, "Health check failed: ${e.message}")
            false
        }
    }

    suspend fun healthCheck(hostnameOverride: String? = null): HealthCheckResult = withContext(Dispatchers.IO) {
        val hostname = hostnameOverride ?: _baseURL
        val normalizedHostname = normalizeBaseURL(hostname)
        val healthUrl = "$normalizedHostname/api/v1/"

        Log.d(tag, "Performing health check to: $healthUrl")

        val url = healthUrl.toHttpUrlOrNull()
            ?: return@withContext HealthCheckResult(
                success = false,
                message = "Invalid URL: $healthUrl",
                url = healthUrl
            )

        val request = Request.Builder()
            .url(url)
            .method("GET", null)
            .addHeader("Accept", "application/json")
            .addHeader("User-Agent", agentName)
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val bodyString = response.body?.string() ?: ""

                if (response.isSuccessful) {
                    Log.i(tag, "Health check successful: $bodyString")
                    HealthCheckResult(
                        success = true,
                        message = bodyString,
                        url = healthUrl,
                        statusCode = response.code
                    )
                } else {
                    Log.w(tag, "Health check failed with status ${response.code}: $bodyString")
                    HealthCheckResult(
                        success = false,
                        message = "HTTP ${response.code}: $bodyString",
                        url = healthUrl,
                        statusCode = response.code
                    )
                }
            }
        } catch (e: UnknownHostException) {
            Log.e(tag, "Health check DNS error: ${e.message}")
            HealthCheckResult(
                success = false,
                message = "DNS resolution failed: ${e.message}",
                url = healthUrl,
                error = e
            )
        } catch (e: IOException) {
            Log.e(tag, "Health check network error: ${e.message}")
            HealthCheckResult(
                success = false,
                message = "Network error: ${e.message}",
                url = healthUrl,
                error = e
            )
        } catch (e: Exception) {
            Log.e(tag, "Health check unexpected error: ${e.message}")
            HealthCheckResult(
                success = false,
                message = "Unexpected error: ${e.message}",
                url = healthUrl,
                error = e
            )
        }
    }
}

data class HealthCheckResult(
    val success: Boolean,
    val message: String,
    val url: String,
    val statusCode: Int? = null,
    val error: Throwable? = null
)
