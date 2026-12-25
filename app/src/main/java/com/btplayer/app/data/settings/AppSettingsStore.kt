package com.btplayer.app.data.settings

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object RemoveLegacySubtitleKey : DataMigration<Preferences> {
    private val obsolete = stringPreferencesKey("opensubtitles_api_key")
    override suspend fun shouldMigrate(currentData: Preferences) = obsolete in currentData
    override suspend fun migrate(currentData: Preferences): Preferences =
        currentData.toMutablePreferences().apply { remove(obsolete) }
    override suspend fun cleanUp() = Unit
}

internal val Context.userSettings by preferencesDataStore(
    name = "app_settings",
    produceMigrations = { listOf(RemoveLegacySubtitleKey) },
)

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class ProxyMode { DIRECT, HTTP, SOCKS5 }
enum class BtSubtitlePreference(val label: String) {
    SIMPLIFIED("简体"), TRADITIONAL("繁体"), ENGLISH("英文"), MANUAL("手动"),
}

private val accentKeys = setOf("blue", "purple", "cyan", "green", "amber", "pink", "default")

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val accentKey: String = "blue",
    val subtitleAppearance: SubtitleAppearance = SubtitleAppearance(),
    val wifiOnlyDownload: Boolean = true,
    /** Upload limit in kbps. Engine rate() converts kbps * 1000 / 8, so 16_000 kbps = 2 MB/s. 0 = unlimited. */
    val uploadLimitKbps: Int = AppSettingsStore.DEFAULT_UPLOAD_LIMIT_KBPS,
    val downloadLimitKbps: Int = 0,
    val stopSeedingOnComplete: Boolean = true,
    val enablePublicTorrentCacheFallback: Boolean = false,
    val enablePlaybackBandwidthCoordination: Boolean = true,
    val previewBudgetMb: Int = AppSettingsStore.DEFAULT_PREVIEW_BUDGET_MB,
    val proxyMode: ProxyMode = ProxyMode.DIRECT,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val dohEnabled: Boolean = false,
    val dohUrl: String = "",
    val flagSecureEnabled: Boolean = false,
    val immersivePlaybackEnabled: Boolean = false,
    val btSubtitlePreference: BtSubtitlePreference = BtSubtitlePreference.SIMPLIFIED,
    val onlineBookshelfCovers: Boolean = false,
)

class AppSettingsStore(context: Context) {
    private val store = context.applicationContext.userSettings

    val settings: Flow<AppSettings> = store.data.map(::decode)
    private val onlineTemplate = stringPreferencesKey("online_playback_template")
    private val onlineHosts = stringPreferencesKey("online_playback_hosts")
    internal val onlineSource = store.data.map { it[onlineTemplate].orEmpty() to it[onlineHosts].orEmpty() }

    internal suspend fun saveOnlineSource(template: String, hosts: String) {
        store.edit {
            it[onlineTemplate] = template.trim()
            it[onlineHosts] = hosts.trim()
        }
    }

    internal val recentSourceSearches: Flow<List<String>> = store.data.map { readRecentSourceSearches(it[recentSearchKey]) }

    internal suspend fun rememberSourceSearch(query: String) {
        store.edit { prefs ->
            val recent = addRecentSourceSearch(readRecentSourceSearches(prefs[recentSearchKey]), query)
            prefs[recentSearchKey] = Json.encodeToString(searchHistorySerializer, recent)
        }
    }

    internal suspend fun clearSourceSearchHistory() {
        store.edit { it.remove(recentSearchKey) }
    }

    /**
     * One-time v7 migration: upgrades legacy untouched default upload limit (512 kbps) to 16_000 kbps (2 MB/s),
     * while preserving any value explicitly customized by the user.
     */
    suspend fun migrateDefaultsIfNeeded() {
        store.edit { prefs ->
            if (prefs[Keys.uploadLimitV7Migrated] == true) return@edit
            val stored = prefs[Keys.uploadLimitKbps]
            if (stored == LEGACY_DEFAULT_UPLOAD_LIMIT_KBPS) {
                prefs[Keys.uploadLimitKbps] = DEFAULT_UPLOAD_LIMIT_KBPS
            }
            prefs[Keys.uploadLimitV7Migrated] = true
        }
    }

    /** The transform reads the latest committed settings and writes all changes atomically. */
    suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs ->
            val raw = transform(decode(prefs))
            val cleanHost = raw.proxyHost.trim()
            val cleanDohUrl = raw.dohUrl.trim()
            val new = raw.copy(proxyHost = cleanHost, dohUrl = cleanDohUrl)

