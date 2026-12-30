package net.pangolin.Pangolin.util

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.pangolin.Pangolin.PacketTunnel.BackendException
import net.pangolin.Pangolin.PacketTunnel.GoBackend
import net.pangolin.Pangolin.PacketTunnel.InitConfig
import net.pangolin.Pangolin.PacketTunnel.MatchDomain as TunnelMatchDomain
import net.pangolin.Pangolin.PacketTunnel.Tunnel
import net.pangolin.Pangolin.PacketTunnel.TunnelConfig
import net.pangolin.Pangolin.tile.PangolinTileService
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages VPN tunnel state, connection, and lifecycle across the app.
 * This is a singleton that persists tunnel state across activity changes.
 */
class TunnelManager private constructor(
    private val context: Context,
    private val authManager: AuthManager,
    private val accountManager: AccountManager,
    private val secretManager: SecretManager,
    private val configManager: ConfigManager,
    private val socketManager: SocketManager,
    private val fingerprintManager: FingerprintManager,
) {
    private val tag = "TunnelManager"

    // Coroutine scope for tunnel operations
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val operationMutex = Mutex()

    // Go backend instance
    private var goBackend: GoBackend? = null

    // Tunnel instance - must be reused for disconnect to work
    private var tunnel: Tunnel? = null

    // Socket polling
    private var statusPollingManager: StatusPollingManager? = null
    private var pollingJob: Job? = null

    // Tunnel state
    private val _tunnelState = MutableStateFlow(TunnelState())
    val tunnelState: StateFlow<TunnelState> = _tunnelState.asStateFlow()
    private val readinessEpoch = ReadinessEpoch()

    // Connection status from socket
    private val _connectionStatus = MutableStateFlow<SocketStatusResponse?>(null)
    val connectionStatus: StateFlow<SocketStatusResponse?> = _connectionStatus.asStateFlow()

    // Exit nodes (gateway-mode site resources). The fetched list belongs to a single org, so it
    // is tagged with that org and only shown while it is still the current one.
    private data class ExitNodeList(val orgId: String?, val nodes: List<SiteResource>)

    private val _exitNodeList = MutableStateFlow(ExitNodeList(null, emptyList()))

    // The exit node saved for the active account's current org (resource ID), applied on the
    // next connect. Derived from the account store so it follows account/org switches and logins.
    private val savedExitNode = combine(accountManager.store, authManager.currentOrg) { store, org ->
        val account = store.accounts[store.activeUserId]
        val orgId = org?.orgId ?: account?.orgId
        if (account != null && orgId != null) {
            val settings = account.orgSettings?.get(orgId)
            effectiveExitNode(settings?.serverSettings, settings?.exitNodeResourceId, configManager.orgConfig(orgId))
        } else {
            null
        }
    }

    /**
     * The exit nodes available in the current org (empty when there are none) and the selected
     * one's site resource ID, or null for none. While connected the selection is what olm
     * reports (so it follows the server disabling a gateway); otherwise it is the saved choice.
     */
    val exitNodeState: StateFlow<ExitNodeUiState> = combine(
        _exitNodeList,
        savedExitNode,
        authManager.currentOrg,
        _connectionStatus,
        _tunnelState
    ) { list, saved, org, status, state ->
        val orgId = org?.orgId
        val nodes = if (orgId != null && list.orgId == orgId) list.nodes else emptyList()
        val live = state.isServiceRunning && state.isSocketConnected && state.isRegistered
        val activeId = if (live) {
            if (status?.gatewayActive == true) status.gatewaySiteResourceId else null
        } else {
            saved?.let { savedResourceId -> nodes.firstOrNull { it.siteResourceId == savedResourceId }?.siteResourceId }
        }
        val locked = orgId != null && isExitNodeLocked(orgId)
        ExitNodeUiState(nodes, activeId, locked)
    }.stateIn(scope, SharingStarted.Eagerly, ExitNodeUiState(emptyList(), null))

    // OLM error flow - exposes errors from status polling that need user attention
    val olmErrorFlow: SharedFlow<OlmError>?
        get() = statusPollingManager?.olmErrorFlow

    private val _failedPostureChecks = MutableStateFlow<List<PostureCheck>>(emptyList())

    /**
     * The organization's device posture requirements this device failed, until it connects or the
     * user has seen them. Kept rather than emitted once, so that a device disconnected while the
     * app was closed shows them when it is next opened.
     */
    val failedPostureChecks: StateFlow<List<PostureCheck>> = _failedPostureChecks.asStateFlow()

    fun clearFailedPostureChecks() {
        _failedPostureChecks.value = emptyList()
    }

    init {
        goBackend = GoBackend(context)
        statusPollingManager = StatusPollingManager(context, socketManager)

        // The Connection screen shows, and saves changes for, the active org. It changes with the
        // account (switching, signing in or out) and the org, with or without a tunnel, so fetch
        // its server settings and publish it whenever the current org does.
        scope.launch {
            authManager.currentOrg.map { it?.orgId }.distinctUntilChanged().collect {
                try {
                    refreshClientSettings()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(tag, "Could not refresh client settings after the org changed: ${e.message}")
                }
            }
        }

        // Observe status updates
        // Note: Power state monitoring is now handled in the VpnService (GoBackend.java)
        // to ensure it continues even if the app is killed
        scope.launch {
            statusPollingManager?.statusFlow?.collect { status ->
                if (status != null) {
                    _connectionStatus.value = status
                    updateConnectionStatusFromSocket(status)
                    
                    if (status.error != null || status.registered == true) {
                        _failedPostureChecks.value = status.error?.checks.orEmpty()
                    }

                    // Check for session-expired error codes
                    status.error?.let { olmError ->
                        if (isSessionExpiredError(olmError.code)) {
                            Log.w(tag, "Session expired error detected: ${olmError.code} - ${olmError.message}")
                            authManager.markSessionExpired()
                        }
                    }
                    
                    // Stop tunnel if an error is detected from the API or if terminated
                    // Only disconnect if the service is currently running to avoid duplicate calls
                    val currentState = _tunnelState.value
                    if ((status.error != null || status.terminated) && currentState.isServiceRunning) {
                        val reason = when {
                            status.error != null -> "API error: ${status.error.message}"
                            status.terminated -> "Connection terminated"
                            else -> "Unknown"
                        }
                        Log.w(tag, "Stopping tunnel due to: $reason")
                        // Small delay to allow OLM error to be emitted and shown in UI before stopping
                        delay(100)
                        disconnect()
                    }
                }
            }
        }
    }

    /**
     * Check if an error code indicates a session-expired condition
     */
    private fun isSessionExpiredError(errorCode: String): Boolean {
        return when (errorCode.uppercase()) {
            "UNAUTHORIZED",
            "SESSION_EXPIRED",
            "ORG_ACCESS_POLICY_SESSION_EXPIRED",
            "INVALID_USER_SESSION",
            "USER_ID_NOT_FOUND" -> true
            else -> false
        }
    }

    /**
     * Update internal state based on socket status response
     */
    private fun updateConnectionStatusFromSocket(status: SocketStatusResponse) {
        val currentState = _tunnelState.value

        // Only update if service is running
        if (!currentState.isServiceRunning) {
            return
        }

        val evidenceState = currentState.copy(
            isSocketConnected = status.connected,
            isRegistered = status.registered == true,
            isNetworkSettingsApplied = goBackend?.hasAppliedNetworkSettings() == true,
            hasConnectedPeer =
                status.peers.orEmpty().values.any { it.connected == true } ||
                    status.exitNode?.connected == true,
            isConnecting = false,
            errorMessage = if (status.terminated) "Connection terminated" else null,
            strictPrivateDnsServer = goBackend?.strictPrivateDnsServerName,
        )
        val updatedState = evidenceState.copy(
            isConnecting = status.connected && !evidenceState.isFullyConnected,
            statusMessage = determineStatusMessage(status, evidenceState),
        )
        updateState(updatedState)
    }

    /**
     * Determine human-readable status message from socket response
     */
    private fun determineStatusMessage(status: SocketStatusResponse, state: TunnelState): String {
        return when {
            status.terminated -> "Disconnected"
            !status.connected -> "Registering..."
            status.registered != true -> "Registering..."
            state.isFullyConnected -> "Connected"
            status.connected && status.registered == true -> "Registering..."
            else -> "Unknown"
        }
    }

    /**
     * Connect to VPN tunnel
     */
    suspend fun connect() {
        connectInternal(useStoredCredentials = false)
    }

    suspend fun connectFromStoredAccount(): TunnelStartResult =
        connectInternal(useStoredCredentials = true)

    private suspend fun connectInternal(useStoredCredentials: Boolean): TunnelStartResult = operationMutex.withLock {
        if (_tunnelState.value.isServiceRunning || _tunnelState.value.isConnecting) {
            Log.d(tag, "Tunnel startup is already in progress, ignoring duplicate request")
            return@withLock TunnelStartResult.STARTED
        }

        Log.i(tag, "Starting tunnel connection")

        updateState(_tunnelState.value.copy(
            isConnecting = true,
            isServiceRunning = false,
            isSocketConnected = false,
            isRegistered = false,
            isNetworkSettingsApplied = false,
            hasConnectedPeer = false,
            statusMessage = "Starting VPN service...",
            errorMessage = null
        ))

        try {
            // Get current user and credentials
            val activeAccount = accountManager.activeAccount
            if (activeAccount == null) {
                throw PermanentStartupException("No active account")
            }

            val userId = activeAccount.userId
            val orgId = activeAccount.orgId

            Log.i(tag, "=== CONNECT: Starting connection for user=$userId, org=$orgId ===")
            Log.i(tag, "Active account details: userId=${activeAccount.userId}, orgId=${activeAccount.orgId}")

            if (orgId.isEmpty() || activeAccount.hostname.isBlank()) {
                throw PermanentStartupException("No organization or server selected")
            }

            // Get user session token
            val userToken = secretManager.getSessionToken(userId)
            if (userToken == null) {
                throw PermanentStartupException("No session token found")
            }

            // A system-started Always-On service cannot launch an interactive credential flow.
            // It may only reuse the encrypted account state created by the normal UI flow.
            if (!useStoredCredentials) {
                authManager.ensureOlmCredentials(userId)
            }

            // Get OLM credentials
            val olmId = secretManager.getOlmId(userId)
            val olmSecret = secretManager.getOlmSecret(userId)

            if (olmId == null || olmSecret == null) {
                throw PermanentStartupException("Failed to retrieve OLM credentials")
            }

            Log.i(tag, "Using OLM credentials for user $userId, org $orgId, olmId=$olmId")
            Log.i(tag, "About to build TunnelConfig with orgId=$orgId")

            // Get configuration: the server's settings are fetched on every connect, so a change
            // made on the server applies to the next connection. A slow server must not hold up
            // connecting, so after a short wait the last fetched settings apply instead. The
            // global settings are re-read from storage so the tunnel always starts with what the
            // Settings screen saved, even if a change notification was missed.
            val serverSettings = withTimeoutOrNull(CLIENT_SETTINGS_CONNECT_TIMEOUT_MS) {
                refreshClientSettings(orgId)
            } ?: applyCachedClientSettings(userId, orgId)
            val config = configManager.effectiveConfig(orgId, serverSettings)
            val primaryDNS = config.primaryDNSServer
            val secondaryDNS = config.secondaryDNSServer
            val overrideDns = config.dnsOverrideEnabled ?: true
            val tunnelDns = config.dnsTunnelEnabled ?: false
            val mtu = config.mtu ?: ConfigManager.DEFAULT_MTU
            val exitNodeTakesPrecedence = config.exitNodeTakesPrecedence ?: false
            val excludedApplications = ExcludedApplications.forConfig(config, context.packageName)

            Log.d(tag, "DNS Configuration - overrideDns: $overrideDns, tunnelDns: $tunnelDns, primaryDNS: $primaryDNS, secondaryDNS: $secondaryDNS")

            val fpCollector = AndroidFingerprintCollector(context)
            val initialFingerprint = fpCollector.gatherFingerprintInfo()
            val initialPostures = fpCollector.gatherPostureChecks()

            // Re-apply the saved exit node, if any, as the tunnel comes up
            val savedGateway = resolveSavedExitNode(orgId)

            // Start tunnel
            withContext(Dispatchers.IO) {
                val initConfigBuilder = InitConfig.Builder()
                    .setEnableAPI(true)
                    .setLogLevel("debug")
                    .setAgent("Pangolin Android")
                    .setVersion(context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown")
                    .setSocketPath(File(context.filesDir, "pangolin.sock").absolutePath)
                    // Always collected, as on the other clients. Go rotates it at 10 MB, keeping 3 backups.
                    .setLogFilePath(File(context.filesDir, "pangolin.log").absolutePath)

                val initConfig = initConfigBuilder.build()

                // Note: when this is left empty (no custom DNS configured), olm's
                // SystemDnsMonitor (started by GoBackend before the tunnel comes up)
                // detects and keeps the device's real DNS servers up to date instead.
                // Passing a detected value here would be indistinguishable from an
                // explicit user override and would stop it from being auto-updated.
                val upstreamDns = mutableListOf<String>()
                if (!primaryDNS.isNullOrBlank()) {
                    upstreamDns.add(DnsServerAddress.toHostPort(primaryDNS.trim()))
                }
                if (!secondaryDNS.isNullOrBlank()) {
                    upstreamDns.add(DnsServerAddress.toHostPort(secondaryDNS.trim()))
                }

                val tunnelConfig = TunnelConfig.Builder()
                    .setEndpoint(activeAccount.hostname)
                    .setId(olmId)
                    .setSecret(olmSecret)
                    .setUserToken(userToken)
                    .setOrgId(orgId)
                    .setMtu(mtu)
                    .setUpstreamDNS(upstreamDns)
                    .setPingIntervalSeconds(10)
                    .setPingTimeoutSeconds(30)
                    .setHolepunch(true)
                    .setOverrideDNS(overrideDns)
                    .setTunnelDNS(tunnelDns)
                    .setExitNodeTakesPrecedence(exitNodeTakesPrecedence)
                    .setMatchDomains(config.matchDomains.orEmpty().map { TunnelMatchDomain(it.domain, it.servers, it.tunnel) })
                    .setFingerprint(initialFingerprint.toMap())
                    .setPostures(initialPostures.toMap())
                    .setGateway(savedGateway?.siteResourceId ?: 0, savedGateway?.siteIds ?: emptyList())
                    .setExcludedApplications(excludedApplications)
                    .build()

                Log.d(tag, "=== TUNNEL CONFIG: Starting tunnel with OLM ID: $olmId, Org ID: $orgId ===")
                Log.d(tag, "Full tunnel config - endpoint: ${activeAccount.hostname}, mtu: 1280, dns: $primaryDNS")
                // Create tunnel instance if not already created
                if (tunnel == null) {
                    tunnel = createTunnel()
                }
                goBackend?.setState(tunnel!!, Tunnel.State.UP, tunnelConfig, initConfig)
            }

            updateState(_tunnelState.value.copy(
                isServiceRunning = true,
                isConnecting = true,
                statusMessage = "VPN service started, connecting..."
            ))

            // Start socket polling
            startSocketPolling()

            fingerprintManager.start(initialPostures)
            return@withLock TunnelStartResult.STARTED
        } catch (e: Exception) {
            Log.e(tag, "Failed to start tunnel", e)
            updateState(_tunnelState.value.copy(
                isServiceRunning = false,
                isConnecting = false,
                isSocketConnected = false,
                isRegistered = false,
                isNetworkSettingsApplied = false,
                hasConnectedPeer = false,
                statusMessage = "Connection failed",
                errorMessage = e.message ?: "Unknown error"
            ))
            return@withLock if (
                useStoredCredentials &&
                (e is PermanentStartupException ||
                    (e is BackendException && StoredTunnelFailurePolicy.isTerminal(e.reason)))
            ) {
                TunnelStartResult.TERMINAL_FAILURE
            } else {
                TunnelStartResult.RETRYABLE_FAILURE
            }
        }
    }

    /**
     * Disconnect from VPN tunnel
     */
    suspend fun disconnect() = operationMutex.withLock {
        Log.i(tag, "Stopping tunnel connection")

        updateState(_tunnelState.value.copy(
            statusMessage = "Disconnecting...",
            isConnecting = false
        ))

        try {
            fingerprintManager.stop()

            stopSocketPolling()

            withContext(Dispatchers.IO) {
                // Use the same tunnel instance that was used for connect
                if (tunnel != null) {
                    goBackend?.setState(tunnel!!, Tunnel.State.DOWN, null, null)
                } else {
                    Log.w(tag, "No tunnel instance to disconnect")
                }
            }

            updateState(TunnelState(
                isServiceRunning = false,
                isConnecting = false,
                isSocketConnected = false,
                isRegistered = false,
                statusMessage = "Disconnected"
            ))

        } catch (e: Exception) {
            Log.e(tag, "Failed to stop tunnel", e)
            updateState(_tunnelState.value.copy(
                statusMessage = "Disconnection failed",
                errorMessage = e.message ?: "Unknown error"
            ))
        }
    }

    // MARK: - Client Settings

    /**
     * Fetches the settings the org's server manages and applies them, returning them. Runs on
     * every connect, on an org switch, when Settings opens, and every few seconds while the
     * Settings screen is visible. If the server can't be reached the last fetched settings keep
     * applying. Nothing is saved when they haven't changed, so polling doesn't rewrite the
     * account file.
     */
    suspend fun refreshClientSettings(
        orgId: String? = authManager.currentOrg.value?.orgId ?: accountManager.activeAccount?.orgId
    ): ClientSettings? {
        val userId = accountManager.activeUserId
        if (orgId.isNullOrEmpty() || userId.isEmpty()) {
            configManager.setActiveOrg(null)
            return null
        }

        if (authManager.isAuthenticated.value && !authManager.sessionExpired.value) {
            try {
                val settings = authManager.apiClient.getMyClientSettings(orgId)
                accountManager.setServerSettings(userId, orgId, settings)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "Could not fetch client settings (${e.message}); using the last known settings")
            }
        }
        return applyCachedClientSettings(userId, orgId)
    }

    /** Publishes the last fetched settings of orgId as the active org's, and returns them. */
    private fun applyCachedClientSettings(userId: String, orgId: String): ClientSettings? {
        val server = accountManager.getServerSettings(userId, orgId)
        val name = authManager.currentOrg.value?.takeIf { it.orgId == orgId }?.name ?: orgId
        configManager.setActiveOrg(ActiveOrg(orgId, name, server))
        return server
    }

    /** Whether the org's server forces the exit node, so the user can't change it. */
    private fun isExitNodeLocked(orgId: String): Boolean {
        return accountManager.getServerSettings(accountManager.activeUserId, orgId)?.lockedExitNode != null
    }

    // MARK: - Exit Nodes

    /** Reloads the current org's exit nodes from the server. */
    suspend fun refreshExitNodes() {
        val org = authManager.currentOrg.value ?: return
        if (!authManager.isAuthenticated.value || authManager.sessionExpired.value) return

        try {
            val gateways = authManager.apiClient.listGatewayResources(org.orgId)
            _exitNodeList.value = ExitNodeList(org.orgId, gateways)
        } catch (e: Exception) {
            if (e is APIError.HttpError && e.status == 403) {
                _exitNodeList.value = ExitNodeList(org.orgId, emptyList())
            }
            Log.d(tag, "Failed to list exit nodes: ${e.message}")
        }
    }

    private fun isTunnelLive(): Boolean {
        val state = _tunnelState.value
        return state.isServiceRunning && state.isSocketConnected && state.isRegistered
    }

    /**
     * Routes all traffic through the given exit node. With the tunnel up it takes effect
     * immediately; otherwise the choice is saved and applied on the next connect.
     * Returns an error message to show the user, or null on success.
     */
    suspend fun selectExitNode(node: SiteResource): String? {
        val orgId = authManager.currentOrg.value?.orgId ?: return "No organization selected"
        val userId = accountManager.activeUserId
        if (isExitNodeLocked(orgId)) return "The exit node is locked by your organization"

        if (isTunnelLive()) {
            try {
                socketManager.selectGateway(node.siteResourceId, node.siteIds)
            } catch (e: Exception) {
                Log.e(tag, "Failed to select exit node", e)
                return "Failed to route traffic through ${node.name}: ${e.message}"
            }
        }

        accountManager.setExitNode(userId, orgId, node.siteResourceId)
        return null
    }

    /**
     * Stops routing traffic through an exit node and forgets the saved choice for the current org.
     * Returns an error message to show the user, or null on success.
     */
    suspend fun disableExitNode(): String? {
        val currentOrgId = authManager.currentOrg.value?.orgId ?: accountManager.activeAccount?.orgId
        if (currentOrgId != null && isExitNodeLocked(currentOrgId)) {
            return "The exit node is locked by your organization"
        }

        if (isTunnelLive()) {
            try {
                socketManager.disableGateway()
            } catch (e: Exception) {
                Log.e(tag, "Failed to disable exit node", e)
                return "Failed to disable the exit node: ${e.message}"
            }
        }

        val orgId = authManager.currentOrg.value?.orgId ?: accountManager.activeAccount?.orgId
        if (orgId != null) {
            accountManager.setExitNode(accountManager.activeUserId, orgId, null)
        }
        return null
    }

    /**
     * Turns the saved exit node into the resource and site IDs to establish when connecting, or
     * null to connect without one. Only the resource ID is saved (scoped to account + org),
     * so a deleted, disabled or site-less resource is skipped.
     */
    private suspend fun resolveSavedExitNode(orgId: String): SiteResource? {
        val userId = accountManager.activeUserId
        val savedResourceId = effectiveExitNode(
            accountManager.getServerSettings(userId, orgId),
            accountManager.getExitNode(userId, orgId),
            configManager.orgConfig(orgId)
        ) ?: return null

        return try {
            val gateway = authManager.apiClient.listGatewayResources(orgId)
                .firstOrNull { it.siteResourceId == savedResourceId }
            if (gateway == null) {
                Log.w(tag, "Saved exit node no longer exists or is disabled; not using it")
            }
            gateway
        } catch (e: Exception) {
            Log.w(tag, "Could not look up saved exit node (${e.message}); connecting without it")
            null
        }
    }

    /**
     * Switch to a different organization
     */
    suspend fun switchOrg(orgId: String) {
        Log.i(tag, "Switching to organization: $orgId")

        try {
            val response = socketManager.switchOrg(orgId)
            Log.i(tag, "Organization switched: ${response.status}")

            // Update account manager
            val activeAccount = accountManager.activeAccount
            if (activeAccount != null) {
                accountManager.setUserOrganization(activeAccount.userId, orgId)
            }
            // currentOrg may not have caught up yet, so name the org explicitly.
            refreshClientSettings(orgId)

        } catch (e: Exception) {
            Log.e(tag, "Failed to switch organization", e)
        }
    }

    /**
     * Start polling socket for status updates
     */
    private fun startSocketPolling() {
        if (pollingJob?.isActive == true) {
            Log.d(tag, "Socket polling already active")
            return
        }

        statusPollingManager?.startPolling()

        pollingJob = scope.launch {
            while (isActive) {
                delay(1000) // Check every second

                val currentState = _tunnelState.value
                if (!currentState.isServiceRunning) {
                    // Service stopped, stop polling
                    break
                }
            }
        }

        Log.d(tag, "Socket polling started")
    }

    /**
     * Stop polling socket for status updates
     */
    private fun stopSocketPolling() {
        statusPollingManager?.stopPolling()
        pollingJob?.cancel()
        pollingJob = null
        Log.d(tag, "Socket polling stopped")
    }

    /**
     * Pause status polling (called when entering low power mode)
     */
    fun pauseStatusPolling() {
        statusPollingManager?.pausePolling()
        Log.d(tag, "Status polling paused (low power mode)")
    }

    /**
     * Resume status polling (called when exiting low power mode)
     */
    fun resumeStatusPolling() {
        statusPollingManager?.resumePolling()
        Log.d(tag, "Status polling resumed (normal power mode)")
    }

    /**
     * Update tunnel state
     */
    private fun updateState(newState: TunnelState) {
        val previousReady = _tunnelState.value.isFullyConnected
        val readinessChanged = newState.isFullyConnected != previousReady
        readinessEpoch.recordTransition(previousReady, newState.isFullyConnected)
        _tunnelState.value = newState

        notifyTileUpdate()

        if (newState.isServiceRunning && readinessChanged) {
            goBackend?.updateForegroundNotification(newState.isFullyConnected)
        }
    }

    fun readinessEpochSnapshot(): Long = readinessEpoch.snapshot()

    fun runIfReadinessStable(expectedEpoch: Long, action: () -> Unit): Boolean =
        readinessEpoch.runIfUnchanged(
            expectedEpoch = expectedEpoch,
            isReady = { _tunnelState.value.isFullyConnected },
            action = action,
        )

    fun platformAlwaysOnState(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching { goBackend?.isAlwaysOn }.getOrNull()
    }

    /**
     * Create a Tunnel instance for Go backend
     */
    private fun createTunnel(): Tunnel {
        return object : Tunnel {
            override fun getName(): String = "pangolin"

            override fun onStateChange(newState: Tunnel.State) {
                Log.d(tag, "Tunnel state changed to: $newState")
                val isServiceUp = goBackend?.getState(this) == Tunnel.State.UP

                if (!isServiceUp) {
                    updateState(_tunnelState.value.copy(
                        isServiceRunning = false,
                        isConnecting = false,
                        isSocketConnected = false,
                        isRegistered = false,
                        isNetworkSettingsApplied = false,
                        hasConnectedPeer = false,
                        statusMessage = "Disconnected"
                    ))
                    stopSocketPolling()
                }
            }
        }
    }

    /**
     * Get current backend state
     */
    fun getCurrentState(): Tunnel.State? {
        return if (tunnel != null) {
            goBackend?.getState(tunnel!!)
        } else {
            Tunnel.State.DOWN
        }
    }

    /**
     * Clean up resources
     */
    fun cleanup() {
        stopSocketPolling()
        scope.cancel()
    }

    private fun notifyTileUpdate() {
        TileService.requestListeningState(
            context,
            ComponentName(context, PangolinTileService::class.java)
        )
    }

    companion object {
        // A slow server must not hold up connecting; the cached settings apply instead.
        private const val CLIENT_SETTINGS_CONNECT_TIMEOUT_MS = 5_000L

        @Volatile
        private var instance: TunnelManager? = null

        fun getInstance(
            context: Context,
            authManager: AuthManager,
            accountManager: AccountManager,
            secretManager: SecretManager,
            configManager: ConfigManager,
            socketManager: SocketManager,
            fingerprintManager: FingerprintManager
        ): TunnelManager {
            return instance ?: synchronized(this) {
                instance ?: TunnelManager(
                    context.applicationContext,
                    authManager,
                    accountManager,
                    secretManager,
                    configManager,
                    socketManager,
                    fingerprintManager
                ).also { instance = it }
            }
        }

        fun getInstance(): TunnelManager? {
            return instance
        }
    }
}

