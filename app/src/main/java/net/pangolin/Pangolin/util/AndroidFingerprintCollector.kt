package net.pangolin.Pangolin.util

import android.app.admin.DevicePolicyManager
import android.util.Log
import android.content.Context
import android.content.pm.PackageManager
import androidx.biometric.BiometricManager
import android.os.Build
import net.pangolin.Pangolin.util.Fingerprint
import net.pangolin.Pangolin.util.Postures
import java.security.MessageDigest
import java.util.UUID
import android.provider.Settings
import java.io.File
import androidx.core.content.edit

class AndroidFingerprintCollector(
    private val context: Context
) {
    fun gatherFingerprintInfo(): Fingerprint {
        val arch = System.getProperty("os.arch") ?: "unknown"
        val model = Build.MODEL ?: "unknown"

        return Fingerprint(
            username = "",
            // hostname = Build.DEVICE ?: "",
            hostname = "",
            platform = "android",
            osVersion = Build.VERSION.RELEASE ?: "",
            kernelVersion = getKernelVersion(),
            arch = arch,
            deviceModel = model,
            serialNumber = "",
            platformFingerprint = computePlatformFingerprint()
        )
    }

    fun gatherPostureChecks(): Postures {
        return Postures(
            autoUpdatesEnabled = isAutoUpdateEnabled(context),
            biometricsEnabled = isBiometricsAvailable(), // this is only for if you can use bio in the app - not on the system lock screen
            diskEncrypted = isDiskEncrypted(), // file based encryption is always on for modern Android versions
            // Android has no system firewall to report.
            tpmAvailable = hasStrongBox() // StrongBox is the closest equivalent to TPM on Android
        )
    }

    private fun getKernelVersion(): String {
        return try {
            File("/proc/version").readText().trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun isBiometricsAvailable(): Boolean {
        val manager = BiometricManager.from(context)
        return manager.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        ) == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun isDiskEncrypted(): Boolean? {
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return null
        return when (manager.storageEncryptionStatus) {
            // ACTIVE_DEFAULT_KEY isn't counted: without a screen lock, nothing protects the key.
            DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE,
            DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE_PER_USER -> true
            else -> false
        }
    }

    private fun hasStrongBox(): Boolean {
        return context.packageManager
            .hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
    }

    /** Null when the device doesn't have any of these settings, which most don't. */
    private fun isAutoUpdateEnabled(context: Context): Boolean? {
        val resolver = context.contentResolver
        fun read(key: String): Int? =
            runCatching { Settings.Global.getInt(resolver, key) }.getOrNull()

        val enabled = read("auto_update_system") ?: read("auto_update")
        if (enabled != null) return enabled == 1
        // This one is 1 when automatic updates are turned off.
        return read("ota_disable_automatic_update")?.let { it != 1 }
    }

    private fun getOrCreatePersistentId(): String {
        val prefs = context.getSharedPreferences("fingerprint", Context.MODE_PRIVATE)
        
        // First, check if we already have a stored ID (preserves existing fingerprints)
        prefs.getString("device_id", null)?.let { 
            Log.d(TAG, "Using existing stored device ID")
            return it 
        }
        
        // If not, try to get ANDROID_ID (persists across uninstall/reinstall)
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        )
        Log.d(TAG, "ANDROID_ID available: ${!androidId.isNullOrEmpty()}")
        
        // Use ANDROID_ID if available, otherwise generate a UUID
        val persistentId = if (!androidId.isNullOrEmpty()) {
            Log.d(TAG, "Using ANDROID_ID as persistent ID")
            androidId
        } else {
            Log.d(TAG, "ANDROID_ID unavailable, generating new UUID")
            UUID.randomUUID().toString()
        }
        
        // Store the ID for future use
        Log.d(TAG, "Storing persistent ID in SharedPreferences")
        prefs.edit { putString("device_id", persistentId) }
        return persistentId
    }

    companion object {
        private const val TAG = "AndroidFingerprintCollector"
    }

    fun computePlatformFingerprint(persistentId: String = getOrCreatePersistentId()): String {
        val raw = "android|$persistentId"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray())

        return digest.joinToString("") { "%02x".format(it) }
    }
}
