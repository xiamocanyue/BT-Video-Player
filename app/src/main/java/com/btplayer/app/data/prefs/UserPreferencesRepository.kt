package com.btplayer.app.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal val Context.userSettings by preferencesDataStore(name = "app_settings")

private const val BYTES_PER_MIB = 1024L * 1024L

enum class ThemeMode(val id: String) { SYSTEM("system"), LIGHT("light"), DARK("dark") }

enum class AccentColor(val id: String) {
    BLUE("blue"), PURPLE("purple"), CYAN("cyan"), GREEN("green"),
    AMBER("amber"), PINK("pink"), DEFAULT("default"),
}

enum class ProxyType(val id: String) { DIRECT("direct"), HTTP("http"), SOCKS5("socks5") }

data class UserPreferences(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val accentColor: AccentColor = AccentColor.BLUE,
    val wifiOnly: Boolean = true,
    val uploadLimitKbps: Int = 512,
    val downloadLimitKbps: Int = 0,
    val stopSeedingOnComplete: Boolean = true,
    val publicMetadataCacheEnabled: Boolean = false,
    val tempCacheMaxMb: Int = 2048,
    val previewBudgetMb: Int = 32,
    val proxyType: ProxyType = ProxyType.DIRECT,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val dohEnabled: Boolean = false,
    val dohUrl: String = "",
)

class UserPreferencesRepository(context: Context) {
    private val store = context.applicationContext.userSettings
    private val defaults = UserPreferences()

    val preferences: Flow<UserPreferences> = store.data.map { values ->
        UserPreferences(
            themeMode = ThemeMode.entries.firstOrNull { it.name == values[THEME] } ?: defaults.themeMode,
            accentColor = AccentColor.entries.firstOrNull { it.id == values[ACCENT] } ?: defaults.accentColor,
            wifiOnly = values[WIFI_ONLY] ?: defaults.wifiOnly,
            uploadLimitKbps = values[UPLOAD_LIMIT] ?: defaults.uploadLimitKbps,
            downloadLimitKbps = values[DOWNLOAD_LIMIT] ?: defaults.downloadLimitKbps,
            stopSeedingOnComplete = values[STOP_SEEDING] ?: defaults.stopSeedingOnComplete,
            publicMetadataCacheEnabled = values[PUBLIC_METADATA_CACHE] ?: defaults.publicMetadataCacheEnabled,
            tempCacheMaxMb = values[TEMP_CACHE_MAX]?.takeIf { it >= 0 }
                ?.let { (it / BYTES_PER_MIB).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
                ?: defaults.tempCacheMaxMb,
            previewBudgetMb = values[PREVIEW_BUDGET] ?: defaults.previewBudgetMb,
            proxyType = ProxyType.entries.firstOrNull { it.name == values[PROXY_TYPE] } ?: defaults.proxyType,
            proxyHost = values[PROXY_HOST] ?: defaults.proxyHost,
            proxyPort = values[PROXY_PORT] ?: defaults.proxyPort,
            dohEnabled = values[DOH_ENABLED] ?: defaults.dohEnabled,
            dohUrl = values[DOH_URL] ?: defaults.dohUrl,
        )
    }

    suspend fun setThemeMode(mode: ThemeMode) = set(THEME, mode.name)
    suspend fun setAccentColor(color: AccentColor) = set(ACCENT, color.id)
    suspend fun setWifiOnly(enabled: Boolean) = set(WIFI_ONLY, enabled)
    suspend fun setStopSeedingOnComplete(enabled: Boolean) = set(STOP_SEEDING, enabled)
    suspend fun setPublicMetadataCacheEnabled(enabled: Boolean) = set(PUBLIC_METADATA_CACHE, enabled)

    suspend fun setUploadLimitKbps(limit: Int) {
        require(limit >= 0)
        set(UPLOAD_LIMIT, limit)
    }

    suspend fun setDownloadLimitKbps(limit: Int) {
        require(limit >= 0)
        set(DOWNLOAD_LIMIT, limit)
    }

    suspend fun setTempCacheMaxMb(size: Int) {
        require(size >= 0)
        set(TEMP_CACHE_MAX, size * BYTES_PER_MIB)
    }

    suspend fun setPreviewBudgetMb(size: Int) {
        require(size > 0)
        set(PREVIEW_BUDGET, size)
    }

    /** A proxy endpoint is stored atomically with its mode. Only an address and a port are accepted. */
    suspend fun setProxy(type: ProxyType, host: String = "", port: Int = 0) {
        val address = host.trim()
        if (type != ProxyType.DIRECT || address.isNotEmpty() || port != 0) {
            require(port in 1..65535 && address.isNotEmpty() &&
                address.none { it.isWhitespace() || it in "/\\?#@%" }) { "Invalid proxy endpoint" }
            val urlHost = if (':' in address && !address.startsWith('[')) "[$address]" else address
            require("http://$urlHost/".toHttpUrlOrNull() != null) { "Invalid proxy host" }
        }
        store.edit {
            it[PROXY_TYPE] = type.name
            it[PROXY_HOST] = address
            it[PROXY_PORT] = port
        }
    }

    suspend fun setDoh(enabled: Boolean, url: String = "") {
        val address = url.trim()
        if (enabled || address.isNotEmpty()) {
            val parsed = address.toHttpUrlOrNull()
            require(parsed != null && parsed.isHttps && parsed.username.isEmpty() &&
                parsed.password.isEmpty() && parsed.fragment == null) { "Expected an HTTPS DoH URL" }
        }
        store.edit {
            it[DOH_ENABLED] = enabled
            it[DOH_URL] = address
        }
    }

    private suspend fun <T> set(key: Preferences.Key<T>, value: T) {
        store.edit { it[key] = value }
    }

    private companion object {
        val THEME = stringPreferencesKey("theme_mode")
        val ACCENT = stringPreferencesKey("accent_key")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only_download")
        val UPLOAD_LIMIT = intPreferencesKey("upload_limit_kbps")
        val DOWNLOAD_LIMIT = intPreferencesKey("download_limit_kbps")
        val STOP_SEEDING = booleanPreferencesKey("stop_seeding_on_complete")
        val PUBLIC_METADATA_CACHE = booleanPreferencesKey("enable_public_torrent_cache_fallback")
        val TEMP_CACHE_MAX = longPreferencesKey("temp_stream_max_bytes")
        val PREVIEW_BUDGET = intPreferencesKey("preview_budget_mb")
        val PROXY_TYPE = stringPreferencesKey("proxy_mode")
        val PROXY_HOST = stringPreferencesKey("proxy_host")
        val PROXY_PORT = intPreferencesKey("proxy_port")
        val DOH_ENABLED = booleanPreferencesKey("doh_enabled")
        val DOH_URL = stringPreferencesKey("doh_url")
    }
}
