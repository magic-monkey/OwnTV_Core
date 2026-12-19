package tv.own.owntv.core.update

import java.net.URLDecoder

/**
 * Reads the newest release from GitHub's public web endpoints instead of the REST API.
 *
 * The REST API (`api.github.com`) allows only 60 unauthenticated requests per hour per public IP,
 * which a television (or a shared/proxied home IP) exhausts with hourly in-app checks — it then
 * answers `403 rate limit exceeded` and the updater reports HTTP 403. The Atom feed and the asset
 * list page are ordinary pages of github.com and do not draw on that API quota.
 *
 * Everything here is pure string handling so the parsing can be unit-tested offline; the network
 * calls live in [UpdateManager].
 */
internal object ReleaseFeed {

    /** The newest release: its git tag (`v1.5.2`), bare version (`1.5.2`) and notes in the app's markdown subset. */
    data class Release(val tag: String, val version: String, val notes: String)

    /** One downloadable file of a release. */
    data class Asset(val name: String, val url: String)

    private val ENTRY = Regex("<entry\\b[^>]*>(.*?)</entry>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val LINK = Regex("<link\\b[^>]*\\bhref=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val CONTENT = Regex("<content\\b[^>]*>(.*?)</content>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val TITLE = Regex("<title\\b[^>]*>(.*?)</title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val TAG_IN_PATH = Regex("/releases/tag/([^/?#\"<\\s]+)")
    private val ASSET_ANCHOR = Regex("<a\\b[^>]*\\bhref=\"([^\"]*/releases/download/[^\"]+)\"", RegexOption.IGNORE_CASE)
    private val NUM_ENTITY = Regex("&#(?:x([0-9a-fA-F]+)|(\\d+));")

    /**
     * The newest release from `https://github.com/<repo>/releases.atom`, or null when the text is
     * not a release feed. GitHub lists releases newest first, so the first `<entry>` is the latest.
     */
    fun parseLatest(atom: String): Release? {
        val entry = ENTRY.find(atom)?.groupValues?.get(1) ?: return null
        val href = LINK.find(entry)?.groupValues?.get(1).orEmpty()
        val title = TITLE.find(entry)?.groupValues?.get(1).orEmpty().let(::plainText)
        // The feed's own global <link> is outside the entry; inside, the only link is the release.
        val tag = TAG_IN_PATH.find(href)?.groupValues?.get(1)
            ?: title.split(Regex("\\s+")).lastOrNull { it.isNotEmpty() }
            ?: return null
        val cleanTag = decodeEntities(tag).trim().takeIf { it.isNotBlank() } ?: return null
        val version = cleanTag.removePrefix("v").removePrefix("V")
            .takeIf { it.isNotBlank() && it.first().isDigit() } ?: return null
        val rawContent = CONTENT.find(entry)?.groupValues?.get(1).orEmpty().trim()
        val html = decodeEntities(stripCdata(rawContent))
        return Release(tag = cleanTag, version = version, notes = htmlToNotes(html))
    }

    /**
     * The assets listed on `https://github.com/<repo>/releases/expanded_assets/<tag>`. The page
     * carries one anchor per file pointing at `/releases/download/...`; absolute links are returned
     * as-is, rooted ones are completed against github.com.
     */
    fun parseAssets(html: String, tag: String): List<Asset> {
        val pathMarker = "/releases/download/$tag/"
        return ASSET_ANCHOR.findAll(html).mapNotNull { m ->
            val raw = decodeEntities(m.groupValues[1]).trim()
            if (!raw.contains(pathMarker)) return@mapNotNull null
            val name = runCatching {
                URLDecoder.decode(raw.substringAfterLast('/').substringBefore('?'), "UTF-8")
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val url = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://github.com$raw"
            Asset(name, url)
        }.distinctBy { it.url }.toList()
    }

    /**
     * The URL to request on a route: `github.com` itself for an empty route, or a mirror that takes
     * the original URL appended to its prefix (`https://gh-proxy.com/https://github.com/...`).
     */
    fun routeUrl(route: String, url: String): String {
        val base = route.trim().trimEnd('/')
        return if (base.isEmpty()) url else "$base/$url"
    }

    /**
     * The route order the updater asks: the one that answered last (if any), then direct
     * `github.com`, then the configured mirrors — trimmed, without duplicates.
     */
    fun routeOrder(preferred: String?, configuredMirrors: List<String>): List<String> {
        val mirrors = configuredMirrors.map { it.trim().trimEnd('/') }
            .filter { it.startsWith("https://") || it.startsWith("http://") }
        val first = preferred?.trim()?.trimEnd('/')
        return (listOfNotNull(first) + "" + mirrors).distinct()
    }

    /**
     * The `.apk` built for this device: the x86_64 one on an x86_64 device, the generic one
     * everywhere else (the same rule the REST API response used).
     */
    fun pickApk(assets: List<Asset>, wantX86: Boolean): Asset? =
        assets.firstOrNull { asset ->
            val name = asset.name
            name.endsWith(".apk", ignoreCase = true) &&
                name.contains("x86_64", ignoreCase = true) == wantX86
        }

    /**
     * Turns the release notes HTML the Atom feed embeds back into the small markdown subset
     * `UpdateDialog` renders: `<h1..h6>` → `### ` headings, `<li>` → `- ` bullets, `<strong>` →
     * `**bold**`. Unknown tags are dropped and text entities decoded.
     */
    fun htmlToNotes(html: String): String {
        if (html.isBlank()) return ""
        val out = StringBuilder(html.length)
        var i = 0
        while (i < html.length) {
            val lt = html.indexOf('<', i)
            if (lt < 0) {
                appendText(out, html.substring(i))
                break
            }
            if (lt > i) appendText(out, html.substring(i, lt))
            val gt = html.indexOf('>', lt)
            if (gt < 0) {
                appendText(out, html.substring(lt))
                break
            }
            val raw = html.substring(lt + 1, gt).trim()
            val closing = raw.startsWith("/")
            val name = raw.removePrefix("/").substringBefore(' ').substringBefore('/').lowercase()
            when (name) {
                "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    if (closing) appendNewline(out) else { appendNewline(out); out.append("### ") }
                }
                "li" -> {
                    if (closing) appendNewline(out) else { appendNewline(out); out.append("- ") }
                }
                "strong", "b" -> out.append("**")
                "br", "p", "div", "ul", "ol", "pre", "blockquote" -> appendNewline(out)
                else -> Unit
            }
            i = gt + 1
        }
        return out.toString()
            .replace("\r\n", "\n")
            .lines()
            .joinToString("\n") { it.trimEnd() }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    private fun appendNewline(out: StringBuilder) {
        if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
    }

    /** Whitespace-only text between block tags is the feed's formatting, not part of the notes. */
    private fun appendText(out: StringBuilder, raw: String) {
        if (raw.isBlank()) return
        out.append(decodeEntities(raw))
    }

    private fun stripCdata(text: String): String {
        if (!text.startsWith("<![CDATA[")) return text
        return text.removePrefix("<![CDATA[").removeSuffix("]]>")
    }

    private fun plainText(html: String): String = htmlToNotes(html).replace("\n", " ").trim()

    private fun decodeEntities(text: String): String {
        if (!text.contains('&')) return text
        var s = text
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        s = NUM_ENTITY.replace(s) { m ->
            val hex = m.groupValues[1].isNotEmpty()
            val digits = m.groupValues[if (hex) 1 else 2]
            val code = digits.toIntOrNull(if (hex) 16 else 10)
            if (code != null && code in 1..Character.MAX_CODE_POINT) String(Character.toChars(code)) else m.value
        }
        return s.replace("&amp;", "&")
    }
}
