package com.btplayer.app.ui

import com.btplayer.app.ui.browser.*
import java.net.InetAddress

class BrowserLinksTest {
    fun snifferRecognizesMagnetPathsWithoutChangingNavigation() {
        val hash = "ab".repeat(20)
        val detail = "https://example.org/en/magnet/" + hash.uppercase() + "/?tr=private#fragment"
        val result = checkNotNull(sniffedBrowserLink(detail, "下载", "Demo\n1.5 GiB", false))
        check(!result.isTorrent && result.title == "Demo" && result.sizeHint == "1.5 GiB")
        check(result.link == "magnet:?xt=urn:btih:$hash")
        check(browserLink(detail) == null)
        for (raw in listOf(
            "https://example.org/magnet/${hash}0", "https://example.org/notmagnet/$hash",
            "https://example.org/magnet/$hash/file", "https://example.org/?url=/magnet/$hash",
            "https://example.org/#/magnet/$hash", "https://127.0.0.1/magnet/$hash",
            "http://example.org/magnet/$hash", "https://user@example.org/magnet/$hash",
        )) check(sniffedBrowserLink(raw, "", "", true) == null) { raw }
        val torrent = "https://example.org/demo.torrent?path=/magnet/$hash"
        check(sniffedBrowserLink(torrent, "", "", false)?.link == torrent)
    }

    fun snifferRequiresExactHashFieldsAndNormalizesDuplicates() {
        val hash = "a1".repeat(20)
        val magnet = "magnet:?xt=urn:btih:$hash"
        val links = listOf(
            sniffedBrowserLink(hash.uppercase(), "", "", true),
            sniffedBrowserLink(hash, "Info Hash:", "Info Hash:\n$hash\nDemo", false),
            sniffedBrowserLink(hash, "种子哈希值：", "", false),
            sniffedBrowserLink(hash, "BTIH", "", false),
            sniffedBrowserLink("https://example.org/magnet/$hash", "", "", false),
            sniffedBrowserLink("$magnet&tr=private", "", "", false),
        )
        check(links.map { it?.link }.distinct() == listOf(magnet))
        check(links[1]?.title == "Demo")
        check(sniffedBrowserLink(hash, "BTIH", "Info Hash: $hash", false)?.title == "磁力链接")
        check(sniffedBrowserLink(hash, "", "Demo $hash", true)?.title == "Demo $hash")
        check(sniffedBrowserLink(hash, "", "", false) == null)
        check(sniffedBrowserLink(hash, "SHA-1", "", true) == null)
        for (bad in listOf(hash.drop(1), hash + "0", "g" + hash.drop(1), "token=$hash", "a".repeat(64))) {
            check(sniffedBrowserLink(bad, "BTIH", "", true) == null)
        }
    }

    fun snifferUsesLocalTitleAndOneUnambiguousSize() {
        val url = "https://example.org/files/42.torrent?token=private"
        val file = checkNotNull(browserLink(url, "下载", "示例影片 第 2 集\n1.25 GiB\n种子文件"))
        check(file.isTorrent && file.title == "示例影片 第 2 集" && file.sizeHint == "1.25 GiB")
        check(file.link == url)
        val named = checkNotNull(browserLink(url, "Download\nEpisode 3", "Other Name\n900 MB"))
        check(named.title == "Episode 3" && named.sizeHint == "900 MB")
        val magnet = "magnet:?xt=urn:btih:" + "ab".repeat(20)
        val link = checkNotNull(browserLink("$magnet&dn=Original", "Magnet", "Other Name\n700MiB"))
        check(link.link == magnet && link.title == "Original" && link.sizeHint == "700MiB")
        check(browserLink(magnet, "磁力链接", "Example\n800 MB")?.title == "Example")
        check(browserLink("$magnet&dn=%E4%B8", "下载", "网页片名")?.title == "网页片名")
        check(browserLink("$magnet&dn=%E2%80%8B")?.title == "磁力链接")
        check(browserLink("$magnet&dn=%FF&dn=Second", "网页片名")?.title == "Second")
    }

    fun snifferDropsAmbiguousSizesAndUnsafeLabels() {
        val url = "https://example.org/files/sample.torrent"
        val item = checkNotNull(browserLink(url, "种子文件", "https://host.example/?token=secret\n1 GB\n2 GB"))
        check(item.title == "sample.torrent" && item.sizeHint == null)
        check(browserLink(url, "Download", "3 MB/s")?.sizeHint == null)
        check(browserLink(url, "abc\u202Ename", "magnet:?xt=secret")?.title == "sample.torrent")
        check(browserLink(url, "a".repeat(500))?.title?.length == 120)
        check(browserLink("https://127.0.0.1/private.torrent", "Safe", "1 GB") == null)
    }