enum class TunnelStartResult {
    STARTED,
    RETRYABLE_FAILURE,
    TERMINAL_FAILURE,
}

private class PermanentStartupException(message: String) : Exception(message)

internal object StoredTunnelFailurePolicy {
    fun isTerminal(reason: BackendException.Reason): Boolean = when (reason) {
        BackendException.Reason.TUNNEL_MISSING_CONFIG,
        BackendException.Reason.VPN_NOT_AUTHORIZED -> true
        BackendException.Reason.UNKNOWN_KERNEL_MODULE_NAME,
        BackendException.Reason.WG_QUICK_CONFIG_ERROR_CODE,
        BackendException.Reason.UNABLE_TO_START_VPN,
        BackendException.Reason.TUN_CREATION_ERROR,
        BackendException.Reason.GO_ACTIVATION_ERROR_CODE,
        BackendException.Reason.DNS_RESOLUTION_FAILURE -> false
    }
}

internal class ReadinessEpoch {
    private val value = AtomicLong(0)

    @Synchronized
    fun recordTransition(previousReady: Boolean, nextReady: Boolean) {
        if (previousReady != nextReady) value.incrementAndGet()
    }

    @Synchronized
    fun snapshot(): Long = value.get()

    @Synchronized
    fun runIfUnchanged(
        expectedEpoch: Long,
        isReady: () -> Boolean,
        action: () -> Unit,
    ): Boolean {
        if (value.get() != expectedEpoch || !isReady()) return false
        action()
        return true
    }
}

