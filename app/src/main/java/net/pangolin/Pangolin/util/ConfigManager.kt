package net.pangolin.Pangolin.util

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.preference.PreferenceManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class ConfigManager private constructor(private val context: Context) {
    private val tag = "ConfigManager"
    private val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<Config> = _config.asStateFlow()

    private val _orgConfigs = MutableStateFlow(loadOrgConfigs())
    val orgConfigs: StateFlow<Map<String, OrgConfig>> = _orgConfigs.asStateFlow()

    // Set by TunnelManager.refreshClientSettings.
    private val _activeOrg = MutableStateFlow<ActiveOrg?>(null)
    val activeOrg: StateFlow<ActiveOrg?> = _activeOrg.asStateFlow()

    private val preferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "overrideDns", "tunnelDns", "primaryDNSServer", "secondaryDNSServer", "mtu", "persistentVpnNotification", "exitNodeTakesPrecedence", KEY_MATCH_DOMAINS, ExcludedApplications.PREF_KEY -> {
                Log.d(tag, "Preference changed: $key, reloading config")
                _config.value = loadConfig()
            }
        }
    }
    
    init {
        prefs.registerOnSharedPreferenceChangeListener(preferenceChangeListener)
    }

    private fun loadConfig(): Config {
        return try {
            Config(
                // Must match android:defaultValue in connection_settings.xml (and olm's default):
                // the Settings screen shows aliases as enabled until the user changes it.
                dnsOverrideEnabled = prefs.getBoolean("overrideDns", true),
                dnsTunnelEnabled = prefs.getBoolean("tunnelDns", false),
                primaryDNSServer = prefs.getString("primaryDNSServer", null),
                secondaryDNSServer = prefs.getString("secondaryDNSServer", null),
                mtu = prefs.getString("mtu", null)?.toIntOrNull(),
                persistentVpnNotification = prefs.getBoolean("persistentVpnNotification", false),
                exitNodeTakesPrecedence = prefs.getBoolean("exitNodeTakesPrecedence", false),
                matchDomains = loadGlobalMatchDomains(),
                // getStringSet returns SharedPreferences' internal cached instance; copy it so Config never shares (or mutates) it
                excludedApplications = prefs.getStringSet(ExcludedApplications.PREF_KEY, null)?.toSet() ?: emptySet()
            )
        } catch (e: Exception) {
            Log.e(tag, "Error loading config: ${e.message}", e)
            Config()
        }
    }

    fun save(config: Config): Boolean {
        return try {
            prefs.edit().apply {
                putBoolean("overrideDns", config.dnsOverrideEnabled ?: true)
                putBoolean("tunnelDns", config.dnsTunnelEnabled ?: false)
                putString("primaryDNSServer", config.primaryDNSServer)
                putString("secondaryDNSServer", config.secondaryDNSServer)
                putBoolean("persistentVpnNotification", config.persistentVpnNotification)
                putBoolean("exitNodeTakesPrecedence", config.exitNodeTakesPrecedence ?: false)
                putStringSet(ExcludedApplications.PREF_KEY, config.excludedApplications)
                putGlobalMatchDomains(this, config.matchDomains)
                if (config.mtu != null) putString("mtu", config.mtu.toString()) else remove("mtu")
                apply()
            }
            _config.value = config
            true
        } catch (e: Exception) {
            Log.e(tag, "Error saving config: ${e.message}", e)
            false
        }
    }

    /**
     * Re-reads the global configuration from storage and publishes it. Callers that act on the
     * configuration (starting the tunnel, showing log status) use this instead of the
     * cached value so they never act on a stale copy.
     */
    fun reload(): Config {
        val config = loadConfig()
        _config.value = config
        return config
    }

    fun globalBoolean(key: String, defValue: Boolean): Boolean = prefs.getBoolean(key, defValue)

    fun globalString(key: String, defValue: String?): String? = prefs.getString(key, defValue)

    fun putGlobalBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    fun putGlobalString(key: String, value: String?) {
        prefs.edit().putString(key, value).apply()
    }

    /** The global match domains, stored as JSON; null if none are set. */
    private fun loadGlobalMatchDomains(): List<MatchDomain>? {
        val text = prefs.getString(KEY_MATCH_DOMAINS, null) ?: return null
        return try {
            json.decodeFromString<List<MatchDomain>>(text).ifEmpty { null }
        } catch (e: Exception) {
            Log.e(tag, "Error loading match domains: ${e.message}", e)
            null
        }
    }

    private fun putGlobalMatchDomains(editor: SharedPreferences.Editor, domains: List<MatchDomain>?) {
        if (domains.isNullOrEmpty()) {
            editor.remove(KEY_MATCH_DOMAINS)
        } else {
            editor.putString(KEY_MATCH_DOMAINS, json.encodeToString(domains))
        }
    }

    /**
     * Saves the match domains edited in Settings. Like the other connection settings, they go to
     * the active org's own settings once it has them. They also go to the org when it already has
     * a list of its own (for example one written into pangolin.json by hand), since that's the
     * list it uses.
     */
    fun setMatchDomains(domains: List<MatchDomain>): Boolean {
        val org = _activeOrg.value
        if (org != null && (isOrgMode || orgConfig(org.id)?.matchDomains != null)) {
            // An org keeps an empty list so it can match every domain when the global list has
            // entries.
            return updateActiveOrgConfig { it.copy(matchDomains = domains) }
        }
        return try {
            prefs.edit().also { putGlobalMatchDomains(it, domains) }.apply()
            _config.value = _config.value.copy(matchDomains = domains.ifEmpty { null })
            true
        } catch (e: Exception) {
            Log.e(tag, "Error saving match domains: ${e.message}", e)
            false
        }
    }

    fun setActiveOrg(org: ActiveOrg?) {
        _activeOrg.value = org
    }

    fun orgConfig(orgId: String): OrgConfig? = _orgConfigs.value[orgId]

    /**
     * The settings for orgId: server, then its section of pangolin.json, then global. The global
     * ones are re-read from storage, so what the tunnel starts with is always what the Settings
     * screen saved, even if a change notification was missed.
     */
    fun effectiveConfig(orgId: String?, server: ClientSettings?): Config {
        return effectiveConfig(reload(), orgId?.let { orgConfig(it) }, server)
    }

    /** The settings shown for and used by the active org, or the global ones without one. */
    fun activeEffectiveConfig(): Config {
        val org = _activeOrg.value
        return effectiveConfig(org?.id, org?.serverSettings)
    }

    /** Whether the active org has its own settings rather than using the ones for all orgs. */
    val isOrgMode: Boolean
        get() = _activeOrg.value?.let { orgConfig(it.id)?.hasOwnSettings } ?: false

    /**
     * Where changes on the Connection screen are saved: the active org's own settings once it
     * has them, otherwise the ones for all organizations.
     */
    val activeScope: SettingsScope
        get() = if (isOrgMode) SettingsScope.ORG else SettingsScope.GLOBAL

    /** Saves a change to the active org's section of pangolin.json. */
    fun updateActiveOrgConfig(transform: (OrgConfig) -> OrgConfig): Boolean {
        val orgId = _activeOrg.value?.id ?: return false
        val configs = _orgConfigs.value.toMutableMap()
        val updated = transform(configs[orgId] ?: OrgConfig())
        if (updated.isEmpty) configs.remove(orgId) else configs[orgId] = updated
        return saveOrgConfigs(configs)
    }

    /**
     * Gives the active org its own settings, starting as a copy of the ones for all
     * organizations, so nothing it uses changes until they're edited. Every setting is copied,
     * so later changes to the settings for all organizations don't affect it. Values it already
     * has are kept, and what its server manages still applies on top.
     */
    fun giveActiveOrgOwnSettings(): Boolean = updateActiveOrgConfig { org ->
        org.copy(
            // Defaults must match android:defaultValue in connection_settings.xml.
            dnsOverrideEnabled = org.dnsOverrideEnabled ?: prefs.getBoolean("overrideDns", true),
            dnsTunnelEnabled = org.dnsTunnelEnabled ?: prefs.getBoolean("tunnelDns", false),
            // An empty string means System DNS, like a global setting left empty.
            primaryDNSServer = org.primaryDNSServer ?: prefs.getString("primaryDNSServer", null).orEmpty(),
            secondaryDNSServer = org.secondaryDNSServer ?: prefs.getString("secondaryDNSServer", null).orEmpty(),
            mtu = org.mtu ?: prefs.getString("mtu", null)?.toIntOrNull() ?: DEFAULT_MTU,
            exitNodeTakesPrecedence = org.exitNodeTakesPrecedence
                ?: prefs.getBoolean("exitNodeTakesPrecedence", false),
            // An empty list of its own still matches every domain if the global list changes.
            matchDomains = org.matchDomains ?: loadGlobalMatchDomains() ?: emptyList()
        )
    }

    /**
     * Removes the active org's own settings so it uses the ones for all organizations again. Its
     * match domains go too, since they're edited with them. Its exit node isn't part of them, so
     * it's kept.
     */
    fun resetActiveOrgConfig(): Boolean = updateActiveOrgConfig { it.withoutOwnSettings() }

    private fun orgConfigFile(): File = File(File(context.filesDir, "Pangolin"), "pangolin.json")

    private fun loadOrgConfigs(): Map<String, OrgConfig> {
        val file = orgConfigFile()
        if (!file.exists()) return emptyMap()
        return try {
            json.decodeFromString<PangolinFile>(file.readText()).orgs
        } catch (e: Exception) {
            Log.e(tag, "Error loading pangolin.json: ${e.message}", e)
            emptyMap()
        }
    }

    private fun saveOrgConfigs(configs: Map<String, OrgConfig>): Boolean {
        return try {
            val file = orgConfigFile()
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(PangolinFile(configs)))
            _orgConfigs.value = configs
            true
        } catch (e: Exception) {
            Log.e(tag, "Error saving pangolin.json: ${e.message}", e)
            false
        }
    }

    fun updateConfig(block: (Config) -> Config) {
        val newConfig = block(_config.value)
        save(newConfig)
    }
    
    fun cleanup() {
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceChangeListener)
    }

    companion object {
        /** The MTU when none is set, as in connection_settings.xml and the tunnel. */
        const val DEFAULT_MTU = 1280

        /** The SharedPreferences key holding the global match domains as JSON. */
        const val KEY_MATCH_DOMAINS = "matchDomains"

        @Volatile
        private var instance: ConfigManager? = null

        fun getInstance(context: Context): ConfigManager {
            return instance ?: synchronized(this) {
                instance ?: ConfigManager(context.applicationContext).also { instance = it }
            }
        }
    }

}
