package net.pangolin.Pangolin.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import net.pangolin.Pangolin.R
import net.pangolin.Pangolin.ResourcesActivity
import net.pangolin.Pangolin.ResourcesUnavailableReason
import net.pangolin.Pangolin.databinding.FragmentResourcesListBinding
import net.pangolin.Pangolin.databinding.ItemResourceBinding
import net.pangolin.Pangolin.util.LauncherResource
import net.pangolin.Pangolin.util.PrivateResourcesState

/** The Resources list: a search field over the resources, paged in as the list scrolls. */
class ResourcesListFragment : Fragment() {

    private var _binding: FragmentResourcesListBinding? = null
    private val binding get() = _binding!!
    private val resourcesActivity get() = requireActivity() as ResourcesActivity
    private val viewModel get() = resourcesActivity.viewModel
    private val adapter = ResourceAdapter()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentResourcesListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val model = viewModel.model
        val layoutManager = LinearLayoutManager(requireContext())
        binding.list.layoutManager = layoutManager
        binding.list.adapter = adapter
        binding.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = loadMoreIfNeeded()
        })

        // Restore the search before listening, so restoring it doesn't search again.
        binding.search.setText(model.state.value.query)
        binding.search.doAfterTextChanged { model.setQuery(it?.toString().orEmpty()) }

        binding.swipeRefresh.setColorSchemeResources(R.color.pangolin_primary)
        binding.swipeRefresh.setOnRefreshListener {
            model.refresh { _binding?.swipeRefresh?.isRefreshing = false }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    model.state,
                    viewModel.unavailableReason,
                    viewModel.tunnelManager.exitNodeState
                ) { state, reason, exitNodes -> Triple(state, reason, exitNodes.activeId) }
                    .collect { (state, reason, activeExitNodeId) -> render(state, reason, activeExitNodeId) }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun render(state: PrivateResourcesState, unavailable: ResourcesUnavailableReason?, activeExitNodeId: Int?) {
        val reason = unavailable ?: if (state.isUnsupported) ResourcesUnavailableReason.UNSUPPORTED else null
        // Nothing can be listed: show why, without the search field.
        binding.searchLayout.isVisible = reason == null
        binding.swipeRefresh.isVisible = reason == null
        if (reason != null) {
            binding.progress.isVisible = false
            showEmpty(reasonIcon(reason), reasonTitle(reason), reasonMessage(reason))
            adapter.submitList(emptyList())
            return
        }

        val rows = state.resources.map { ResourceRow(it, it.isExitNode && it.siteResourceId == activeExitNodeId) }
        adapter.submitList(if (state.isLoadingMore) rows + LoadingRow else rows) {
            // A short first page may not fill the screen, so nothing scrolls to load the next.
            _binding?.list?.post { loadMoreIfNeeded() }
        }

        val empty = state.resources.isEmpty()
        val loading = empty && (state.isLoading || state.loadedQuery == null)
        // Pulling down shows its own spinner.
        binding.progress.isVisible = loading && !binding.swipeRefresh.isRefreshing
        when {
            !empty || loading -> binding.empty.root.isVisible = false
            state.errorMessage != null -> showEmpty(
                R.drawable.ic_error,
                getString(R.string.resources_error_title),
                state.errorMessage,
                getString(R.string.resources_try_again)
            ) { viewModel.model.refresh() }
            !state.loadedQuery.isNullOrEmpty() -> showEmpty(
                R.drawable.ic_search,
                getString(R.string.resources_no_results_title),
                getString(R.string.resources_no_results, state.loadedQuery)
            )
            else -> showEmpty(
                R.drawable.ic_resources,
                getString(R.string.resources_empty_title),
                getString(R.string.resources_empty)
            )
        }
    }

    private fun showEmpty(
        icon: Int,
        title: String,
        message: String,
        buttonTitle: String? = null,
        onButton: (() -> Unit)? = null
    ) {
        with(binding.empty) {
            root.isVisible = true
            emptyIcon.setImageResource(icon)
            emptyTitle.text = title
            emptyMessage.text = message
            emptyButton.isVisible = buttonTitle != null
            emptyButton.text = buttonTitle
            emptyButton.setOnClickListener { onButton?.invoke() }
        }
    }

    private fun reasonIcon(reason: ResourcesUnavailableReason) = when (reason) {
        ResourcesUnavailableReason.NOT_LOGGED_IN -> R.drawable.ic_person
        ResourcesUnavailableReason.NO_ORGANIZATION -> R.drawable.ic_business
        ResourcesUnavailableReason.SERVER_DOWN -> R.drawable.ic_cloud_off
        ResourcesUnavailableReason.UNSUPPORTED -> R.drawable.ic_resources
    }

    private fun reasonTitle(reason: ResourcesUnavailableReason) = getString(
        when (reason) {
            ResourcesUnavailableReason.NOT_LOGGED_IN -> R.string.resources_not_logged_in_title
            ResourcesUnavailableReason.NO_ORGANIZATION -> R.string.resources_no_org_title
            ResourcesUnavailableReason.SERVER_DOWN -> R.string.resources_server_down_title
            ResourcesUnavailableReason.UNSUPPORTED -> R.string.resources_unsupported_title
        }
    )

    private fun reasonMessage(reason: ResourcesUnavailableReason) = getString(
        when (reason) {
            ResourcesUnavailableReason.NOT_LOGGED_IN -> R.string.resources_not_logged_in
            ResourcesUnavailableReason.NO_ORGANIZATION -> R.string.resources_no_org
            ResourcesUnavailableReason.SERVER_DOWN -> R.string.resources_server_down
            ResourcesUnavailableReason.UNSUPPORTED -> R.string.resources_unsupported
        }
    )

    /** Fetches the next page once the rows near the end come into view. */
    private fun loadMoreIfNeeded() {
        val layoutManager = _binding?.list?.layoutManager as? LinearLayoutManager ?: return
        val last = layoutManager.findLastVisibleItemPosition()
        if (last != RecyclerView.NO_POSITION) viewModel.model.loadMoreIfNeeded(last)
    }

    /** The long-press menu on a resource row. */
    private fun showQuickActions(anchor: View, resource: LauncherResource) {
        val browserUrl = resource.browserUrl
        val sshCommand = resource.sshCommand
        if (browserUrl == null && sshCommand == null && resource.accessCopyValue.isEmpty()) return

        val popup = PopupMenu(requireContext(), anchor)
        if (browserUrl != null) popup.menu.add(Menu.NONE, ACTION_OPEN, Menu.NONE, R.string.resources_open_in_browser)
        if (sshCommand != null) popup.menu.add(Menu.NONE, ACTION_COPY_SSH, Menu.NONE, R.string.resources_copy_ssh)
        if (resource.accessCopyValue.isNotEmpty()) {
            popup.menu.add(Menu.NONE, ACTION_COPY_ADDRESS, Menu.NONE, R.string.resources_copy_address)
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                ACTION_OPEN -> browserUrl?.let { resourcesActivity.openInBrowser(it) }
                ACTION_COPY_SSH -> sshCommand?.let { resourcesActivity.copyToClipboard("SSH command", it) }
                ACTION_COPY_ADDRESS -> resourcesActivity.copyToClipboard("Address", resource.accessCopyValue)
            }
            true
        }
        popup.show()
    }

    // MARK: - List

    private sealed interface Row
    private data class ResourceRow(val resource: LauncherResource, val inUse: Boolean) : Row
    private object LoadingRow : Row

    private inner class ResourceAdapter : ListAdapter<Row, RecyclerView.ViewHolder>(RowDiff) {
        override fun getItemViewType(position: Int) =
            if (getItem(position) is LoadingRow) VIEW_LOADING else VIEW_RESOURCE

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == VIEW_LOADING) {
                object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_resource_loading, parent, false)) {}
            } else {
                ResourceViewHolder(ItemResourceBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = getItem(position) as? ResourceRow ?: return
            val resource = row.resource
            with((holder as ResourceViewHolder).binding) {
                icon.setImageResource(modeIcon(resource.mode))
                name.text = resource.name
                address.text = resource.displayAddress
                address.isVisible = resource.displayAddress != null
                inUse.isVisible = row.inUse
                root.setOnClickListener { resourcesActivity.showDetails(resource) }
                root.setOnLongClickListener {
                    showQuickActions(it, resource)
                    true
                }
            }
        }
    }

    private class ResourceViewHolder(val binding: ItemResourceBinding) : RecyclerView.ViewHolder(binding.root)

    private object RowDiff : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(oldItem: Row, newItem: Row) = when {
            oldItem is ResourceRow && newItem is ResourceRow -> oldItem.resource.id == newItem.resource.id
            else -> oldItem === newItem
        }

        override fun areContentsTheSame(oldItem: Row, newItem: Row) = oldItem == newItem
    }

    companion object {
        private const val VIEW_RESOURCE = 0
        private const val VIEW_LOADING = 1
        private const val ACTION_OPEN = 1
        private const val ACTION_COPY_SSH = 2
        private const val ACTION_COPY_ADDRESS = 3

        /** The icon for a resource mode, like the iOS app's symbols. */
        fun modeIcon(mode: String) = when (mode) {
            "host" -> R.drawable.ic_mode_host
            "cidr" -> R.drawable.ic_mode_cidr
            "http" -> R.drawable.ic_public
            "ssh" -> R.drawable.ic_mode_ssh
            "inference" -> R.drawable.ic_mode_inference
            "gateway" -> R.drawable.ic_mode_gateway
            else -> R.drawable.ic_mode_other
        }
    }
}
