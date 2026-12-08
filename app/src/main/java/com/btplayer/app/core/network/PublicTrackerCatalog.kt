package com.btplayer.app.core.network

import android.content.Context
import java.io.IOException
import java.net.URI
import java.util.Locale

enum class TorrentPrivacy { UNKNOWN, PUBLIC, PRIVATE }

/** This catalog is for explicitly public torrents. The coordinator determines torrent privacy. */
class PublicTrackerCatalog(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences("public_tracker_catalog", Context.MODE_PRIVATE)

    fun trackersFor(privacy: TorrentPrivacy): List<String> {
        if (privacy != TorrentPrivacy.PUBLIC) return emptyList()
        val updated = preferences.getString(OVERRIDE, null)
            ?.lineSequence()?.filter(::isTrackerUrl)?.distinct()?.toList().orEmpty()
        return updated.ifEmpty { builtInTrackers.filter(::isTrackerUrl) }
    }

    /**
     * Persist a catalog already checked by its updater for provenance and public endpoints.
     * Run on an I/O dispatcher. Existing entries survive a rejected update.
     */
    fun replaceWithVerifiedPublicTrackers(urls: Collection<String>) {
        val entries = urls.map(String::trim).distinct()
        require(entries.size in 1..100 && entries.all(::isTrackerUrl)) { "Invalid public tracker list" }
        if (!preferences.edit().putString(OVERRIDE, entries.joinToString("\n")).commit()) {
            throw IOException("Unable to persist public tracker catalog")
        }
    }

    private fun isTrackerUrl(value: String): Boolean {
        if (value.length !in 1..512) return false
        val uri = try {
            URI(value)
        } catch (_: java.net.URISyntaxException) {
            return false
        }
        return uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https", "udp") &&
            uri.host != null && (uri.port == -1 || uri.port in 1..65535) &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawPath == "/announce"
    }

    private companion object {
        const val OVERRIDE = "verified_trackers"

        // Public endpoints from the maintained ngosang catalogue plus the app's default trackers.
        val builtInTrackers = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "https://tracker.opentrackr.org:443/announce",
            "http://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker.moeking.me:6969/announce",
            "udp://tracker.tiny-vps.com:6969/announce",
            "https://tracker.aburaya.live:443/announce",
            "https://track3r.site:443/announce",
            "http://tracker2.dler.org:80/announce",
            "udp://open.tracker.cl:1337/announce",
            "http://open.tracker.cl:1337/announce",
            "udp://tracker.qu.ax:6969/announce",
            "http://tracker.qu.ax:6969/announce",
            "udp://tracker-udp.gbitt.info:80/announce",
            "udp://tracker.bittor.pw:1337/announce",
            "udp://tracker.startwork.cv:1337/announce",
            "udp://tracker.corpscorp.online:80/announce",
            "http://tracker.dler.com:6969/announce",
            "udp://tracker.dler.org:6969/announce",
            "udp://tracker.tryhackx.org:6969/announce",
            "udp://tracker.theoks.net:6969/announce",
            "udp://tracker.ducks.party:1984/announce",
            "udp://tracker.t-rb.org:6969/announce",
            "udp://135.125.198.235:1984/announce",
        )
    }
}
