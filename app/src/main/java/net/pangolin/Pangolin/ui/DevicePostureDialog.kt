package net.pangolin.Pangolin.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import androidx.appcompat.app.AlertDialog
import androidx.core.text.inSpans
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import net.pangolin.Pangolin.util.PostureCheck

/**
 * Shown when the organization refuses this device because of its security settings: what it
 * doesn't meet, how to fix it, and a button to try again.
 */
object DevicePostureDialog {
    fun show(
        context: Context,
        checks: List<PostureCheck>,
        onRetry: () -> Unit,
        onDismiss: () -> Unit
    ): AlertDialog {
        val message = SpannableStringBuilder(
            "It doesn't meet your organization's security requirements. Fix the following, then try again."
        )
        for (check in checks) {
            message.append("\n\n")
            message.inSpans(StyleSpan(Typeface.BOLD)) { append(check.label) }
            message.append("\n").append(check.message)
        }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle("This device can't connect yet")
            .setMessage(message)
            .setPositiveButton("Check again and connect") { _, _ -> onRetry() }
            .setNegativeButton("Close", null)
            .setOnDismissListener { onDismiss() }
        settingsActions(checks)?.let { actions ->
            builder.setNeutralButton("Open settings") { _, _ -> openFirst(context, actions) }
        }
        return builder.show()
    }

    /** Settings screens that fix the first check that has one, best first. */
    private fun settingsActions(checks: List<PostureCheck>): List<String>? = checks.firstNotNullOfOrNull {
        when (it.id) {
            "osVersion" -> listOf("android.settings.SYSTEM_UPDATE_SETTINGS", Settings.ACTION_SETTINGS)
            "diskEncrypted" -> listOf(Settings.ACTION_SECURITY_SETTINGS, Settings.ACTION_SETTINGS)
            else -> null
        }
    }

    private fun openFirst(context: Context, actions: List<String>) {
        for (action in actions) {
            try {
                context.startActivity(Intent(action))
                return
            } catch (_: ActivityNotFoundException) {
                // Not every device has every screen.
            } catch (_: SecurityException) {
                // Some keep the system update screen to themselves.
            }
        }
    }
}