            require(new.accentKey in accentKeys) { "Invalid accent key" }
            require(new.uploadLimitKbps >= 0 && new.downloadLimitKbps >= 0) {
                "Speed limits must be non-negative"
            }
            require(new.previewBudgetMb > 0) { "Preview budget must be positive" }
            require(new.proxyPort in 0..65535) { "Invalid proxy port" }
            if (new.proxyMode != ProxyMode.DIRECT) {
                require(
                    new.proxyPort in 1..65535 &&
                        new.proxyHost.isNotEmpty() &&
                        new.proxyHost.none { it.isWhitespace() || it in "/\\?#@%" },
                ) { "Invalid proxy endpoint" }
                val urlHost = if (':' in new.proxyHost && !new.proxyHost.startsWith('[')) "[${new.proxyHost}]" else new.proxyHost
                require("http://$urlHost/".toHttpUrlOrNull() != null) { "Invalid proxy host" }
            }
            if (new.dohEnabled && new.dohUrl.isNotEmpty()) {
                val parsed = new.dohUrl.toHttpUrlOrNull()
                require(
                    parsed != null && parsed.isHttps &&
                        parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.fragment == null,
                ) { "Expected an HTTPS DoH URL" }
            }

            prefs[Keys.themeMode] = new.themeMode.name
            prefs[Keys.accentKey] = new.accentKey
            prefs[Keys.subtitleColor] = new.subtitleAppearance.color.name
            prefs[Keys.subtitlePosition] = new.subtitleAppearance.position.name
            prefs[Keys.subtitleBackground] = new.subtitleAppearance.darkBackground
            prefs[Keys.wifiOnlyDownload] = new.wifiOnlyDownload
            prefs[Keys.uploadLimitKbps] = new.uploadLimitKbps
            prefs[Keys.uploadLimitV7Migrated] = true
            prefs[Keys.downloadLimitKbps] = new.downloadLimitKbps
            prefs[Keys.stopSeedingOnComplete] = new.stopSeedingOnComplete
            prefs[Keys.enablePublicTorrentCacheFallback] = new.enablePublicTorrentCacheFallback
            prefs[Keys.enablePlaybackBandwidthCoordination] = new.enablePlaybackBandwidthCoordination
            prefs[Keys.previewBudgetMb] = new.previewBudgetMb
            prefs[Keys.proxyMode] = new.proxyMode.name
            prefs[Keys.proxyHost] = new.proxyHost
            prefs[Keys.proxyPort] = new.proxyPort
            prefs[Keys.dohEnabled] = new.dohEnabled
            prefs[Keys.dohUrl] = new.dohUrl
            prefs[Keys.flagSecureEnabled] = new.flagSecureEnabled
            prefs[Keys.immersivePlaybackEnabled] = new.immersivePlaybackEnabled
            prefs[Keys.btSubtitlePreference] = new.btSubtitlePreference.name
            prefs[Keys.onlineBookshelfCovers] = new.onlineBookshelfCovers
        }
    }

    private fun decode(prefs: Preferences): AppSettings {
        val defaults = AppSettings()
        val rawUpload = prefs[Keys.uploadLimitKbps]?.takeIf { it >= 0 }
        val uploadMigrated = prefs[Keys.uploadLimitV7Migrated] == true
        val effectiveUpload = when {
            rawUpload == null -> DEFAULT_UPLOAD_LIMIT_KBPS
            !uploadMigrated && rawUpload == LEGACY_DEFAULT_UPLOAD_LIMIT_KBPS -> DEFAULT_UPLOAD_LIMIT_KBPS
            else -> rawUpload
        }
        return AppSettings(
            themeMode = ThemeMode.entries.firstOrNull { it.name == prefs[Keys.themeMode] } ?: defaults.themeMode,
            accentKey = prefs[Keys.accentKey]?.takeIf { it in accentKeys } ?: defaults.accentKey,
            subtitleAppearance = SubtitleAppearance.decode(
                prefs[Keys.subtitleColor], prefs[Keys.subtitlePosition], prefs[Keys.subtitleBackground],
            ),
            wifiOnlyDownload = prefs[Keys.wifiOnlyDownload] ?: defaults.wifiOnlyDownload,
            uploadLimitKbps = effectiveUpload,
            downloadLimitKbps = prefs[Keys.downloadLimitKbps]?.takeIf { it >= 0 } ?: defaults.downloadLimitKbps,
            stopSeedingOnComplete = prefs[Keys.stopSeedingOnComplete] ?: defaults.stopSeedingOnComplete,
            enablePublicTorrentCacheFallback =
                prefs[Keys.enablePublicTorrentCacheFallback] ?: defaults.enablePublicTorrentCacheFallback,
            enablePlaybackBandwidthCoordination =
                prefs[Keys.enablePlaybackBandwidthCoordination] ?: defaults.enablePlaybackBandwidthCoordination,
            previewBudgetMb = prefs[Keys.previewBudgetMb]?.takeIf { it > 0 } ?: defaults.previewBudgetMb,
            proxyMode = ProxyMode.entries.firstOrNull { it.name == prefs[Keys.proxyMode] } ?: defaults.proxyMode,
            proxyHost = prefs[Keys.proxyHost] ?: defaults.proxyHost,
            proxyPort = prefs[Keys.proxyPort]?.takeIf { it in 0..65535 } ?: defaults.proxyPort,
            dohEnabled = prefs[Keys.dohEnabled] ?: defaults.dohEnabled,
            dohUrl = prefs[Keys.dohUrl] ?: defaults.dohUrl,
            flagSecureEnabled = prefs[Keys.flagSecureEnabled] ?: defaults.flagSecureEnabled,
            immersivePlaybackEnabled = prefs[Keys.immersivePlaybackEnabled] ?: defaults.immersivePlaybackEnabled,
            btSubtitlePreference = BtSubtitlePreference.entries.firstOrNull { it.name == prefs[Keys.btSubtitlePreference] }
                ?: defaults.btSubtitlePreference,
            onlineBookshelfCovers = prefs[Keys.onlineBookshelfCovers] ?: defaults.onlineBookshelfCovers,
        )
    }

    private object Keys {
        val themeMode = stringPreferencesKey("theme_mode")
        val accentKey = stringPreferencesKey("accent_key")
        val subtitleColor = stringPreferencesKey("subtitle_color")
        val subtitlePosition = stringPreferencesKey("subtitle_position")
        val subtitleBackground = booleanPreferencesKey("subtitle_dark_background")
        val wifiOnlyDownload = booleanPreferencesKey("wifi_only_download")
        val uploadLimitKbps = intPreferencesKey("upload_limit_kbps")
        val uploadLimitV7Migrated = booleanPreferencesKey("upload_limit_v7_migrated")
        val downloadLimitKbps = intPreferencesKey("download_limit_kbps")
        val stopSeedingOnComplete = booleanPreferencesKey("stop_seeding_on_complete")
        val enablePublicTorrentCacheFallback = booleanPreferencesKey("enable_public_torrent_cache_fallback")
        val enablePlaybackBandwidthCoordination = booleanPreferencesKey("enable_playback_bandwidth_coordination")
        val previewBudgetMb = intPreferencesKey("preview_budget_mb")
        val proxyMode = stringPreferencesKey("proxy_mode")
        val proxyHost = stringPreferencesKey("proxy_host")
        val proxyPort = intPreferencesKey("proxy_port")
        val dohEnabled = booleanPreferencesKey("doh_enabled")
        val dohUrl = stringPreferencesKey("doh_url")
        val flagSecureEnabled = booleanPreferencesKey("flag_secure_enabled")
        val immersivePlaybackEnabled = booleanPreferencesKey("immersive_playback_enabled")
        val btSubtitlePreference = stringPreferencesKey("bt_subtitle_preference")
        val onlineBookshelfCovers = booleanPreferencesKey("online_bookshelf_covers")
    }

    companion object {
        const val LEGACY_DEFAULT_UPLOAD_LIMIT_KBPS = 512
        const val DEFAULT_UPLOAD_LIMIT_KBPS = 16_000
        const val DEFAULT_PREVIEW_BUDGET_MB = 32
    }
}


private val recentSearchKey = stringPreferencesKey("recent_source_searches")
private val searchHistorySerializer = ListSerializer(String.serializer())

private fun readRecentSourceSearches(value: String?): List<String> =
    if (value == null) emptyList() else try {
        Json.decodeFromString(searchHistorySerializer, value)
    } catch (_: SerializationException) {
        emptyList()
    }

internal fun addRecentSourceSearch(previous: List<String>, query: String): List<String> {
    val value = query.trim().take(160)
    if (value.isBlank() || value.startsWith("magnet:?", ignoreCase = true)) return previous
    return (listOf(value) + previous.filterNot { it.equals(value, ignoreCase = true) }).take(20)
}
