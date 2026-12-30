package net.pangolin.Pangolin

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

import net.pangolin.Pangolin.databinding.ActivityMainBinding
import net.pangolin.Pangolin.databinding.ContentMainBinding
import net.pangolin.Pangolin.util.APIClient
import net.pangolin.Pangolin.util.AuthManager
import net.pangolin.Pangolin.util.AccountManager
import net.pangolin.Pangolin.util.ConfigManager
import net.pangolin.Pangolin.util.FingerprintManager
import net.pangolin.Pangolin.ui.DevicePostureDialog
import net.pangolin.Pangolin.util.PostureCheck
import net.pangolin.Pangolin.util.SecretManager
import net.pangolin.Pangolin.util.SocketManager
import net.pangolin.Pangolin.util.TunnelManager
import net.pangolin.Pangolin.util.TunnelState
import net.pangolin.Pangolin.util.accountDisplayName
import net.pangolin.Pangolin.util.userDisplayName

class MainActivity : BaseNavigationActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var contentBinding: ContentMainBinding
    private lateinit var runtime: PangolinRuntime

    // Authentication managers
    private lateinit var apiClient: APIClient
    private lateinit var authManager: AuthManager
    private lateinit var accountManager: AccountManager
    private lateinit var configManager: ConfigManager
    private lateinit var secretManager: SecretManager
    private lateinit var socketManager: SocketManager
    private lateinit var fingerprintManager: FingerprintManager
    private var devicePostureDialog: AlertDialog? = null
    
    // Tunnel manager
    private lateinit var tunnelManager: TunnelManager

    // VPN permission launcher
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            requestNotificationPermissionAndConnect()
        } else {
            Log.e("MainActivity", "VPN permission denied")
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Log.w("MainActivity", "Notification permission denied; VPN status may be hidden")
        }
        checkBatteryOptimizationAndConnect()
    }

    // Battery optimization permission launcher
    private val batteryOptimizationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        // User returned from battery optimization settings
        // Check if they granted the permission and connect regardless
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
                Log.i("MainActivity", "Battery optimization exemption granted")
            } else {
                Log.w("MainActivity", "Battery optimization exemption not granted, connecting anyway")
            }
        }
        // Connect regardless of the result - the user can choose not to exempt
        lifecycleScope.launch {
            tunnelManager.connect()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Reuse the process-wide graph that also handles Android Always-On startup.
        runtime = (application as PangolinApplication).runtime
        secretManager = runtime.secretManager
        accountManager = runtime.accountManager
        configManager = runtime.configManager
        apiClient = runtime.apiClient
        socketManager = runtime.socketManager
        fingerprintManager = runtime.fingerprintManager
        authManager = runtime.authManager
        tunnelManager = runtime.tunnelManager
        // Check if there are any accounts - if not, go to LoginActivity
        val accounts = accountManager.accounts
        // // log the accounts for debugging
        Log.d("MainActivity", "Existing accounts: $accounts")
        if (accounts.isEmpty()) {
            val intent = Intent(this, LoginActivity::class.java)
            startActivity(intent)
            finish()
            return
        }

        // Setup navigation using base class
        setupNavigation(binding.drawerLayout, binding.navView, binding.toolbar)


        // Bind content layout
        contentBinding = ContentMainBinding.bind(binding.content.root)

        // Show loading overlay initially
        contentBinding.loadingOverlay.visibility = android.view.View.VISIBLE
        contentBinding.mainContent.visibility = android.view.View.GONE

        if (intent?.getBooleanExtra("auto_connect", false) == true) {
            val currentState = tunnelManager.tunnelState.value
            if (!currentState.isServiceRunning && !currentState.isConnecting) {
                lifecycleScope.launch {
                    tunnelManager.connect()
                }
            }

            intent.removeExtra("auto_connect")
        }

        // Setup toggle switch listener with helper function
        fun setupToggleListener() {
            contentBinding.toggleConnect.setOnCheckedChangeListener { _, isChecked ->
                lifecycleScope.launch {
                    // Check if session is expired first
                    if (authManager.sessionExpired.value && isChecked) {
                        // Session expired, can't connect - revert toggle
                        contentBinding.toggleConnect.setOnCheckedChangeListener(null)
                        contentBinding.toggleConnect.isChecked = false
                        setupToggleListener()
                        return@launch
                    }
                    
                    // Check if server is down
                    if (authManager.isServerDown.value && isChecked) {
                        // Server is down, can't connect - revert toggle
                        contentBinding.toggleConnect.setOnCheckedChangeListener(null)
                        contentBinding.toggleConnect.isChecked = false
                        setupToggleListener()
                        return@launch
                    }
                    
                    val currentState = tunnelManager.tunnelState.value
                    
                    // Check if the action is allowed based on current state
                    if (isChecked && !currentState.canEnable) {
                        // Trying to enable but not in a state that allows it - revert toggle
                        contentBinding.toggleConnect.setOnCheckedChangeListener(null)
                        contentBinding.toggleConnect.isChecked = false
                        setupToggleListener()
                        return@launch
                    } else if (!isChecked && !currentState.canDisable) {
                        // Trying to disable but not in a state that allows it - revert toggle
                        contentBinding.toggleConnect.setOnCheckedChangeListener(null)
                        contentBinding.toggleConnect.isChecked = true
                        setupToggleListener()
                        return@launch
                    }
                    
                    // Action is allowed, proceed
                    if (isChecked) {
                        connectTunnel()
                    } else {
                        disconnectTunnelFromUi()
                    }
                }
            }
        }
        setupToggleListener()

//        // Setup login button click listener
//        contentBinding.btnLogin.setOnClickListener {
//            val intent = Intent(this, LoginActivity::class.java)
//            startActivity(intent)
//        }

        // Setup status card click listener to toggle the switch
        contentBinding.statusCard.setOnClickListener {
            lifecycleScope.launch {
                // Don't allow interaction if session is expired
                if (authManager.sessionExpired.value) {
                    return@launch
                }

                val currentState = tunnelManager.tunnelState.value
                val currentToggleState = contentBinding.toggleConnect.isChecked

                // If server is down and VPN is already off, don't allow turning on
                if (authManager.isServerDown.value && !currentToggleState) {
                    return@launch
                }
                
                // Only allow toggle if the resulting action would be allowed
                if (!currentToggleState && currentState.canEnable) {
                    // Currently off, want to turn on, and can enable
                    contentBinding.toggleConnect.isChecked = true
                } else if (currentToggleState && currentState.canDisable) {
                    // Currently on, want to turn off, and can disable
                    contentBinding.toggleConnect.isChecked = false
                }
                // Otherwise, ignore the click (rapid toggle prevention)
            }
        }

        // Setup account card click listener
        contentBinding.accountButtonLayout.setOnClickListener {
            showAccountManagementDialog()
        }

        // Setup organization card click listener
        contentBinding.organizationButtonLayout.setOnClickListener {
            // Don't allow org picker when session is expired
            if (!authManager.sessionExpired.value) {
                showOrganizationPickerDialog()
            }
        }

        // Setup exit node card click listener
        contentBinding.exitNodeButtonLayout.setOnClickListener {
            if (!authManager.sessionExpired.value) {
                showExitNodePickerDialog()
            }
        }

        // Setup links card click listeners
        contentBinding.linkDashboard.setOnClickListener {
            val activeAccount = accountManager.activeAccount
            if (activeAccount != null) {
                val dashboardUrl = "${activeAccount.hostname}"
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(dashboardUrl))
                startActivity(intent)
            }
        }

        contentBinding.linkHowPangolinWorks.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://docs.pangolin.net/about/how-pangolin-works"))
            startActivity(intent)
        }

        contentBinding.linkDocumentation.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://docs.pangolin.net/"))
            startActivity(intent)
        }

        // Setup status details card click listener
        contentBinding.statusDetailsButton.setOnClickListener {
            val intent = Intent(this, StatusActivity::class.java)
            startActivity(intent)
        }

        // Observe tunnel state changes
        lifecycleScope.launch {
            tunnelManager.tunnelState.collect { state ->
                updateTunnelState(state)
            }
        }

        // Set theme-aware logo
        setThemeAwareLogo()

        // Initialize UI state
        updateAccountOrgCard()

        // Initialize auth manager and check authentication state
        lifecycleScope.launch {
            try {
                authManager.initialize()
                // Hide loading overlay and show content once initialization is complete
                contentBinding.loadingOverlay.visibility = android.view.View.GONE
                contentBinding.mainContent.visibility = android.view.View.VISIBLE
                // Update connection controls based on server status
                updateConnectionControls()
            } catch (e: Exception) {
                Log.e("MainActivity", "Error initializing auth manager", e)
                // Hide loading overlay even on error
                contentBinding.loadingOverlay.visibility = android.view.View.GONE
                contentBinding.mainContent.visibility = android.view.View.VISIBLE
                updateConnectionControls()
            }
        }

        // Observe authentication state to update UI
        lifecycleScope.launch {
            authManager.isAuthenticated.collect { isAuthenticated ->
//                updateLoginButtonText(isAuthenticated)
                updateAccountOrgCard()
            }
        }

        // Observe current user changes
        lifecycleScope.launch {
            authManager.currentUser.collect {
                updateAccountOrgCard()
            }
        }

        // Observe current organization changes
        lifecycleScope.launch {
            authManager.currentOrg.collect {
                updateAccountOrgCard()
            }
        }

        // Observe the available exit nodes and the selected one
        lifecycleScope.launch {
            tunnelManager.exitNodeState.collect {
                updateExitNodeSection()
            }
        }

        // Reload the exit nodes when the org changes, sign-in completes, or the tunnel connects
        // (connecting applies the saved exit node)
        lifecycleScope.launch {
            authManager.currentOrg.collect {
                tunnelManager.refreshExitNodes()
            }
        }
        lifecycleScope.launch {
            authManager.isAuthenticated.collect { authenticated ->
                if (authenticated) tunnelManager.refreshExitNodes()
            }
        }
        lifecycleScope.launch {
            tunnelManager.tunnelState.map { it.isFullyConnected }.distinctUntilChanged().collect { connected ->
                if (connected) tunnelManager.refreshExitNodes()
            }
        }

        // Strict Private DNS sends every lookup to the provider over TLS, bypassing the
        // tunnel's DNS server, so aliases and private resources can't resolve. Warn once
        // per connection instead of looking connected while names silently fail.
        lifecycleScope.launch {
            tunnelManager.tunnelState
                .map { if (it.isFullyConnected) it.strictPrivateDnsServer else null }
                .distinctUntilChanged()
                .collect { server ->
                    if (server == null) {
                        strictPrivateDnsWarned = false
                    } else if (!strictPrivateDnsWarned &&
                        configManager.activeEffectiveConfig().dnsOverrideEnabled != false
                    ) {
                        strictPrivateDnsWarned = true
                        showStrictPrivateDnsDialog(server)
                    }
                }
        }

        // Observe server info changes
        lifecycleScope.launch {
            authManager.serverInfo.collect {
                updateWatermarkMessage()
            }
        }

        // Observe server down status
        lifecycleScope.launch {
            authManager.isServerDown.collect { isServerDown ->
                contentBinding.serverDownBanner.visibility = if (isServerDown) View.VISIBLE else View.GONE
                updateConnectionControls()
                updateErrorMessage()
            }
        }

        // Observe error messages
        lifecycleScope.launch {
            authManager.errorMessage.collect {
                updateErrorMessage()
            }
        }

        // Observe OLM errors and show alert dialog
        lifecycleScope.launch {
            tunnelManager.olmErrorFlow?.collectLatest { olmError ->
                Log.w("MainActivity", "OLM error received: code=${olmError.code}, message=${olmError.message}")
                // Failed posture checks get their own dialog, below.
                if (olmError.checks.isNullOrEmpty()) {
                    showOlmErrorDialog(olmError.code, olmError.message)
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                tunnelManager.failedPostureChecks.collect { checks -> showDevicePostureDialog(checks) }
            }
        }

        // Observe session expired state
        lifecycleScope.launch {
            authManager.sessionExpired.collect { isExpired ->
                updateConnectionControls()
                updateAccountOrgCard()
                updateWatermarkMessage()
                updateErrorMessage()
            }
        }

        // Observe device auth in progress to update re-auth button state
        lifecycleScope.launch {
            authManager.isDeviceAuthInProgress.collect { isInProgress ->
                if (authManager.sessionExpired.value) {
                    contentBinding.btnReauth.isEnabled = !isInProgress
                }
            }
        }
    }

    private companion object {
        // Process-wide so recreating this activity doesn't repeat the warning for the
        // same connection; cleared when the tunnel disconnects or the mode changes.
        var strictPrivateDnsWarned = false
    }

    private fun showStrictPrivateDnsDialog(server: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Private DNS is bypassing Pangolin")
            .setMessage(
                "Android's Private DNS is set to \"$server\". In this mode Android sends all " +
                    "DNS lookups directly to that provider, so Pangolin aliases and private " +
                    "resources will not resolve.\n\nTo use them, set Settings → Network & " +
                    "internet → Private DNS to \"Automatic\" or \"Off\"."
            )
            .setPositiveButton("Open settings") { _, _ ->
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS))
                } catch (e: Exception) {
                    Log.w("MainActivity", "Unable to open network settings", e)
                }
            }
            .setNegativeButton("Dismiss", null)
            .show()
    }

    private fun showDevicePostureDialog(checks: List<PostureCheck>) {
        // Without its listener, so that replacing the dialog doesn't count as the user closing it.
        devicePostureDialog?.apply {
            setOnDismissListener(null)
            dismiss()
        }
        devicePostureDialog = null
        if (checks.isEmpty()) return
        devicePostureDialog = DevicePostureDialog.show(
            context = this,
            checks = checks,
            onRetry = { connectTunnel() },
            onDismiss = {
                devicePostureDialog = null
                tunnelManager.clearFailedPostureChecks()
            },
        )
    }

    private fun showOlmErrorDialog(code: String, message: String) {
        runOnUiThread {
            val icon = ContextCompat.getDrawable(this, R.drawable.ic_error)
            val errorColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorError, android.graphics.Color.RED)
            icon?.setTint(errorColor)

            MaterialAlertDialogBuilder(this)
                .setTitle("Connection Error")
                .setIcon(icon)
                .setMessage(message)
                .setPositiveButton("Dismiss", null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        
        // Check if there are any accounts - if not, go to LoginActivity
        val accounts = accountManager.accounts
        // // log the accounts for debugging
        Log.d("MainActivity", "Existing accounts on resume: $accounts")
        if (accounts.isEmpty()) {
            val intent = Intent(this, LoginActivity::class.java)
            startActivity(intent)
            finish()
            return
        }
        
        // Sync APIClient with active account token - critical after returning from sign-in
        // where a different APIClient instance may have been used
        authManager.syncApiClientForActiveAccount()
        
        // Re-check session validity when app returns to foreground
        if (authManager.isAuthenticated.value) {
            lifecycleScope.launch {
                try {
                    authManager.initialize()
                } catch (e: Exception) {
                    Log.e("MainActivity", "Failed to re-initialize auth on resume: ${e.message}")
                }
            }
        }
        
        // Update authentication state
        updateAccountOrgCard()
    }

    private fun setThemeAwareLogo() {
        val nightModeFlags = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val isDarkMode = nightModeFlags == Configuration.UI_MODE_NIGHT_YES
        
        contentBinding.logoImage.setImageResource(
            if (isDarkMode) R.drawable.word_mark_white else R.drawable.word_mark_black
        )
    }

//    private fun updateLoginButtonText(isAuthenticated: Boolean) {
//        contentBinding.btnLogin.text = if (isAuthenticated) {
//            val userEmail = authManager.currentUser.value?.email ?: "Account"
//            "Signed in as $userEmail"
//        } else {
//            "Sign In"
//        }
//    }

    private fun updateAccountOrgCard() {
        val activeAccount = accountManager.activeAccount
        val currentUser = authManager.currentUser.value
        val currentOrg = authManager.currentOrg.value

        // Always show account card if there's an active account, even when auth fails
        // This ensures users can access account picker to logout or switch accounts
        if (activeAccount != null) {
            // Show the account/org card
            contentBinding.accountOrgCard.visibility = View.VISIBLE
            
            // Use userDisplayName if currentUser exists (when authenticated), else accountDisplayName
            val displayName = if (currentUser != null) {
                userDisplayName(currentUser)
            } else {
                accountDisplayName(activeAccount)
            }
            contentBinding.tvAccountEmail.text = displayName

            // Show organization section only if we have an org and session is not expired
            val sessionExpired = authManager.sessionExpired.value
            if (currentOrg != null && !sessionExpired) {
                contentBinding.organizationSection.visibility = View.VISIBLE
                contentBinding.tvOrganizationName.text = currentOrg.name
                contentBinding.organizationButtonLayout.isEnabled = true
                contentBinding.organizationButtonLayout.alpha = 1.0f
            } else {
                contentBinding.organizationSection.visibility = View.GONE
                contentBinding.organizationButtonLayout.isEnabled = false
                contentBinding.organizationButtonLayout.alpha = 0.5f
            }
            updateExitNodeSection()
        } else {
            // Hide the card only if there's no account at all
            contentBinding.accountOrgCard.visibility = View.GONE
        }
    }

    /**
     * Shows the exit node section under the organization when the org has exit nodes, with the
     * selected one's name (or "None"). Hidden when there are none or the session expired. It also
     * stays up while there's an active selection whose name list hasn't loaded yet, showing "…",
     * so it doesn't disappear and reappear.
     */
    private fun updateExitNodeSection() {
        val state = tunnelManager.exitNodeState.value
        val hasOrg = authManager.currentOrg.value != null
        val show = hasOrg && !authManager.sessionExpired.value &&
            (state.nodes.isNotEmpty() || state.activeId != null)
        contentBinding.exitNodeSection.visibility = if (show) View.VISIBLE else View.GONE
        contentBinding.tvExitNodeName.text = when (val activeId = state.activeId) {
            null -> "None"
            else -> state.nodes.firstOrNull { it.siteResourceId == activeId }?.name ?: "…"
        }
    }

    private fun updateErrorMessage() {
        val errorMessage = authManager.errorMessage.value
        val isServerDown = authManager.isServerDown.value
        val sessionExpired = authManager.sessionExpired.value

        // Hide error message banner when session expired (show re-auth UI instead)
        // Show error message banner only if there's an error and it's not a server down error
        if (!errorMessage.isNullOrEmpty() && !isServerDown && !sessionExpired) {
            contentBinding.errorMessageBanner.visibility = View.VISIBLE
            contentBinding.tvErrorMessage.text = errorMessage
        } else {
            contentBinding.errorMessageBanner.visibility = View.GONE
        }
    }

    private fun updateConnectionControls() {
        val isServerDown = authManager.isServerDown.value
        val sessionExpired = authManager.sessionExpired.value

        if (sessionExpired) {
            // Show re-authentication UI when session expired
            showReAuthenticationUI()
            // Also disable toggle switch
            contentBinding.toggleConnect.isEnabled = false
        } else if (isServerDown) {
            // When server is down, only disable controls if VPN is already off.
            // If the VPN is on, keep the toggle enabled so the user can always disconnect.
            hideReAuthenticationUI()
            val tunnelState = tunnelManager.tunnelState.value
            if (tunnelState.canDisable) {
                // VPN is active — keep controls enabled so user can turn it off
                contentBinding.toggleConnect.isEnabled = true
                contentBinding.statusCard.isEnabled = true
                contentBinding.statusCard.isClickable = true
                contentBinding.statusCard.alpha = 1.0f
            } else {
                // VPN is off — gray everything out since connecting is impossible
                contentBinding.toggleConnect.isEnabled = false
                contentBinding.statusCard.isEnabled = false
                contentBinding.statusCard.isClickable = false
                contentBinding.statusCard.alpha = 0.5f
            }
        } else {
            // Re-enable toggle and status card when server is back up
            hideReAuthenticationUI()
            contentBinding.toggleConnect.isEnabled = true
            contentBinding.statusCard.isEnabled = true
            contentBinding.statusCard.isClickable = true
            contentBinding.statusCard.alpha = 1.0f
        }
    }

    private fun showReAuthenticationUI() {
        // Hide normal connection controls
        contentBinding.toggleConnect.visibility = View.GONE
        contentBinding.statusDot.visibility = View.GONE
        contentBinding.tvStatus.visibility = View.GONE
        contentBinding.tvError.visibility = View.GONE
        contentBinding.progressIndicator.visibility = View.GONE
        
        // Show re-authentication UI
        contentBinding.reauthContainer.visibility = View.VISIBLE
        
        // Setup re-auth button click handler
        contentBinding.btnReauth.setOnClickListener {
            startReAuthentication()
        }
        
        // Disable re-auth button if device auth is in progress
        val isDeviceAuthInProgress = authManager.isDeviceAuthInProgress.value
        contentBinding.btnReauth.isEnabled = !isDeviceAuthInProgress
        
        // Keep status card enabled but non-clickable (visual container only)
        contentBinding.statusCard.isEnabled = true
        contentBinding.statusCard.isClickable = false
        contentBinding.statusCard.alpha = 1.0f
        contentBinding.statusCard.setOnClickListener(null)
        
        // Hide organization selector, exit node selector and watermark when session expired
        contentBinding.organizationSection.visibility = View.GONE
        contentBinding.exitNodeSection.visibility = View.GONE
        contentBinding.tvWatermarkMessage.visibility = View.GONE
    }

    private fun hideReAuthenticationUI() {
        // Hide re-authentication UI
        contentBinding.reauthContainer.visibility = View.GONE
        
        // Restore normal connection controls
        contentBinding.toggleConnect.visibility = View.VISIBLE
        contentBinding.statusDot.visibility = View.VISIBLE
        contentBinding.tvStatus.visibility = View.VISIBLE
        
        // Restore status card click handler
        contentBinding.statusCard.setOnClickListener {
            lifecycleScope.launch {
                // Don't allow interaction if server is down
                if (authManager.isServerDown.value) {
                    return@launch
                }
                
                val currentState = tunnelManager.tunnelState.value
                val currentToggleState = contentBinding.toggleConnect.isChecked
                
                // Only allow toggle if the resulting action would be allowed
                if (!currentToggleState && currentState.canEnable) {
                    // Currently off, want to turn on, and can enable
                    contentBinding.toggleConnect.isChecked = true
                } else if (currentToggleState && currentState.canDisable) {
                    // Currently on, want to turn off, and can disable
                    contentBinding.toggleConnect.isChecked = false
                }
                // Otherwise, ignore the click (rapid toggle prevention)
            }
        }
    }

    private fun startReAuthentication() {
        val isDeviceAuthInProgress = authManager.isDeviceAuthInProgress.value

        // Don't start if already in progress
        if (isDeviceAuthInProgress) {
            Log.d("MainActivity", "Device auth already in progress, ignoring re-auth request")
            return
        }

        val activeAccount = accountManager.activeAccount
        if (activeAccount == null) {
            // No active account — fall back to full login flow
            val intent = Intent(this, LoginActivity::class.java)
            startActivity(intent)
            return
        }

        // We already know the hostname, so skip server selection and go straight to sign-in
        val intent = Intent(this, SignInCodeActivity::class.java)
        intent.putExtra(SignInCodeActivity.EXTRA_HOSTNAME, activeAccount.hostname)
        intent.putExtra("AUTO_START_DEVICE_AUTH", true)
        startActivity(intent)
    }

    private fun updateWatermarkMessage() {
        val serverInfo = authManager.serverInfo.value
        val sessionExpired = authManager.sessionExpired.value

        // Hide watermark when session expired
        if (sessionExpired || serverInfo == null) {
            contentBinding.tvWatermarkMessage.visibility = View.GONE
            return
        }

        val message = when {
            // Enterprise + Personal License
            serverInfo.build == "enterprise" && serverInfo.enterpriseLicenseType?.lowercase() == "personal" -> {
                "Licensed for personal use only."
            }
            // Enterprise + Unlicensed
            serverInfo.build == "enterprise" && !serverInfo.enterpriseLicenseValid -> {
                "This server is unlicensed."
            }
            // OSS + No Supporter Key
            serverInfo.build == "oss" && !serverInfo.supporterStatusValid -> {
                "Community Edition. Consider supporting."
            }
            else -> null
        }

        if (message != null) {
            contentBinding.tvWatermarkMessage.text = message
            contentBinding.tvWatermarkMessage.visibility = View.VISIBLE
        } else {
            contentBinding.tvWatermarkMessage.visibility = View.GONE
        }
    }

    private fun showAccountManagementDialog() {
        val accounts = accountManager.accounts.values.toList()
        val currentUserId = accountManager.activeUserId

        // Create array of account display names for the dialog
        val accountDisplayNames = accounts.map { account ->
            val displayName = accountDisplayName(account)
            // Add hostname suffix if multiple accounts share the same email
            val emailCount = accounts.count { it.email == account.email }
            if (emailCount > 1 && account.email.isNotEmpty()) {
                "$displayName (${account.hostname})"
            } else {
                displayName
            }
        }.toTypedArray()
        
        // Find the currently selected account index
        val currentIndex = accounts.indexOfFirst { it.userId == currentUserId }
        val checkedItem = if (currentIndex >= 0) currentIndex else -1

        // Create and tint the icon with pangolin_primary color
        val icon = ContextCompat.getDrawable(this, R.drawable.ic_person)
        icon?.setTint(ContextCompat.getColor(this, R.color.pangolin_primary))

        MaterialAlertDialogBuilder(this)
            .setTitle("Select Account")
            .setIcon(icon)
            .setSingleChoiceItems(accountDisplayNames, checkedItem) { dialog, which ->
                val selectedUserId = accounts[which].userId
                if (selectedUserId != currentUserId) {
                    dialog.dismiss()
                    lifecycleScope.launch {
                        try {
                            authManager.switchAccount(selectedUserId)
                        } catch (e: Exception) {
                            Log.e("MainActivity", "Error switching account", e)
                            runOnUiThread {
                                MaterialAlertDialogBuilder(this@MainActivity)
                                    .setTitle("Error")
                                    .setMessage("Failed to switch account: ${e.message}")
                                    .setPositiveButton("OK", null)
                                    .show()
                            }
                        }
                    }
                } else {
                    dialog.dismiss()
                }
            }
            .setPositiveButton("Add Account") { _, _ ->
                val intent = Intent(this, LoginActivity::class.java)
                startActivity(intent)
            }
            .setNegativeButton("Logout") { _, _ ->
                showLogoutConfirmation()
            }
            .setNeutralButton("Cancel", null)
            .show()
    }

    private fun showLogoutConfirmation() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Logout")
            .setMessage("Are you sure you want to logout?")
            .setPositiveButton("Logout") { _, _ ->
                lifecycleScope.launch {
                    try {
                        val hasRemainingAccounts = authManager.logout()
                        if (!hasRemainingAccounts) {
                            // No more accounts, navigate to LoginActivity
                            val intent = Intent(this@MainActivity, LoginActivity::class.java)
                            startActivity(intent)
                            finish()
                        }
                    } catch (e: Exception) {
                        Log.e("MainActivity", "Error during logout", e)
                        Toast.makeText(
                            this@MainActivity,
                            e.message ?: "Logout failed",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showOrganizationPickerDialog() {
        val organizations = authManager.organizations.value
        val currentOrgId = authManager.currentOrg.value?.orgId

        if (organizations.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("No Organizations")
                .setMessage("You don't have access to any organizations.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        // Create array of organization names for the dialog
        val organizationNames = organizations.map { it.name }.toTypedArray()
        
        // Find the currently selected organization index
        val currentIndex = organizations.indexOfFirst { it.orgId == currentOrgId }
        val checkedItem = if (currentIndex >= 0) currentIndex else -1

        // Create and tint the icon with pangolin_primary color
        val icon = ContextCompat.getDrawable(this, R.drawable.ic_business)
        icon?.setTint(ContextCompat.getColor(this, R.color.pangolin_primary))

        MaterialAlertDialogBuilder(this)
            .setTitle("Select Organization")
            .setIcon(icon)
            .setSingleChoiceItems(organizationNames, checkedItem) { dialog, which ->
                val selectedOrg = organizations[which]
                if (selectedOrg.orgId != currentOrgId) {
                    Log.i("MainActivity", "=== UI: User selected org ${selectedOrg.name} (${selectedOrg.orgId}) ===")
                    Log.i("MainActivity", "Previous org was: $currentOrgId")
                    lifecycleScope.launch {
                        try {
                            authManager.selectOrganization(selectedOrg)
                            Log.i("MainActivity", "=== UI: Org switch completed successfully ===")
                            // Log the account state after switch
                            val activeAccount = accountManager.activeAccount
                            Log.i("MainActivity", "Active account after switch: userId=${activeAccount?.userId}, orgId=${activeAccount?.orgId}")
                        } catch (e: Exception) {
                            Log.e("MainActivity", "Error switching organization", e)
                            runOnUiThread {
                                MaterialAlertDialogBuilder(this@MainActivity)
                                    .setTitle("Error")
                                    .setMessage("Failed to switch organization: ${e.message}")
                                    .setPositiveButton("OK", null)
                                    .show()
                            }
                        }
                    }
                } else {
                    Log.i("MainActivity", "=== UI: User selected same org, no change needed ===")
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showExitNodePickerDialog() {
        val state = tunnelManager.exitNodeState.value
        val nodes = state.nodes
        if (nodes.isEmpty()) return

        if (state.locked) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Exit Node Locked")
                .setMessage("The exit node is set by your organization and can't be changed.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        // Switching mid-connect would miss the tunnel that is still coming up
        val tunnelState = tunnelManager.tunnelState.value
        if (tunnelState.isServiceRunning && !(tunnelState.isSocketConnected && tunnelState.isRegistered)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Please Wait")
                .setMessage("Wait for the connection to finish before changing the exit node.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        // "None" first, then each exit node by name
        val names = (listOf<CharSequence>("None") + nodes.map { it.name }).toTypedArray()
        val activeIndex = nodes.indexOfFirst { it.siteResourceId == state.activeId }
        val checkedItem = if (activeIndex >= 0) activeIndex + 1 else 0

        val icon = ContextCompat.getDrawable(this, R.drawable.ic_public)
        icon?.setTint(ContextCompat.getColor(this, R.color.pangolin_primary))

        MaterialAlertDialogBuilder(this)
            .setTitle("Route All Traffic Through")
            .setIcon(icon)
            .setSingleChoiceItems(names, checkedItem) { dialog, which ->
                if (which != checkedItem) {
                    lifecycleScope.launch {
                        val error = if (which == 0) {
                            tunnelManager.disableExitNode()
                        } else {
                            tunnelManager.selectExitNode(nodes[which - 1])
                        }
                        if (error != null) {
                            MaterialAlertDialogBuilder(this@MainActivity)
                                .setTitle("Exit Node Failed")
                                .setMessage(error)
                                .setPositiveButton("OK", null)
                                .show()
                        }
                    }
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        // Without its listener: a recreated activity shows the failed checks again.
        devicePostureDialog?.apply {
            setOnDismissListener(null)
            dismiss()
        }
        super.onDestroy()
    }

    override fun getSelectedNavItemId(): Int {
        return R.id.nav_main
    }

    private fun connectTunnel() {
        Log.i("MainActivity", "=== UI: connectTunnel() called ===")
        
        // Don't allow connection when session is expired
        if (authManager.sessionExpired.value) {
            Log.w("MainActivity", "Cannot connect - session expired")
            return
        }
        
        val activeAccount = accountManager.activeAccount
        Log.i("MainActivity", "Active account before connect: userId=${activeAccount?.userId}, orgId=${activeAccount?.orgId}")
        
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            requestNotificationPermissionAndConnect()
        }
    }

    private fun requestNotificationPermissionAndConnect() {
        if (configManager.config.value.persistentVpnNotification &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            checkBatteryOptimizationAndConnect()
        }
    }

    /**
     * Check if the app is exempt from battery optimizations and prompt if not.
     * This helps ensure the VPN stays connected in the background.
     */
    private fun checkBatteryOptimizationAndConnect() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                // Show dialog explaining why we need this permission
                MaterialAlertDialogBuilder(this)
                    .setTitle("Battery Optimization")
                    .setMessage("To keep the VPN connected reliably in the background, please disable battery optimization for this app. This prevents the system from interrupting the connection when the screen is off.")
                    .setPositiveButton("Allow") { _, _ ->
                        requestBatteryOptimizationExemption()
                    }
                    .setNegativeButton("Skip") { _, _ ->
                        // User chose to skip, connect anyway
                        Log.w("MainActivity", "User skipped battery optimization exemption")
                        lifecycleScope.launch {
                            tunnelManager.connect()
                        }
                    }
                    .setCancelable(false)
                    .show()
            } else {
                // Already exempt, proceed with connection
                lifecycleScope.launch {
                    tunnelManager.connect()
                }
            }
        } else {
            // Pre-Marshmallow, no battery optimization concerns
            lifecycleScope.launch {
                tunnelManager.connect()
            }
        }
    }

    /**
     * Request exemption from battery optimizations using the system dialog.
     */
    @android.annotation.SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            batteryOptimizationLauncher.launch(intent)
        }
    }

    private fun updateTunnelState(newState: TunnelState) {
        runOnUiThread {
            // Determine the status text based on the connection state
            val statusText = when {
                newState.errorMessage != null -> "Error"
                newState.isFullyConnected -> "Connected"
                newState.isRegistered -> "Registering"
                newState.isSocketConnected && !newState.isRegistered -> "Registering"
                newState.isServiceRunning && !newState.isSocketConnected -> "Registering"
                newState.isConnecting -> "Registering"
                else -> "Disconnected"
            }
            
            // Update status text
            contentBinding.tvStatus.text = statusText

            // Update status dot drawable based on connection state
            val dotDrawable = when {
                newState.errorMessage != null -> R.drawable.status_dot_red
                newState.isFullyConnected -> R.drawable.status_dot_green
                newState.isRegistered -> R.drawable.status_dot_orange
                newState.isSocketConnected && !newState.isRegistered -> R.drawable.status_dot_orange
                newState.isServiceRunning && !newState.isSocketConnected -> R.drawable.status_dot_orange
                newState.isConnecting -> R.drawable.status_dot_orange
                else -> R.drawable.status_dot_gray
            }
            
            contentBinding.statusDot.setBackgroundResource(dotDrawable)

            // Update error message
            if (newState.errorMessage != null) {
                contentBinding.tvError.text = "Error: ${newState.errorMessage}"
                contentBinding.tvError.visibility = View.VISIBLE
            } else {
                contentBinding.tvError.visibility = View.GONE
            }

            // Update progress indicator - show when connecting or when service is up but not fully registered
            val showProgress = newState.isConnecting || (newState.isServiceRunning && !newState.isFullyConnected)
            contentBinding.progressIndicator.visibility =
                if (showProgress) View.VISIBLE else View.GONE

            // Show/hide status details card - only show when connected
            contentBinding.statusDetailsCard.visibility = 
                if (newState.isFullyConnected || newState.isRegistered) View.VISIBLE else View.GONE

            // Update toggle switch state
            // Enable switch only if we can perform an action and session is not expired.
            // Always allow disabling the VPN even if the server is down.
            // Only allow enabling if the server is also up.
            val sessionExpired = authManager.sessionExpired.value
            val isServerDown = authManager.isServerDown.value
            contentBinding.toggleConnect.isEnabled = !sessionExpired &&
                (newState.canDisable || (newState.canEnable && !isServerDown))
            
            // Update toggle state without triggering listener
            contentBinding.toggleConnect.setOnCheckedChangeListener(null)
            contentBinding.toggleConnect.isChecked = newState.isServiceRunning || newState.isConnecting
            contentBinding.toggleConnect.setOnCheckedChangeListener { _, isChecked ->
                lifecycleScope.launch {
                    val currentState = tunnelManager.tunnelState.value
                    if (isChecked && currentState.canEnable) {
                        connectTunnel()
                    } else if (!isChecked && currentState.canDisable) {
                        disconnectTunnelFromUi()
                    } else {
                        // Revert toggle if action not allowed
                        contentBinding.toggleConnect.setOnCheckedChangeListener(null)
                        contentBinding.toggleConnect.isChecked = !isChecked
                        // Re-attach listener after revert
                        contentBinding.toggleConnect.setOnCheckedChangeListener { _, checked ->
                            lifecycleScope.launch {
                                val state = tunnelManager.tunnelState.value
                                if (checked && state.canEnable) {
                                    connectTunnel()
                                } else if (!checked && state.canDisable) {
                                    disconnectTunnelFromUi()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun disconnectTunnelFromUi() {
        if (runtime.disconnectFromUser()) return
        Toast.makeText(
            this,
            R.string.disable_always_on_before_disconnect,
            Toast.LENGTH_LONG,
        ).show()
        updateTunnelState(tunnelManager.tunnelState.value)
    }
}
