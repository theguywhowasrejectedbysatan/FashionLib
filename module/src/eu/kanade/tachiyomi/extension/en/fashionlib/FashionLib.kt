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
 * Official Vogue editorial reader.
 *
 * The source indexes publicly accessible Vogue editorial pages. It does not
 * fetch or expose subscriber-only magazine PDFs or bypass publisher access.
 */
@Source
abstract class FashionLib : KeiSource() {
    override fun OkHttpClient.Builder.configureClient() = this

    override suspend fun getPopularManga(page: Int): MangasPage =
        getSearchMangaList(page, "", FilterList())

    override suspend fun getLatestUpdates(page: Int): MangasPage =
        getSearchMangaList(page, "", FilterList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = if (query.isBlank()) {
            "$baseUrl/fashion".toHttpUrl().newBuilder()
        } else {
            "$baseUrl/search".toHttpUrl().newBuilder().addQueryParameter("q", query)
        }
        val document = client.get(url.addQueryParameter("page", page.toString()).build(), Fetch.DOCUMENT).asJsoup()
        val items = extractStories(document)
        val mangas = items.distinctBy { it.absUrl("href") }.map { item ->
            val manga = item.toManga()
            if (manga.thumbnail_url.isNullOrBlank()) {
                runCatching {
                    val storyUrl = (baseUrl + manga.url).toHttpUrl()
                    val storyDocument = client.get(storyUrl, Fetch.DOCUMENT).asJsoup()
                    manga.thumbnail_url = storyDocument.selectFirst("meta[property=og:image]")
                        ?.attr("content")
                        ?.takeIf { it.startsWith("https://") && isEditorialImage(it) }
                }
            }
            manga
        }
        return MangasPage(mangas, items.isNotEmpty() && page < 20)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val title = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?: document.selectFirst("h1")?.text()
            ?: return null
        return SManga.create().apply {
            this.url = url.encodedPath
            this.title = title
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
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
                    name = "Editorial gallery"
                    chapter_number = 1f
                })
            } else chapters
        },
    )

    override fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        val images = linkedSetOf<String>()
        document.select("article img, main img, figure img").forEach { image ->
            val src = image.absUrl("src").ifBlank { image.absUrl("data-src") }
            if (src.startsWith("https://") && isEditorialImage(src)) images.add(src)
        }
        return images.mapIndexed { index, image -> Page(index, imageUrl = image) }
    }

    private fun extractStories(document: Document): List<Element> {
        val selectors = listOf(
            "a[href*=/article/]",
            "a[href*=/fashion/]",
            "a[href*=/runway/]",
        )
        return selectors.flatMap { document.select(it) }
            .filter { it.selectFirst("img") != null || it.text().length > 18 }
            .distinctBy { it.absUrl("href") }
    }

    private fun Element.toManga(): SManga {
        val link = absUrl("href").toHttpUrl()
        val image = selectFirst("img")
        return SManga.create().apply {
            url = link.encodedPath
            title = text().trim().ifBlank {
                image?.attr("alt")?.takeIf(String::isNotBlank) ?: link.pathSegments.lastOrNull().orEmpty()
            }
            thumbnail_url = image?.bestImageUrl()
                ?: selectFirst("picture source")?.bestSourceUrl()
        }
    }

    /** Vogue frequently lazy-loads card art; prefer real image URLs over placeholders. */
    private fun Element.bestImageUrl(): String? {
        val candidates = listOf(
            attr("data-src"),
            attr("data-lazy-src"),
            attr("data-original"),
            attr("data-image"),
            attr("data-srcset").firstSrcsetUrl(),
            attr("srcset").firstSrcsetUrl(),
            attr("src"),
        )
        return candidates.asSequence()
            .map { candidate ->
                when {
                    candidate.isBlank() -> ""
                    candidate.startsWith("//") -> "https:$candidate"
                    candidate.startsWith("http://") -> candidate.replaceFirst("http://", "https://")
                    candidate.startsWith("https://") -> candidate
                    else -> ""
                }
            }
            .firstOrNull { it.startsWith("https://") && isEditorialImage(it) }
    }

    private fun Element.bestSourceUrl(): String? {
        val candidate = attr("srcset").ifBlank { attr("src") }.firstSrcsetUrl()
        return candidate.takeIf { it.startsWith("https://") && isEditorialImage(it) }
    }

    private fun String.firstSrcsetUrl(): String =
        trim().split(",").firstOrNull()?.trim()?.substringBefore(" ") ?: ""

    private fun isEditorialImage(url: String): Boolean {
        val lower = url.lowercase()
        return !lower.contains("logo") && !lower.contains("avatar") &&
            !lower.contains("icon") && !lower.endsWith(".svg")
    }
}
