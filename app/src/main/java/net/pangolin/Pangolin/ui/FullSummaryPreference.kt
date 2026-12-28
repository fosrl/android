package net.pangolin.Pangolin.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder

/**
 * A preference that shows its whole summary. The standard preference layout cuts summaries off
 * at 10 lines, which is too few for longer explanations on narrow screens.
 */
class FullSummaryPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : Preference(context, attrs) {
    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        (holder.findViewById(android.R.id.summary) as? TextView)?.maxLines = Int.MAX_VALUE
    }
}