    fun browserRejectsUnsafeRoutesAndEncodesTemplateQueries() {
        listOf("file:///sdcard/file", "http://example.org/", "intent://example.org/",
            "https://localhost/", "https://10.0.0.1/", "https://127.1/", "https://0x7f000001/",
            "https://[::1]/", "https://host.local/", "https://user@domain.org/",
            "https://good.example\\@evil.example/", "https:///good.example/").forEach {
            check(browserUrl(it) == null) { it }
        }
        listOf("https://{keyword}.example/", "https://example.org/search",
            "https://example.org/?q={keyword}&x={keyword}", "https://example.org/#{keyword}",
            "https://example.org/?t=1&x={keyword}#bad").forEach {
            check(browserTemplate(it, "test") == null)
        }
        val text = "一 +/#?&=abc%"
        val target = checkNotNull(browserTemplate("https://example.org/search?q={keyword}", text))
        check(target.queryParameter("q") == text && target.querySize == 1 && target.fragment == null)
        check(browserTemplate("https://example.org/{keyword}", "..") == null)
        check(browserTemplate("https://example.org/{keyword}", text)?.pathSegments == listOf(text))
        check(DEFAULT_BROWSER_TEMPLATES.size == 9)
        DEFAULT_BROWSER_TEMPLATES.forEach { site ->
            check(browserTemplate(site.path, "test") != null) { "Invalid default template: ${site.name}" }
            check(browserTemplateOrOrigin(site.path, "") != null) { "Invalid default origin: ${site.name}" }
        }
    }

    fun defaultSitesPrioritizeGeneralAndCodeSearch() {
        val sites = DEFAULT_BROWSER_TEMPLATES
        check(sites.distinctBy { it.path }.size == sites.size)
        check(sites.first().category == SiteCategory.GENERAL)
        check(sites.take(6).map { it.category }.toSet() == setOf(SiteCategory.GENERAL, SiteCategory.CODE))
        check(sites.map { it.name } == listOf("BTDig", "TorrentKitty", "U3C3", "Sukebei", "BT4G",
            "JavDB", "JavBus", "OneJAV", "Bing 网页"))
        check(sites.take(6).none { it.external })
        check(SiteCategory.entries.map { it.name } == listOf("GENERAL", "CODE", "WEB"))
    }

    fun savedSitesDropOnlyUnmodifiedRetiredDefaults() {
        val old = "https://nyaa.si/?f=0&c=0_0&q={keyword}"
        check(savedBrowserSite("Nyaa", old, false, "ANIME", true) == null)
        check(savedBrowserSite("1337x", "https://1337x.to/search/{keyword}/1/", false, "GENERAL", true) == null)
        check(savedBrowserSite("我的站", old, false, "ANIME", true)?.category == SiteCategory.GENERAL)
        check(savedBrowserSite("Nyaa", old + "&s=id", false, "ANIME", true) != null)
        check(savedBrowserSite("Nyaa", old, true, "ANIME", true)?.external == true)
        check(savedBrowserSite("Nyaa", old, false, "CODE", true)?.category == SiteCategory.CODE)
        check(savedBrowserSite("1337x", "https://1337x.to/search/{keyword}/1/", false, "GENERAL", false) != null)
        for (site in DEFAULT_BROWSER_TEMPLATES) {
            check(savedBrowserSite(site.name, site.path, site.external, site.category.name, true) == site)
        }
    }

    fun browserKeepsOriginalKeywordWhenSwitchingSites() {
        val first = SearchSiteTemplate(path = "https://one.example/search/{keyword}/1")
        val next = SearchSiteTemplate(path = "https://two.example/?q={keyword}")
        for (text in listOf("ABC-525", "测试 +/#?&=abc%", "Demo.01.mkv", "S01.02")) {
            val aggregate = checkNotNull(browserDestination(text))
            check(aggregate.initialUrl == null && aggregate.initialKeyword == text)
            val start = checkNotNull(browserDestination(" $text ", first))
            check(start.initialUrl?.pathSegments?.get(1) == text && start.initialKeyword == text)
            val switched = checkNotNull(browserDestination(start.initialKeyword, next))
            check(switched.initialUrl?.queryParameter("q") == text)
        }
        check(browserDestination("", next)?.initialUrl.toString() == "https://two.example/")
    }

