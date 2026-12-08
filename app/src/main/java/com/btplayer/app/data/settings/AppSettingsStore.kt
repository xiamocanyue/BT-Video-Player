package com.btplayer.app.data.settings

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.btplayer.app.data.prefs.userSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class ProxyMode { DIRECT, HTTP, SOCKS5 }

private val accentKeys = setOf("blue", "purple", "cyan", "green", "amber", "pink", "default")

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val accentKey: String = "blue",
    val wifiOnlyDownload: Boolean = true,
    val uploadLimitKbps: Int = 512,
    val downloadLimitKbps: Int = 0,
    val stopSeedingOnComplete: Boolean = true,
    val enablePublicTorrentCacheFallback: Boolean = false,
    val tempStreamMaxBytes: Long = 2L * 1024 * 1024 * 1024,
    val proxyMode: ProxyMode = ProxyMode.DIRECT,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val dohEnabled: Boolean = false,
    val dohUrl: String = "",
    val flagSecureEnabled: Boolean = false,
    val immersivePlaybackEnabled: Boolean = false,
)

class AppSettingsStore(context: Context) {
    private val store = context.applicationContext.userSettings

    val settings: Flow<AppSettings> = store.data.map(::decode)

    /** The transform reads the latest committed settings and writes all changes atomically. */
    suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs ->
            val new = transform(decode(prefs))
            require(new.accentKey in accentKeys)
            require(new.uploadLimitKbps >= 0 && new.downloadLimitKbps >= 0 && new.tempStreamMaxBytes >= 0)
            require(new.proxyPort in 0..65535)
            require(new.proxyMode == ProxyMode.DIRECT || (new.proxyHost.isNotBlank() && new.proxyPort != 0))
            prefs[Keys.themeMode] = new.themeMode.name
            prefs[Keys.accentKey] = new.accentKey
            prefs[Keys.wifiOnlyDownload] = new.wifiOnlyDownload
            prefs[Keys.uploadLimitKbps] = new.uploadLimitKbps
            prefs[Keys.downloadLimitKbps] = new.downloadLimitKbps
            prefs[Keys.stopSeedingOnComplete] = new.stopSeedingOnComplete
            prefs[Keys.enablePublicTorrentCacheFallback] = new.enablePublicTorrentCacheFallback
            prefs[Keys.tempStreamMaxBytes] = new.tempStreamMaxBytes
            prefs[Keys.proxyMode] = new.proxyMode.name
            prefs[Keys.proxyHost] = new.proxyHost
            prefs[Keys.proxyPort] = new.proxyPort
            prefs[Keys.dohEnabled] = new.dohEnabled
            prefs[Keys.dohUrl] = new.dohUrl
            prefs[Keys.flagSecureEnabled] = new.flagSecureEnabled
            prefs[Keys.immersivePlaybackEnabled] = new.immersivePlaybackEnabled
        }
    }

    private fun decode(prefs: Preferences): AppSettings {
        val defaults = AppSettings()
        return AppSettings(
            themeMode = ThemeMode.entries.firstOrNull { it.name == prefs[Keys.themeMode] } ?: defaults.themeMode,
            accentKey = prefs[Keys.accentKey]?.takeIf { it in accentKeys } ?: defaults.accentKey,
            wifiOnlyDownload = prefs[Keys.wifiOnlyDownload] ?: defaults.wifiOnlyDownload,
            uploadLimitKbps = prefs[Keys.uploadLimitKbps]?.takeIf { it >= 0 } ?: defaults.uploadLimitKbps,
            downloadLimitKbps = prefs[Keys.downloadLimitKbps]?.takeIf { it >= 0 } ?: defaults.downloadLimitKbps,
            stopSeedingOnComplete = prefs[Keys.stopSeedingOnComplete] ?: defaults.stopSeedingOnComplete,
            enablePublicTorrentCacheFallback =
                prefs[Keys.enablePublicTorrentCacheFallback] ?: defaults.enablePublicTorrentCacheFallback,
            tempStreamMaxBytes = prefs[Keys.tempStreamMaxBytes]?.takeIf { it >= 0 } ?: defaults.tempStreamMaxBytes,
            proxyMode = ProxyMode.entries.firstOrNull { it.name == prefs[Keys.proxyMode] } ?: defaults.proxyMode,
            proxyHost = prefs[Keys.proxyHost] ?: defaults.proxyHost,
            proxyPort = prefs[Keys.proxyPort]?.takeIf { it in 0..65535 } ?: defaults.proxyPort,
            dohEnabled = prefs[Keys.dohEnabled] ?: defaults.dohEnabled,
            dohUrl = prefs[Keys.dohUrl] ?: defaults.dohUrl,
            flagSecureEnabled = prefs[Keys.flagSecureEnabled] ?: defaults.flagSecureEnabled,
            immersivePlaybackEnabled = prefs[Keys.immersivePlaybackEnabled] ?: defaults.immersivePlaybackEnabled,
        )
    }

    private object Keys {
        val themeMode = stringPreferencesKey("theme_mode")
        val accentKey = stringPreferencesKey("accent_key")
        val wifiOnlyDownload = booleanPreferencesKey("wifi_only_download")
        val uploadLimitKbps = intPreferencesKey("upload_limit_kbps")
        val downloadLimitKbps = intPreferencesKey("download_limit_kbps")
        val stopSeedingOnComplete = booleanPreferencesKey("stop_seeding_on_complete")
        val enablePublicTorrentCacheFallback = booleanPreferencesKey("enable_public_torrent_cache_fallback")
        val tempStreamMaxBytes = longPreferencesKey("temp_stream_max_bytes")
        val proxyMode = stringPreferencesKey("proxy_mode")
        val proxyHost = stringPreferencesKey("proxy_host")
        val proxyPort = intPreferencesKey("proxy_port")
        val dohEnabled = booleanPreferencesKey("doh_enabled")
        val dohUrl = stringPreferencesKey("doh_url")
        val flagSecureEnabled = booleanPreferencesKey("flag_secure_enabled")
        val immersivePlaybackEnabled = booleanPreferencesKey("immersive_playback_enabled")
    }
}
