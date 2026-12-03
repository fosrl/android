package net.pangolin.Pangolin.ui

import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.view.setPadding
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.divider.MaterialDivider
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import net.pangolin.Pangolin.R
import net.pangolin.Pangolin.ResourcesActivity
import net.pangolin.Pangolin.databinding.FragmentResourceDetailBinding
import net.pangolin.Pangolin.databinding.ItemResourceSiteBinding
import net.pangolin.Pangolin.util.LauncherResource
import net.pangolin.Pangolin.util.LauncherSiteInfo
import net.pangolin.Pangolin.util.PrivateResourceMode
import net.pangolin.Pangolin.util.TunnelState

/**
 * Everything about one private resource: what it is, how to reach it, and the sites that serve
 * it. Same sections as the iOS details screen.
 */
class ResourceDetailFragment : Fragment() {

    private var _binding: FragmentResourceDetailBinding? = null
    private val binding get() = _binding!!
    private val resourcesActivity get() = requireActivity() as ResourcesActivity

    /** The value last copied, so its button can say "Copied" briefly. */
    private var copiedValue: String? = null
    private var copiedJob: Job? = null
    private var lastTunnel: TunnelState? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentResourceDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val viewModel = resourcesActivity.viewModel
        val resource = viewModel.selectedResource ?: run {
            parentFragmentManager.popBackStack()
            return
        }
        val tunnelManager = viewModel.tunnelManager
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(tunnelManager.tunnelState, tunnelManager.exitNodeState) { tunnel, _ -> tunnel }
                    .collect { tunnel ->
                        lastTunnel = tunnel
                        render(resource, tunnel)
                    }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun render(resource: LauncherResource, tunnel: TunnelState) {
        val sections = binding.sections
        sections.removeAllViews()

        // Reaching the resource needs the tunnel. Exit nodes don't: choosing one applies on the
        // next connect.
        if (!resource.isExitNode && !tunnel.isServiceRunning && !tunnel.isConnecting) {
            sections.addView(card(connectNotice()))
        }

        val info = mutableListOf<View>(
            labeledRow(getString(R.string.resources_type), PrivateResourceMode.label(resource.mode))
        )
        resource.displayAddress?.let { info += labeledRow(getString(R.string.resources_address), it, selectable = true) }
        if (resource.labels.isNotEmpty()) {
            info += labeledRow(getString(R.string.resources_labels), resource.labels.joinToString(", ") { it.name })
        }
        sections.addView(card(*info.toTypedArray()))

        actionRows(resource, tunnel).takeIf { it.isNotEmpty() }?.let { rows ->
            sections.addView(card(*rows.toTypedArray()))
            if (resource.isExitNode && resourcesActivity.viewModel.tunnelManager.exitNodeState.value.locked) {
                sections.addView(footer(getString(R.string.resources_exit_node_locked)))
            }
        }

        sections.addView(header(resource.sitesSummary))
        sections.addView(card(*siteRows(resource).toTypedArray()))
    }

