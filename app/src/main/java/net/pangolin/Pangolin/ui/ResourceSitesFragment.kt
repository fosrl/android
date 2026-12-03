package net.pangolin.Pangolin.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import net.pangolin.Pangolin.ResourcesActivity
import net.pangolin.Pangolin.R
import net.pangolin.Pangolin.databinding.FragmentResourceSitesBinding
import net.pangolin.Pangolin.databinding.ItemResourceSiteBinding
import net.pangolin.Pangolin.util.LauncherSiteInfo

/**
 * Every site serving the open resource, searchable. They're all loaded already, so search runs
 * here rather than on the server.
 */
class ResourceSitesFragment : Fragment() {

    private var _binding: FragmentResourceSitesBinding? = null
    private val binding get() = _binding!!
    private var sites: List<LauncherSiteInfo> = emptyList()
    private val adapter = SiteAdapter()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentResourceSitesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val resource = (requireActivity() as ResourcesActivity).viewModel.selectedResource ?: run {
            parentFragmentManager.popBackStack()
            return
        }
        sites = resource.sitesForDisplay
        binding.list.layoutManager = LinearLayoutManager(requireContext())
        binding.list.adapter = adapter
        binding.search.doAfterTextChanged { applyFilter() }
        applyFilter()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun applyFilter() {
        val query = binding.search.text?.toString()?.trim().orEmpty()
        val shown = if (query.isEmpty()) sites else sites.filter {
            it.name.contains(query, ignoreCase = true) || it.niceId.contains(query, ignoreCase = true)
        }
        adapter.submit(shown)
        binding.empty.isVisible = shown.isEmpty() && query.isNotEmpty()
        binding.empty.text = getString(R.string.resources_no_sites_match, query)
    }

    private class SiteAdapter : RecyclerView.Adapter<SiteViewHolder>() {
        private var items: List<LauncherSiteInfo> = emptyList()

        fun submit(newItems: List<LauncherSiteInfo>) {
            items = newItems
            @Suppress("NotifyDataSetChanged") // The whole list changes on every search keystroke
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            SiteViewHolder(ItemResourceSiteBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: SiteViewHolder, position: Int) =
            ResourceDetailFragment.bindSite(holder.binding, items[position])
    }

    private class SiteViewHolder(val binding: ItemResourceSiteBinding) : RecyclerView.ViewHolder(binding.root)
}