    fun browserLimitsAutomaticNavigationToTheCurrentSite() {
        fun page(host: String) = checkNotNull(browserUrl("https://$host/path"))
        val start = page("www.example.co.uk")
        val other = page("ads.example.com")
        check(allowPageNavigation(start, start, gesture = false, redirect = false))
        check(allowPageNavigation(start, page("files.example.co.uk"), gesture = false, redirect = true))
        check(!allowPageNavigation(start, other, gesture = false, redirect = false))
        check(!allowPageNavigation(start, page("notexample.co.uk"), gesture = false, redirect = true))
        check(!allowPageNavigation(start, page("example.co.uk.ads.example.com"), gesture = false, redirect = false))
        check(!allowPageNavigation(page("a.github.io"), page("b.github.io"), gesture = false, redirect = false))
        check(allowPageNavigation(start, other, gesture = true, redirect = false))
        check(!allowPageNavigation(start, other, gesture = true, redirect = true))
        check(!allowPageNavigation(null, other, gesture = false, redirect = false))
    }

    fun browserOpensTypedAddressesWithoutSearchingThem() {
        val site = SearchSiteTemplate(path = "https://search.example/?q={keyword}")
        listOf(
            "example.org" to "https://example.org/",
            " HTTP://Example.org:80/a?b=c#d " to "https://example.org/a?b=c#d",
            "example.org:8443/path?q=a%20b" to "https://example.org:8443/path?q=a%20b",
            "https://example.org/a" to "https://example.org/a",
        ).forEach { (raw, expected) ->
            for (template in listOf(null, site)) {
                val target = checkNotNull(browserDestination(raw, template))
                check(target.initialUrl.toString() == expected && target.initialKeyword.isEmpty())
            }
        }
        listOf("http://127.0.0.1/", "https://host.local", "host.local/path", "file:///test",
            "http://user@host.example", "https://", "https://bad host.example", "javascript://example.org").forEach {
            check(browserDestination(it, site) == null && browserDestination(it) == null)
        }
        check(browserUrl("http://example.org/") == null)
    }

    fun browserLimitsAndCanonicalizesSharedLinks() {
        val hash = "ab".repeat(20)
        val magnet = "magnet:?xt=urn:btih:$hash"
        val extended = "$magnet&dn=Title&tr=http%3A%2F%2Flocalhost&x.pe=example.org:80&ws=https://example.org/"
        check(browserLink(extended)?.link == magnet)
        check(browserLink(extended)?.title == "Title")
        check(browserLink("magnet:?dn=invalid") == null)
        check(browserLink("https://127.0.0.1/test.torrent") == null)
        check(browserLink("https://example.org/test.torrent?t=abc")?.isTorrent == true)
        check(browserLink("https://example.org/test.torrent.html") == null)
        check(sharedBrowserLinks("$extended\n$magnet").single().link == magnet)
        check(sharedBrowserLinks("x".repeat(MAX_BROWSER_TEXT + 1)).isEmpty())
        val many = (1..100).joinToString("\n") { it.toString().padStart(40, '0') }
        check(sharedBrowserLinks(many).size == MAX_BROWSER_LINKS)
    }

    fun snifferResultsAreClearedWhenLeavingThePage() {
        val session = BrowserSession({}, { error(it) })
        val page = checkNotNull(browserUrl("https://example.org/list"))
        val links = listOf(
            checkNotNull(browserLink("magnet:?xt=urn:btih:${"ab".repeat(20)}")),
            checkNotNull(browserLink("https://example.org/demo.torrent")),
        )
        session.navigate(page)
        session.links = links
        check(session.links.size == 2)
        session.navigate(checkNotNull(browserUrl("https://example.org/next")))
        check(session.links.isEmpty())
        session.links = links
        session.home()
        check(session.links.isEmpty() && session.current == null)
    }

    fun browserAllowsVpnFakeIpAndBlocksLocalLanAddresses() {
        check(!isForbiddenBrowserAddress(InetAddress.getByName("1.1.1.1")))
        check(!isForbiddenBrowserAddress(InetAddress.getByName("198.18.0.42"))) // Clash/V2Ray Fake-IP
        check(!isForbiddenBrowserAddress(InetAddress.getByName("198.19.255.1")))
        listOf("127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.1.1", "0.0.0.0", "::1", "fc00::1", "fe80::1").forEach { ip ->
            check(isForbiddenBrowserAddress(InetAddress.getByName(ip))) { "Should block local/LAN IP: $ip" }
        }
    }

    fun browserLayoutFollowsTheSessionWithoutRestartingNavigation() {
        val session = BrowserSession({}, { error(it) })
        val url = checkNotNull(browserUrl("https://example.org/list"))
        session.navigate(url)
        val item = checkNotNull(browserLink("https://example.org/file.torrent"))
        session.links = listOf(item)
        check(!session.wideLayout)
        session.togglePageLayout()
        check(session.wideLayout && session.current == url && session.links.single() === item)
        session.navigate(checkNotNull(browserUrl("https://example.org/detail")))
        check(session.wideLayout && session.links.isEmpty())
        check(!BrowserSession({}, {}).wideLayout)
        session.togglePageLayout()
        check(!session.wideLayout)
    }
}
