package tv.own.owntv.core.update

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseFeedTest {

    private val feed = """
        <?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom" xml:lang="en-US">
          <id>tag:github.com,2008:https://github.com/magic-monkey/MaorTV/releases</id>
          <link type="text/html" rel="alternate" href="https://github.com/magic-monkey/MaorTV/releases"/>
          <title>Release notes from MaorTV</title>
          <entry>
            <id>tag:github.com,2008:Repository/1490039500/v1.5.2</id>
            <link rel="alternate" type="text/html" href="https://github.com/magic-monkey/MaorTV/releases/tag/v1.5.2"/>
            <title>MaorTV v1.5.2</title>
            <content type="html">&lt;h3&gt;🔧 Fixes&lt;/h3&gt;
        &lt;ul&gt;
        &lt;li&gt;&lt;strong&gt;手动修改的海报元数据不再丢失&lt;/strong&gt;：匹配的影片与修改的显示名称会保存&lt;/li&gt;
        &lt;/ul&gt;</content>
          </entry>
          <entry>
            <id>tag:github.com,2008:Repository/1490039500/v1.5.1</id>
            <link rel="alternate" type="text/html" href="https://github.com/magic-monkey/MaorTV/releases/tag/v1.5.1"/>
            <title>MaorTV v1.5.1</title>
            <content type="html">&lt;h3&gt;Older&lt;/h3&gt;</content>
          </entry>
        </feed>
    """.trimIndent()

    @Test
    fun `the first entry of the atom feed is the newest release`() {
        val release = ReleaseFeed.parseLatest(feed)
        assertNotNull(release)
        assertEquals("v1.5.2", release!!.tag)
        assertEquals("1.5.2", release.version)
        assertEquals(
            "### 🔧 Fixes\n- **手动修改的海报元数据不再丢失**：匹配的影片与修改的显示名称会保存",
            release.notes,
        )
    }

    @Test
    fun `tags with or without a leading v work and objects are rejected`() {
        val noV = feed.replace("/releases/tag/v1.5.2", "/releases/tag/1.5.2")
        assertEquals("1.5.2", ReleaseFeed.parseLatest(noV)?.version)
        assertNull(ReleaseFeed.parseLatest("<feed></feed>"))
        assertNull(ReleaseFeed.parseLatest("not xml at all"))
        val notRelease = feed.replace("/releases/tag/v1.5.2", "/releases/tag/hello")
        assertNull(ReleaseFeed.parseLatest(notRelease))
    }

    @Test
    fun `notes convert headings bullets bold and entities, keeping paragraphs apart`() {
        val html = "<h3>A &amp; B</h3><p>first &lt;tag&gt;</p><ul><li><strong>bold</strong> text</li>" +
            "<li>second &#39;quoted&#39;</li></ul>"
        assertEquals(
            "### A & B\nfirst <tag>\n- **bold** text\n- second 'quoted'",
            ReleaseFeed.htmlToNotes(html),
        )
    }

    private val assetsPage = """
        <div>
          <a href="/magic-monkey/MaorTV/releases/download/v1.5.2/MaorTV-1.5.2.apk" rel="nofollow" data-turbo="false">
            <span class="text-bold">MaorTV-1.5.2.apk</span>
          </a>
          <a href="/magic-monkey/MaorTV/releases/download/v1.5.2/MaorTV-x86_64-1.5.2.apk" rel="nofollow">
            <span>MaorTV-x86_64-1.5.2.apk</span>
          </a>
          <a href="/magic-monkey/MaorTV/releases/download/v1.5.2/MaorTV.apk" rel="nofollow">
            <span>MaorTV.apk</span>
          </a>
          <a href="/magic-monkey/MaorTV/releases/download/v1.5.1/MaorTV-1.5.1.apk" rel="nofollow">
            <span>old release link</span>
          </a>
        </div>
    """.trimIndent()

    @Test
    fun `asset links of the requested tag are read from the asset page`() {
        val assets = ReleaseFeed.parseAssets(assetsPage, "v1.5.2")
        assertEquals(
            listOf("MaorTV-1.5.2.apk", "MaorTV-x86_64-1.5.2.apk", "MaorTV.apk"),
            assets.map { it.name },
        )
        assertEquals(
            "https://github.com/magic-monkey/MaorTV/releases/download/v1.5.2/MaorTV-1.5.2.apk",
            assets.first().url,
        )
    }

    @Test
    fun `the apk for this device abi is chosen`() {
        val assets = ReleaseFeed.parseAssets(assetsPage, "v1.5.2")
        assertEquals("MaorTV-1.5.2.apk", ReleaseFeed.pickApk(assets, wantX86 = false)?.name)
        assertEquals("MaorTV-x86_64-1.5.2.apk", ReleaseFeed.pickApk(assets, wantX86 = true)?.name)
    }

    @Test
    fun `no apk for the requested abi is reported as missing rather than mismatched`() {
        val armOnly = ReleaseFeed.parseAssets(assetsPage, "v1.5.2").filterNot { it.name.contains("x86_64") }
        assertNull(ReleaseFeed.pickApk(armOnly, wantX86 = true))
        assertTrue(ReleaseFeed.parseAssets("nothing here", "v1.5.2").isEmpty())
    }

    @Test
    fun `a mirror route prefixes the original url and direct stays untouched`() {
        val url = "https://github.com/magic-monkey/MaorTV/releases.atom"
        assertEquals(url, ReleaseFeed.routeUrl("", url))
        val routed = ReleaseFeed.routeUrl("https://gh-proxy.com/", url)
        assertEquals("https://gh-proxy.com/$url", routed)
        val parsed = routed.toHttpUrlOrNull()
        assertNotNull(parsed)
        assertEquals("gh-proxy.com", parsed!!.host)
        assertEquals("/https://github.com/magic-monkey/MaorTV/releases.atom", parsed.encodedPath)
    }

    @Test
    fun `routes prefer the last working route then direct then configured mirrors`() {
        val mirrors = listOf("https://gh-proxy.com/", " https://gh-proxy.org ", "not-a-url", "https://gh-proxy.com")
        assertEquals(
            listOf("https://gh-proxy.org", "", "https://gh-proxy.com"),
            ReleaseFeed.routeOrder("https://gh-proxy.org/", mirrors),
        )
        assertEquals(
            listOf("", "https://gh-proxy.com", "https://gh-proxy.org"),
            ReleaseFeed.routeOrder(null, mirrors),
        )
        assertEquals(listOf(""), ReleaseFeed.routeOrder(null, emptyList()))
    }
}