/**
 * Represents the current state of the VPN tunnel
 */
/** The exit nodes available in the current org and the selected one's site resource ID, if any. */
data class ExitNodeUiState(
    val nodes: List<SiteResource>,
    val activeId: Int?,
    val locked: Boolean = false
)

data class TunnelState(
    val isServiceRunning: Boolean = false,
    val isConnecting: Boolean = false,
    val isSocketConnected: Boolean = false,
    val isRegistered: Boolean = false,
    val isNetworkSettingsApplied: Boolean = false,
    val hasConnectedPeer: Boolean = false,
    val statusMessage: String = "Disconnected",
    val errorMessage: String? = null,
    /** Android Private DNS hostname when it is in strict mode, which bypasses tunnel DNS. */
    val strictPrivateDnsServer: String? = null
) {
    val isFullyConnected: Boolean
        get() = isServiceRunning &&
            isSocketConnected &&
            isRegistered &&
            isNetworkSettingsApplied &&
            hasConnectedPeer &&
            !isConnecting
    
    /**
     * Can enable the tunnel only if fully disconnected and ready to connect
     */
    val canEnable: Boolean
        get() = !isServiceRunning && !isConnecting && !isSocketConnected && !isRegistered
    
    /**
     * Can disable the tunnel if:
     * - Currently connected/connecting (to allow stopping a connection attempt)
     * - Service is running (regardless of connection state)
     */
    val canDisable: Boolean
        get() = isServiceRunning || isConnecting || isSocketConnected
}
