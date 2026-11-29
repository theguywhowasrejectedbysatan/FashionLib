package eu.kanade.tachiyomi.extension.en.fashionlib

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.asJsoup
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Magazine catalogue powered by MagazineLib.
 *
 * This source indexes issue listings and cover artwork. MagazineLib may link
 * to externally hosted PDFs; Mihon's image reader cannot display a PDF file
 * as a normal page without a dedicated PDF-capable reader.
 */
@Source
abstract class FashionLib : KeiSource() {
    override fun OkHttpClient.Builder.configureClient() = this

    override suspend fun getPopularManga(page: Int): MangasPage =
        getSearchMangaList(page, "", FilterList())

    override suspend fun getLatestUpdates(page: Int): MangasPage =
        getSearchMangaList(page, "", FilterList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/".toHttpUrl().newBuilder()
            .addQueryParameter("paged", page.toString())
            .build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val entries = extractIssues(document)
        val issues = entries.mapNotNull { it.toIssue() }
            .distinctBy { it.url }
            .filter { query.isBlank() || it.title.contains(query, ignoreCase = true) }
        return MangasPage(issues, entries.isNotEmpty() && page < 100)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val title = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?.substringBefore(" - MagazineLib")
            ?.takeIf(String::isNotBlank)
            ?: document.selectFirst("h1")?.text()?.takeIf(String::isNotBlank)
            ?: return null
        return SManga.create().apply {
            this.url = url.encodedPath
            this.title = title
            thumbnail_url = pageCover(document)
            description = document.selectFirst("meta[name=description]")?.attr("content")
            initialized = true
        }
    }

    override fun getMangaUrl(manga: SManga): String = baseUrl + manga.url

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ) = SMangaUpdate(
        manga = {
            if (fetchDetails) getMangaByUrl((baseUrl + manga.url).toHttpUrl()) ?: manga else manga
        },
        chapters = {
            if (fetchChapters) {
                listOf(SChapter.create().apply {
                    url = manga.url
                    name = "Magazine issue / PDF link"
                    chapter_number = 1f
                })
            } else chapters
        },
    )

    override fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        val imageUrls = linkedSetOf<String>()
        document.select("article img, .entry-content img, .post-content img, .wp-block-image img").forEach { image ->
            image.bestImageUrl()?.let(imageUrls::add)
        }
        return imageUrls.mapIndexed { index, image -> Page(index, imageUrl = image) }
    }

    private fun extractIssues(document: Document): List<Element> {
        val selectors = listOf(
            "article h2 a",
            "article h3 a",
            ".post h2 a",
            ".post h3 a",
            ".entry-title a",
            "h2.entry-title a",
            "h3.entry-title a",
        )
        val linked = selectors.flatMap { document.select(it) }
        return (if (linked.isNotEmpty()) linked else document.select("article a[href], .post a[href]"))
            .filter { link ->
                val href = link.absUrl("href")
                href.startsWith(baseUrl) &&
                    !href.contains("/category/") &&
                    !href.contains("/tag/") &&
                    !href.contains("/page/") &&
                    !href.contains("/author/") &&
                    (link.selectFirst("img") != null || link.text().length > 5)
            }
            .distinctBy { it.absUrl("href") }
    }

    private fun Element.toIssue(): SManga? {
        val href = absUrl("href")
        if (!href.startsWith(baseUrl)) return null
        val link = runCatching { href.toHttpUrl() }.getOrNull() ?: return null
        val image = selectFirst("img") ?: parent()?.selectFirst("img")
        val titleText = text().trim().ifBlank {
            image?.attr("alt").orEmpty().ifBlank { link.pathSegments.lastOrNull().orEmpty() }
        }
        if (titleText.isBlank()) return null
        return SManga.create().apply {
            url = link.encodedPath
            title = titleText
            thumbnail_url = image?.bestImageUrl()
        }
    }

    private fun pageCover(document: Document): String? {
        val meta = document.selectFirst("meta[property=og:image]")?.attr("content")
        if (!meta.isNullOrBlank() && meta.startsWith("https://")) return meta
        return document.selectFirst("article img, .entry-content img, .post img")?.bestImageUrl()
    }

    private fun Element.bestImageUrl(): String? {
        val candidates = listOf(
            attr("data-src"),
            attr("data-lazy-src"),
            attr("data-original"),
            attr("data-srcset").firstSrcsetUrl(),
            attr("srcset").firstSrcsetUrl(),
            attr("src"),
        )
        return candidates.firstNotNullOfOrNull { raw ->
            val value = when {
                raw.startsWith("//") -> "https:$raw"
                raw.startsWith("http://") -> raw.replaceFirst("http://", "https://")
                raw.startsWith("https://") -> raw
                else -> absUrl("src")
            }
            value.takeIf { it.startsWith("https://") && !it.endsWith(".svg") }
        }
    }

    private fun String.firstSrcsetUrl(): String =
        trim().split(",").firstOrNull()?.trim()?.substringBefore(" ") ?: ""
}
