package net.pangolin.Pangolin

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.viewModels
import androidx.fragment.app.Fragment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import net.pangolin.Pangolin.databinding.ActivityResourcesBinding
import net.pangolin.Pangolin.ui.ResourceDetailFragment
import net.pangolin.Pangolin.ui.ResourceSitesFragment
import net.pangolin.Pangolin.ui.ResourcesListFragment
import net.pangolin.Pangolin.util.LauncherResource
import net.pangolin.Pangolin.util.PrivateResourcesModel
import net.pangolin.Pangolin.util.TunnelState

/** Why the Resources screen can't list anything. */
enum class ResourcesUnavailableReason {
    NOT_LOGGED_IN,
    NO_ORGANIZATION,
    SERVER_DOWN,
    UNSUPPORTED
}

/**
 * Holds the resources list for the screen and the fragments within it, so a rotation keeps the
 * search and loaded rows.
 */
class ResourcesViewModel(application: Application) : AndroidViewModel(application) {
    private val runtime = (application as PangolinApplication).runtime
    val authManager = runtime.authManager
    val tunnelManager = runtime.tunnelManager

    val model = PrivateResourcesModel(runtime.apiClient, viewModelScope) {
        // Logging in again is the fix, so show the logged-out state rather than an error.
        authManager.markSessionExpired()
    }

    /** The resource whose details are open, and so whose sites "Show All" lists. */
    var selectedResource: LauncherResource? = null

    /** The user and org whose private resources are listed, or null when none can be. */
    private data class ResourcesScope(val userId: String, val orgId: String)

    private val scope: StateFlow<ResourcesScope?> = combine(
        authManager.isAuthenticated,
        authManager.sessionExpired,
        authManager.currentOrg,
        runtime.accountManager.store.map { it.activeUserId }
    ) { authenticated, expired, org, userId ->
        if (authenticated && !expired && org != null) ResourcesScope(userId, org.orgId) else null
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Why there's nothing to list, or null when the list can load. */
    val unavailableReason: StateFlow<ResourcesUnavailableReason?> = combine(
        authManager.isAuthenticated,
        authManager.sessionExpired,
        authManager.currentOrg,
        authManager.isServerDown
    ) { authenticated, expired, org, serverDown ->
        when {
            !authenticated || expired -> ResourcesUnavailableReason.NOT_LOGGED_IN
            org == null -> ResourcesUnavailableReason.NO_ORGANIZATION
            serverDown -> ResourcesUnavailableReason.SERVER_DOWN
            else -> null
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        // A new account or org starts the list over; logging out clears it.
        viewModelScope.launch {
            scope.distinctUntilChanged().collect { load() }
        }
    }

    /** Loads the current org's resources, or reloads the current search. */
    fun load() {
        val current = scope.value
        if (current == null) model.reset() else model.load(current.orgId, current.userId)
    }
}

/**
 * The private resources the user can reach in the current org, searched and paged on the
 * server. Like the iOS Resources tab: tapping one shows its details, long-pressing offers
 * quick actions, and pulling down refreshes.
 */
class ResourcesActivity : BaseNavigationActivity() {

    private lateinit var binding: ActivityResourcesBinding
    val viewModel: ResourcesViewModel by viewModels()
    /** The view model loads on creation; later starts reload so returning shows fresh results. */
    private var hasStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityResourcesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupNavigation(binding.drawerLayout, binding.navView, binding.toolbar)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.resources_container, ResourcesListFragment())
                .commit()
        } else if (viewModel.selectedResource == null && supportFragmentManager.backStackEntryCount > 0) {
            // The app was stopped while showing a resource's details, which aren't kept.
            supportFragmentManager.popBackStack(null, androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE)
        }
        supportFragmentManager.addOnBackStackChangedListener { updateToolbar() }
        updateToolbar()

        // "Use as Exit Node" and "In Use" need the org's exit nodes and the selected one.
        lifecycleScope.launch { viewModel.tunnelManager.refreshExitNodes() }
    }

    override fun onStart() {
        super.onStart()
        if (hasStarted) viewModel.load()
        hasStarted = true
    }

    override fun getSelectedNavItemId(): Int = R.id.nav_resources

    /** Opens a resource's details. */
    fun showDetails(resource: LauncherResource) {
        viewModel.selectedResource = resource
        push(ResourceDetailFragment(), resource.name)
    }

    /** Lists every site of the open resource. */
    fun showAllSites() {
        push(ResourceSitesFragment(), getString(R.string.resources_sites_title))
    }

    private fun push(fragment: Fragment, title: String) {
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.resources_container, fragment)
            // The entry's name is the screen's title.
            .addToBackStack(title)
            .commit()
    }

    /** Titles the toolbar after the open screen, with a back arrow on details and sites. */
    private fun updateToolbar() {
        val count = supportFragmentManager.backStackEntryCount
        setShowsBackArrow(count > 0)
        supportActionBar?.title = if (count > 0) {
            supportFragmentManager.getBackStackEntryAt(count - 1).name ?: getString(R.string.resources_title)
        } else {
            getString(R.string.resources_title)
        }
    }

    // MARK: - Actions shared by the list and the details

    fun openInBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, "No app can open $url", Toast.LENGTH_SHORT).show()
        }
    }

    fun copyToClipboard(label: String, value: String, confirm: Boolean = true) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        // Android 13 and later confirm copies themselves.
        if (confirm && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, R.string.resources_copied, Toast.LENGTH_SHORT).show()
        }
    }

    /** Whether [resource] is the exit node in use. */
    fun isActiveExitNode(resource: LauncherResource): Boolean {
        val id = resource.siteResourceId ?: return false
        return resource.isExitNode && viewModel.tunnelManager.exitNodeState.value.activeId == id
    }

    /**
     * Whether the exit node can be changed right now: not while the server locks it or the
     * tunnel is still coming up, matching the exit node picker on Home.
     */
    fun canChangeExitNode(tunnel: TunnelState = viewModel.tunnelManager.tunnelState.value): Boolean {
        if (viewModel.tunnelManager.exitNodeState.value.locked) return false
        return !(tunnel.isServiceRunning && !(tunnel.isSocketConnected && tunnel.isRegistered))
    }

    /** Routes all traffic through [resource], or stops if it's already the exit node in use. */
    fun toggleExitNode(resource: LauncherResource) {
        if (!canChangeExitNode()) return
        lifecycleScope.launch {
            val tunnelManager = viewModel.tunnelManager
            val error = if (isActiveExitNode(resource)) {
                tunnelManager.disableExitNode()
            } else {
                val node = resource.exitNode(tunnelManager.exitNodeState.value.nodes) ?: return@launch
                tunnelManager.selectExitNode(node)
            }
            if (error != null) {
                MaterialAlertDialogBuilder(this@ResourcesActivity)
                    .setTitle("Exit Node Failed")
                    .setMessage(error)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    /**
     * Connects the tunnel. Android asks for VPN permission once, from Home; without it, Home
     * opens so the user can connect there.
     */
    fun connect() {
        if (VpnService.prepare(this) != null) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        lifecycleScope.launch { viewModel.tunnelManager.connect() }
    }
}
