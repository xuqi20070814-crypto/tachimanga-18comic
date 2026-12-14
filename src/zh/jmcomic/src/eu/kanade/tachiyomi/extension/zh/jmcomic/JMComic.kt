package eu.kanade.tachiyomi.extension.zh.jmcomic

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.ParsedHttpSource
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class JMComic : ParsedHttpSource(), ConfigurableSource {

    // 列表页 http://site/albums?o=mv&page=N
    // 详情页 http://site/album/{aid}/{slug}
    // 阅读页 http://site/photo/{aid}

    @Volatile
    private var cachedBaseUrl: String? = null

    @Volatile
    private var cachedContext: Context? = null

    @Volatile
    private var cachedPreferences: SharedPreferences? = null

    /**
     * 插件拿不到 App 注入的 Context，这里通过系统隐藏 API 取进程级 Application。
     * 失败时静默退化为默认域名，不影响其他功能。
     */
    private fun appContext(): Context? {
        cachedContext?.let { return it }
        val context = runCatching {
            Class.forName("android.app.AppGlobals")
                .getMethod("getInitialApplication")
                .invoke(null) as? Context
        }.getOrNull() ?: runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context
        }.getOrNull()
        cachedContext = context
        return context
    }

    /**
     * extensions-lib 的 classes.jar 里带了一个空的 android.content.Context 存根，
     * 会盖住真正的 android.jar，导致 context.getSharedPreferences(...) 编译报
     * "Unresolved reference"。这里统一走反射调用（运行时解析到真实 Context）。
     */
    private fun preferences(): SharedPreferences? {
        cachedPreferences?.let { return it }
        val context = appContext() ?: return null
        val sharedPreferences = runCatching {
            context.javaClass
                .getMethod("getSharedPreferences", String::class.java, Integer.TYPE)
                .invoke(context, "source_$id", 0)
        }.getOrNull() as? SharedPreferences ?: return null
        cachedPreferences = sharedPreferences
        return sharedPreferences
    }

    private fun customCookie(): String? = preferences()
        ?.getString(COOKIE_PREF, null)
        ?.trim()
        ?.takeIf { it.isNotBlank() }

    override val id: Long = 181818181818181818L

    override val name: String = "18Comic (Ink)"

    override val lang: String = "zh"

    override val supportsLatest: Boolean = true

    override val versionId: Int = 1

    /**
     * 官方镜像域名经常变动，用户可在插件设置里覆盖，无需重新编译 APK。
     */
    override val baseUrl: String
        get() {
            cachedBaseUrl?.let { return it }
            val value = preferences()?.getString(BASE_URL_PREF, null)
                ?.trim()
                ?.trimEnd('/')
                ?.takeIf { it.isNotBlank() && it.startsWith("http") }
                ?: DEFAULT_BASE_URL
            cachedBaseUrl = value
            return value
        }

    /**
     * 车号直达时 /album/{id}/ 可能 404（例如用户其实在搜「2026」这类年份），
     * 此时自动改发普通关键词搜索，避免整页弹错误。
     */
    private val fallbackInterceptor = Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        val fallbackQuery = request.header(FALLBACK_QUERY_HEADER)

        if (response.code != 404 || fallbackQuery.isNullOrBlank()) {
            return@Interceptor response
        }

        response.close()
        val searchUrl = "$baseUrl/search/photos".toHttpUrl().newBuilder()
            .addQueryParameter("main_tag", "0")
            .addQueryParameter("search_query", fallbackQuery)
            .build()
        chain.proceed(
            request.newBuilder()
                .url(searchUrl)
                .removeHeader(FALLBACK_QUERY_HEADER)
                .build(),
        )
    }

    /**
     * 登录态：插件设置里填了自定义 Cookie 就覆盖宿主 CookieJar；
     * 留空时直接放行，沿用宿主 WebView 登录写进 network.client CookieJar 的会话。
     */
    private val cookieInterceptor = Interceptor { chain ->
        val cookie = customCookie()
        if (cookie == null) {
            chain.proceed(chain.request())
        } else {
            chain.proceed(
                chain.request().newBuilder()
                    .header("Cookie", cookie)
                    .build(),
            )
        }
    }

    // cloudflareClient 由宿主 network.client 派生，自带 CookieJar / 登录态
    override val client: OkHttpClient = network.cloudflareClient.newBuilder()
        .addInterceptor(cookieInterceptor)
        .addInterceptor(fallbackInterceptor)
        .addInterceptor(ImageInterceptor())
        .build()

    // 沿用宿主默认的 User-Agent（仅在宿主没提供时才补一个桌面 UA），避免与会话特征不一致
    override fun headersBuilder(): Headers.Builder {
        val builder = super.headersBuilder()
        if (builder.build()["User-Agent"] == null) {
            builder.add("User-Agent", FALLBACK_USER_AGENT)
        }
        return builder
            .add("Referer", "$baseUrl/")
            .add("Accept-Language", "zh-CN,zh;q=0.9,zh-TW;q=0.8")
    }

    // region 热门 / 最新

    override fun popularMangaRequest(page: Int): Request =
        GET("$baseUrl/albums?o=mv&page=$page", headers)

    override fun popularMangaParse(response: Response): MangasPage = mangaListParse(response)

    override fun popularMangaSelector(): String = LIST_ITEM_SELECTOR

    override fun popularMangaFromElement(element: Element): SManga = requireManga(element)

    override fun popularMangaNextPageSelector(): String = NEXT_PAGE_SELECTOR

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/albums?o=mr&page=$page", headers)

    override fun latestUpdatesParse(response: Response): MangasPage = mangaListParse(response)

    override fun latestUpdatesSelector(): String = LIST_ITEM_SELECTOR

    override fun latestUpdatesFromElement(element: Element): SManga = requireManga(element)

    override fun latestUpdatesNextPageSelector(): String = NEXT_PAGE_SELECTOR

    // endregion

    // region 搜索

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val keyword = query.trim()

        // 车号直达：430371 / JM430371 / jm:430371 / jm-430371 都识别为作品 ID
        val codeMatch = if (page == 1) JM_CODE_REGEX.matchEntire(keyword) else null
        if (codeMatch != null) {
            val albumId = codeMatch.groupValues[1]
            return GET("$baseUrl/album/$albumId/", headers)
                .newBuilder()
                .header(FALLBACK_QUERY_HEADER, keyword)
                .build()
        }

        val url = "$baseUrl/search/photos".toHttpUrl().newBuilder()
            .addQueryParameter("main_tag", "0")
            .addQueryParameter("search_query", keyword)
            .addQueryParameter("page", page.toString())
            .build()
        return GET(url, headers)
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val document = response.asJsoup()
        val path = response.request.url.encodedPath

        // 车号直达命中详情页：包装成单条搜索结果
        if (path.startsWith("/album/") && document.selectFirst(DETAIL_TITLE_SELECTOR) != null) {
            val manga = mangaDetailsParse(document).apply { url = toRelativePath(path) }
            return MangasPage(listOf(manga), false)
        }

        val mangas = document.select(LIST_ITEM_SELECTOR).mapNotNull { elementToManga(it) }
        return MangasPage(mangas, document.selectFirst(NEXT_PAGE_SELECTOR) != null)
    }

    override fun searchMangaSelector(): String = LIST_ITEM_SELECTOR

    override fun searchMangaFromElement(element: Element): SManga = requireManga(element)

    override fun searchMangaNextPageSelector(): String = NEXT_PAGE_SELECTOR

    // endregion

    // region 详情

    override fun mangaDetailsParse(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst(DETAIL_TITLE_SELECTOR)
            ?.text()
            ?.trim()
            ?.ifBlank { null }
            ?: document.title()

        author = document.select("span[data-type=author] a")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(", ")
            .ifBlank { null }

        val tags = document.select("span[data-type=tags] a").map { it.text().trim() } +
            document.select("span[data-type=works] a").map { it.text().trim() }
        genre = tags.filter { it.isNotEmpty() }.distinct().joinToString(", ").ifBlank { null }

        description = buildDescription(document)

        thumbnail_url = document.selectFirst("#album_photo_cover img, div.thumb-overlay img")
            ?.let { it.attr("data-original").ifBlank { it.attr("src") } }
            ?.takeIf { it.isNotBlank() && !it.contains("blank.jpg") }

        status = SManga.UNKNOWN
        initialized = true
    }

    private fun buildDescription(document: Document): String? = document
        .select("div.p-t-5.p-b-5")
        .map { it.text().trim() }
        .filter { text -> text.isNotEmpty() && INFO_KEYWORDS.any { text.startsWith(it) } }
        .distinct()
        .joinToString("\n")
        .ifBlank { null }

    // endregion

    // region 章节

    override fun chapterListParse(response: Response): List<SChapter> {
        val document = response.asJsoup()

        val episodes = document.select(".episode a[href*=/photo/]")
        // 站点按「第1話 → 最新」升序输出，反转后对齐 Tachiyomi 的「最新在前」
        if (episodes.isNotEmpty()) {
            return episodes.mapIndexed { index, element ->
                SChapter.create().apply {
                    url = toRelativePath(element.absUrl("href").ifBlank { element.attr("href") })
                    name = element.text().trim().ifBlank { "第${index + 1}話" }
                    chapter_number = (index + 1).toFloat()
                    date_upload = 0L
                }
            }.reversed()
        }

        val single = document.selectFirst("a.reading[href*=/photo/]")
            ?: document.selectFirst(".read-block a[href*=/photo/]")
            ?: document.selectFirst("#album_photo_cover a[href*=/photo/]")
            ?: document.selectFirst("a[href*=/photo/]")
            ?: return emptyList()

        return listOf(
            SChapter.create().apply {
                url = toRelativePath(single.absUrl("href").ifBlank { single.attr("href") })
                name = "全一話"
                chapter_number = 1f
                date_upload = 0L
            },
        )
    }

    override fun chapterListSelector(): String = ".episode a[href*=/photo/]"

    override fun chapterFromElement(element: Element): SChapter = SChapter.create().apply {
        url = toRelativePath(element.absUrl("href").ifBlank { element.attr("href") })
        name = element.text().trim().ifBlank { "全一話" }
        chapter_number = -1f
        date_upload = 0L
    }

    // endregion

    // region 阅读页

    override fun pageListParse(document: Document): List<Page> = document
        .select("div.scramble-page img")
        .mapNotNull { img ->
            img.absUrl("data-original")
                .ifBlank { img.absUrl("src") }
                .ifBlank { img.attr("data-original").ifBlank { img.attr("src") } }
                .takeIf { it.contains("/media/photos/") }
        }
        .distinct()
        .mapIndexed { index, imageUrl -> Page(index, document.location(), imageUrl) }

    override fun imageUrlParse(document: Document): String {
        val img = document.selectFirst("div.scramble-page img") ?: return ""
        return img.absUrl("data-original").ifBlank { img.absUrl("src") }
    }

    // endregion

    override fun getFilterList(): FilterList = FilterList()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val baseUrlPref = EditTextPreference(screen.context).apply {
            key = BASE_URL_PREF
            title = "覆盖网站域名"
            summary = baseUrl
            setDefaultValue(DEFAULT_BASE_URL)
            dialogTitle = "网站域名"
            dialogMessage = "默认：$DEFAULT_BASE_URL\n修改后需重启应用生效。"
            setOnPreferenceChangeListener { preference, newValue ->
                val url = (newValue as? String)?.trim().orEmpty()
                if (url.toHttpUrlOrNull() == null) {
                    Toast.makeText(screen.context, "域名无效，需以 http(s):// 开头", Toast.LENGTH_LONG).show()
                    false
                } else {
                    preferences()?.edit()?.putString(BASE_URL_PREF, url)?.apply()
                    cachedBaseUrl = null
                    (preference as? EditTextPreference)?.summary = url.trimEnd('/')
                    Toast.makeText(screen.context, "已保存，请重启应用以生效", Toast.LENGTH_LONG).show()
                    true
                }
            }
        }
        screen.addPreference(baseUrlPref)

        val cookiePref = EditTextPreference(screen.context).apply {
            key = COOKIE_PREF
            title = "手动 Cookie"
            summary = cookieSummary(customCookie())
            setDefaultValue("")
            dialogTitle = "手动 Cookie"
            dialogMessage = "粘贴浏览器或 WebView 里的 Cookie 请求头（形如 ipb_member_id=...; ipb_pass_hash=...）。\n" +
                "留空则使用宿主 WebView 的登录态。"
            setOnPreferenceChangeListener { preference, newValue ->
                val cookie = (newValue as? String)?.trim().orEmpty()
                preferences()?.edit()?.putString(COOKIE_PREF, cookie)?.apply()
                (preference as? EditTextPreference)?.summary = cookieSummary(cookie.ifBlank { null })
                Toast.makeText(
                    screen.context,
                    if (cookie.isEmpty()) "已清空，将使用 WebView 登录态" else "Cookie 已保存，重新搜索生效",
                    Toast.LENGTH_LONG,
                ).show()
                true
            }
        }
        screen.addPreference(cookiePref)
    }

    private fun cookieSummary(cookie: String?): String =
        if (cookie == null) "未配置，使用 WebView 登录态" else "已配置（${cookie.length} 字符）"

    /**
     * 列表页里混着广告位（同样是 div.list-col，文本为 AD，没有 /album/ 链接）。
     * 这类节点必须返回 null 被丢弃：若返回 url 未赋值的 SManga，宿主读取时会抛
     * "lateinit property url has not been initialized"。
     */
    private fun elementToManga(element: Element): SManga? {
        val link = element.selectFirst("a[href*=/album/]") ?: return null
        val img = link.selectFirst("img")

        val titleText = img?.attr("title")?.trim()?.ifBlank { null }
            ?: img?.attr("alt")?.trim()?.ifBlank { null }
            ?: link.text().trim()
        if (titleText.isBlank()) return null

        val cover = img?.let { it.attr("data-original").ifBlank { it.attr("src") } }
            ?.takeIf { it.isNotBlank() && !it.contains("blank.jpg") }

        return SManga.create().apply {
            url = toRelativePath(link.absUrl("href").ifBlank { link.attr("href") })
            title = titleText
            thumbnail_url = cover
        }
    }

    private fun requireManga(element: Element): SManga =
        elementToManga(element)
            ?: throw IllegalStateException("列表项缺少 /album/ 链接: ${element.className()}")

    private fun mangaListParse(response: Response): MangasPage {
        val document = response.asJsoup()
        val mangas = document.select(LIST_ITEM_SELECTOR).mapNotNull { elementToManga(it) }
        return MangasPage(mangas, document.selectFirst(NEXT_PAGE_SELECTOR) != null)
    }

    private fun toRelativePath(rawUrl: String): String {
        val path = rawUrl.toHttpUrlOrNull()?.encodedPath ?: rawUrl
        return if (path.startsWith("/")) path else "/$path"
    }

    companion object {
        private const val DEFAULT_BASE_URL = "https://18comic.ink"
        private const val BASE_URL_PREF = "overrideBaseUrl"
        private const val COOKIE_PREF = "custom_cookie"
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        // 车号：430371、JM430371、jm:430371、jm-430371、jm 430371
        private val JM_CODE_REGEX = Regex("""^(?:jm[:\s-]*)?(\d+)$""", RegexOption.IGNORE_CASE)
        private const val FALLBACK_QUERY_HEADER = "X-JM-Fallback-Query"
        private const val DETAIL_TITLE_SELECTOR = "h1#book-name, h1.book-name"
        private const val LIST_ITEM_SELECTOR = "div.list-col:has(a[href*=/album/])"
        private const val NEXT_PAGE_SELECTOR = "link[rel=next]"
        private val INFO_KEYWORDS = listOf("頁數", "上傳者", "页数", "上传者")
    }
}