    private fun connectNotice(): View {
        val context = requireContext()
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16))
            addView(TextView(context).apply {
                text = getString(R.string.resources_connect_notice)
                textAppearance(com.google.android.material.R.attr.textAppearanceBodyLarge)
                setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            })
            addView(MaterialButton(context).apply {
                text = getString(R.string.resources_connect)
                setOnClickListener { resourcesActivity.connect() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            })
        }
    }

    private fun actionRows(resource: LauncherResource, tunnel: TunnelState): List<View> {
        val activity = resourcesActivity
        val rows = mutableListOf<View>()
        if (resource.isExitNode && resource.siteResourceId != null) {
            val active = activity.isActiveExitNode(resource)
            rows += actionRow(
                if (active) getString(R.string.resources_stop_exit_node) else getString(R.string.resources_use_exit_node),
                R.drawable.ic_mode_gateway,
                checked = active,
                enabled = activity.canChangeExitNode(tunnel)
            ) { activity.toggleExitNode(resource) }
        }
        resource.browserUrl?.let { url ->
            rows += actionRow(getString(R.string.resources_open_in_browser), R.drawable.ic_open_in_new) {
                activity.openInBrowser(url)
            }
        }
        resource.sshCommand?.let { command ->
            rows += copyRow(getString(R.string.resources_copy_ssh), R.drawable.ic_mode_ssh, command, resource)
        }
        if (resource.accessCopyValue.isNotEmpty()) {
            rows += copyRow(getString(R.string.resources_copy_address), R.drawable.ic_content_copy, resource.accessCopyValue, resource)
        }
        return rows
    }

    /** Copies [value], then says "Copied" for a moment instead of a toast. */
    private fun copyRow(title: String, @DrawableRes icon: Int, value: String, resource: LauncherResource): View {
        val copied = copiedValue == value
        return actionRow(
            if (copied) getString(R.string.resources_copied) else title,
            if (copied) R.drawable.ic_check else icon
        ) {
            resourcesActivity.copyToClipboard(title, value, confirm = false)
            copiedValue = value
            copiedJob?.cancel()
            copiedJob = viewLifecycleOwner.lifecycleScope.launch {
                lastTunnel?.let { render(resource, it) }
                delay(2000)
                if (copiedValue == value) {
                    copiedValue = null
                    lastTunnel?.let { render(resource, it) }
                }
            }
        }
    }

    private fun siteRows(resource: LauncherResource): List<View> {
        val sites = resource.sitesForDisplay
        if (sites.isEmpty()) return listOf(plainRow(getString(R.string.resources_no_sites)))
        val rows = sites.take(MAX_LISTED_SITES).map { siteRow(it) }.toMutableList<View>()
        if (sites.size > MAX_LISTED_SITES) {
            rows += actionRow(getString(R.string.resources_show_all_sites, sites.size), null, chevron = true) {
                resourcesActivity.showAllSites()
            }
        }
        return rows
    }

    private fun siteRow(site: LauncherSiteInfo): View {
        val row = ItemResourceSiteBinding.inflate(layoutInflater, binding.sections, false)
        bindSite(row, site)
        return row.root
    }

    // MARK: - Building blocks

    /** A rounded section, with dividers between its rows, like the Settings cards. */
    private fun card(vararg rows: View): View {
        val context = requireContext()
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        rows.forEachIndexed { index, row ->
            if (index > 0) content.addView(MaterialDivider(context).apply { dividerInsetStart = dp(16) })
            content.addView(row)
        }
        return MaterialCardView(context).apply {
            cardElevation = 0f
            radius = dp(12).toFloat()
            strokeWidth = 0
            setCardBackgroundColor(color(com.google.android.material.R.attr.colorSurfaceVariant))
            addView(content)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(16), dp(8), dp(16), dp(8))
            }
        }
    }

    private fun header(text: String) = TextView(requireContext()).apply {
        this.text = text
        textAppearance(com.google.android.material.R.attr.textAppearanceLabelLarge)
        setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
        setPadding(dp(32), dp(16), dp(32), 0)
    }

    private fun footer(text: String) = TextView(requireContext()).apply {
        this.text = text
        textAppearance(com.google.android.material.R.attr.textAppearanceBodySmall)
        setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
        setPadding(dp(32), 0, dp(32), dp(8))
    }

    /** "Label        value", like iOS's LabeledContent. */
    private fun labeledRow(label: String, value: String, selectable: Boolean = false): View {
        val context = requireContext()
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(TextView(context).apply {
                text = label
                textAppearance(com.google.android.material.R.attr.textAppearanceBodyLarge)
            })
            addView(TextView(context).apply {
                text = value
                gravity = Gravity.END
                textAppearance(com.google.android.material.R.attr.textAppearanceBodyLarge)
                setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                setTextIsSelectable(selectable)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(16) })
        }
    }

    private fun plainRow(text: String) = TextView(requireContext()).apply {
        this.text = text
        minimumHeight = dp(48)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(8), dp(16), dp(8))
        textAppearance(com.google.android.material.R.attr.textAppearanceBodyLarge)
        setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
    }

    /** A tappable row: icon, title, and a check or chevron at the end. */
    private fun actionRow(
        title: String,
        @DrawableRes icon: Int?,
        checked: Boolean = false,
        enabled: Boolean = true,
        chevron: Boolean = false,
        onClick: () -> Unit
    ): View {
        val context = requireContext()
        val primary = ContextCompat.getColor(context, R.color.pangolin_primary)
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.4f
            background = drawable(android.R.attr.selectableItemBackground)
            if (enabled) setOnClickListener { onClick() }
            if (icon != null) {
                addView(ImageView(context).apply {
                    setImageResource(icon)
                    setColorFilter(primary)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
            }
            addView(TextView(context).apply {
                text = title
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textAppearance(com.google.android.material.R.attr.textAppearanceBodyLarge)
                setTextColor(primary)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val trailing = when {
                checked -> R.drawable.ic_check
                chevron -> R.drawable.ic_chevron_right
                else -> null
            }
            if (trailing != null) {
                addView(ImageView(context).apply {
                    setImageResource(trailing)
                    setColorFilter(if (checked) primary else color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(20), dp(20)))
            }
            if (checked) contentDescription = "$title, selected"
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    /** Applies the theme's text appearance [attr], e.g. textAppearanceBodyLarge. */
    private fun TextView.textAppearance(@AttrRes attr: Int) {
        val value = TypedValue()
        if (context.theme.resolveAttribute(attr, value, true) && value.resourceId != 0) {
            TextViewCompat.setTextAppearance(this, value.resourceId)
        }
    }

    private fun color(@AttrRes attr: Int): Int {
        val value = TypedValue()
        requireContext().theme.resolveAttribute(attr, value, true)
        return if (value.resourceId != 0) ContextCompat.getColor(requireContext(), value.resourceId) else value.data
    }

    private fun drawable(@AttrRes attr: Int) = TypedValue().let { value ->
        requireContext().theme.resolveAttribute(attr, value, true)
        ContextCompat.getDrawable(requireContext(), value.resourceId)
    }

    companion object {
        /** A resource can sit on thousands of sites; the rest are one tap away. */
        const val MAX_LISTED_SITES = 10

        /** Shows a site's name, with a green dot when it's online. */
        fun bindSite(row: ItemResourceSiteBinding, site: LauncherSiteInfo) {
            val online = site.online == true
            row.name.text = site.name
            row.dot.setBackgroundResource(if (online) R.drawable.status_dot_green else R.drawable.status_dot_gray)
            row.root.contentDescription = row.root.context.getString(
                if (online) R.string.resources_online else R.string.resources_offline
            ).let { "${site.name}, $it" }
        }
    }
}
