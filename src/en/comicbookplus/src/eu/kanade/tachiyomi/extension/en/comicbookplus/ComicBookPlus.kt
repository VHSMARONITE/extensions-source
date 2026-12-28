package eu.kanade.tachiyomi.extension.en.comicbookplus

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstance
import keiyoushi.utils.tryParseDate
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Two kinds of entries, told apart by SManga.url:
 *  - "cid=<id>"  : a title/series page; its issue rows become chapters.
 *  - "dlid=<id>" : a single book (from the flat Insite lists); one chapter.
 * SChapter.url is always the book's dlid.
 */
@Source
abstract class ComicBookPlus : KeiSource() {

    override suspend fun getPopularMangaList(page: Int): MangasPage = feedPage("mostviewed", page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = feedPage("latestuploads", page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val section = filters.firstInstance<SectionFilter>().cid
        if (section == null && query.isBlank()) {
            return feedPage(filters.firstInstance<ListFilter>().slug, page)
        }

        val titles = if (section != null) {
            sectionTitles(section)
        } else {
            coroutineScope {
                SECTIONS.mapNotNull { it.second }.map { async { sectionTitles(it) } }.awaitAll()
            }.flatten().distinctBy { it.url }
        }

        val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
        val matches = titles.filter { manga -> words.all { manga.title.lowercase().contains(it) } }
        return paginate(matches, page)
    }

    // Flat book lists (latest, most viewed, ...): 50 books per page, page index is 0-based.
    private suspend fun feedPage(slug: String, page: Int): MangasPage {
        val document = client.get("$baseUrl/?cbplus=${slug}_l_s_${page - 1}", Fetch.DOCUMENT).asJsoup()
        val books = document.select("a > img[alt^='Cover For ']").mapNotNull { img ->
            val id = DLID.find(img.parent()!!.attr("href"))?.groupValues?.get(1) ?: return@mapNotNull null
            SManga(
                url = "dlid=$id",
                title = img.attr("alt").removePrefix("Cover For "),
                thumbnailUrl = img.absUrl("src"),
            )
        }.distinctBy { it.url }

        // The page <title> ends with e.g. "1 of 30"
        val position = PAGE_OF.find(document.title())
        val hasNext = position != null && position.groupValues[1].toInt() < position.groupValues[2].toInt()
        return MangasPage(books, hasNext)
    }

    // Section pages (Comic Books, Pulp Magazines, ...) show one block per publisher/group.
    // Each block lists its titles as "Name (count)" links, so one request yields every title.
    private suspend fun sectionTitles(cid: String): List<SManga> {
        val document = client.get("$baseUrl/?cid=$cid", Fetch.DOCUMENT).asJsoup()
        return document.select("a[href*='cid='] > img[alt^='Thumbnail for ']").flatMap { img ->
            val block = img.closest("table") ?: return@flatMap emptyList()
            val blockName = img.attr("alt").removePrefix("Thumbnail for ")
            val thumbnail = img.absUrl("src")
            val titleLinks = block.select("a[href*='cid=']").filter { COUNT_SUFFIX.containsMatchIn(it.text()) }

            if (titleLinks.isEmpty()) {
                listOfNotNull(titleEntry(img.parent()!!.attr("href"), blockName, thumbnail))
            } else {
                titleLinks.mapNotNull { link ->
                    val name = link.text().replace(COUNT_SUFFIX, "")
                    titleEntry(link.attr("href"), if (name == "One Shots") "$blockName One Shots" else name, thumbnail)
                }
            }
        }.distinctBy { it.url }
    }

    private fun titleEntry(href: String, name: String, thumbnail: String): SManga? {
        val id = CID.find(href)?.groupValues?.get(1) ?: return null
        return SManga(url = "cid=$id", title = name, thumbnailUrl = thumbnail)
    }

    private fun paginate(list: List<SManga>, page: Int): MangasPage {
        val from = (page - 1) * PAGE_SIZE
        return MangasPage(list.drop(from).take(PAGE_SIZE), list.size > from + PAGE_SIZE)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val key = listOf("cid", "dlid").firstOrNull { url.queryParameter(it) != null } ?: return null
        val mangaUrl = "$key=${url.queryParameter(key)}"
        val document = client.get("$baseUrl/?$mangaUrl", Fetch.DOCUMENT).asJsoup()
        return SManga(
            url = mangaUrl,
            title = parseTitle(document).first,
            thumbnailUrl = document.selectFirst("meta[property=og:image]")?.attr("content"),
        )
    }

    // Details and chapters live on the same page, so both are always returned.
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get("$baseUrl/?${manga.url}", Fetch.DOCUMENT).asJsoup()
        return if (manga.url.startsWith("dlid=")) bookUpdate(manga, document) else seriesUpdate(manga, document)
    }

    private fun bookUpdate(manga: SManga, document: Document): SMangaUpdate {
        // e.g. "This book has 198 pages and was uploaded by X on June 28, 2014. ..."
        val blurb = document.selectFirst("meta[name=description]")?.attr("content").orEmpty()
        val details = SManga(
            url = manga.url,
            title = manga.title,
            thumbnailUrl = document.selectFirst("meta[property=og:image]")?.attr("content"),
            author = parseTitle(document).second?.takeIf { it != "Unknown" },
            description = blurb,
            status = SManga.Status.COMPLETED,
            updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE,
        )
        val chapter = SChapter(
            url = manga.url.removePrefix("dlid="),
            name = manga.title,
            dateUpload = uploadedFormat.tryParseDate(UPLOADED.find(blurb)?.groupValues?.get(1), utc),
        )
        return SMangaUpdate(details, listOf(chapter))
    }

    private fun seriesUpdate(manga: SManga, document: Document): SMangaUpdate {
        val publisher = document.labeled("Available Books:")?.text()
            ?.substringAfter("Published by:", "")?.trim()?.takeIf { it.isNotEmpty() }
        val history = document.labeled("Publication History:")
        val about = history?.closest("table")?.select("tr")
            ?.map { it.selectFirst("td, th")?.text().orEmpty() }
            ?.firstOrNull { it.length > 40 && !it.endsWith(":") }

        val details = SManga(
            url = manga.url,
            title = manga.title,
            thumbnailUrl = document.selectFirst("meta[property=og:image]")?.attr("content"),
            author = publisher,
            genres = document.labeled("Categories:")?.select("a")?.map { it.text() }.orEmpty(),
            description = listOfNotNull(about, history?.text()?.let { "Publication history: $it" })
                .joinToString("\n\n").ifEmpty { null },
        )
        return SMangaUpdate(details, issueChapters(document))
    }

    // Issue rows are ascending on the site; the app wants newest first.
    private fun issueChapters(document: Document): List<SChapter> = document.select("a[href*='dlid=']")
        .filter { it.text().isNotBlank() && it.selectFirst("img") == null }
        .filterNot { PAGES_SUFFIX.containsMatchIn(it.text()) } // sidebar "latest" widget
        .filterNot { it.closest("tr")?.text()?.startsWith("Latest Book:") == true } // info table
        .mapNotNull { link ->
            val id = DLID.find(link.attr("href"))?.groupValues?.get(1) ?: return@mapNotNull null
            id to link
        }
        .distinctBy { it.first }
        .map { (id, link) ->
            // Row also holds the cover date; "Date Added" is the last full date in the row.
            val rowText = link.closest("tr, li")?.text().orEmpty()
            SChapter(
                url = id,
                name = link.text(),
                dateUpload = addedFormat.tryParseDate(DATE.findAll(rowText).lastOrNull()?.value, utc),
            )
        }
        .reversed()

    // Page images live at <viewer>/<xx>/<hash>/<n>.jpg. The hash is exposed through og:image
    // (…/<hash>/largethumb.jpg) and the cover is 0.jpg, so pages are 0-indexed.
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get("$baseUrl/?dlid=${chapter.url}", Fetch.DOCUMENT).asJsoup()
        val base = document.selectFirst("meta[property=og:image]")!!.attr("content").substringBeforeLast('/')
        val blurb = document.selectFirst("meta[name=description]")!!.attr("content")
        val count = PAGE_COUNT.find(blurb)!!.groupValues[1].toInt()
        return List(count) { Page(it, imageUrl = "$base/$it.jpg") }
    }

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/?${manga.url}"

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/?dlid=${chapter.url}"

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Text search matches titles in the chosen section (or all sections)."),
        SectionFilter(),
        Filter.Separator(),
        Filter.Header("Used when Section is Any and the search box is empty."),
        ListFilter(),
    )

    // "Title (Publisher) - Comic Book Plus" -> (Title, Publisher?)
    private fun parseTitle(document: Document): Pair<String, String?> {
        val raw = document.selectFirst("meta[property=og:title]")!!.attr("content")
        val match = TITLE.matchEntire(raw)!!
        return match.groupValues[1] to match.groupValues[2].ifEmpty { null }
    }

    // Value cell that follows a "Label:" cell in the info table.
    private fun Document.labeled(label: String): Element? =
        select("td, th").firstOrNull { it.text() == label }?.nextElementSibling()

    companion object {
        private const val PAGE_SIZE = 30

        private val CID = Regex("""cid=(\d+)""")
        private val DLID = Regex("""dlid=(\d+)""")
        private val PAGE_OF = Regex("""(\d+) of (\d+)\s*$""")
        private val COUNT_SUFFIX = Regex("""\s*\(\d+\)$""")
        private val PAGES_SUFFIX = Regex("""\s\d+ pages$""")
        private val PAGE_COUNT = Regex("""(\d+) pages""")
        private val UPLOADED = Regex("""uploaded by .+? on (\w+ \d{1,2}, \d{4})""")
        private val DATE = Regex("""[A-Z][a-z]{2} \d{1,2}, \d{4}""")
        private val TITLE = Regex("""^(.*?)(?:\s\(([^()]*)\))?\s-\sComic Book Plus$""")

        private val addedFormat = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH)
        private val uploadedFormat = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.ENGLISH)
        private val utc = ZoneId.of("UTC")
    }
}

// Top-level sections from the site's main navigation. Old Time Radio and
// Vintage Movies & TV are left out because they are audio/video.
private val SECTIONS = listOf<Pair<String, String?>>(
    "Any" to null,
    "Comic Books" to "1507",
    "Comic Strips" to "6",
    "Non-English" to "1514",
    "Pulp Magazines" to "1555",
    "Dime Novels" to "3716",
    "British Story Papers" to "2623",
    "Newspapers & Magazines" to "2293",
    "Fanzines" to "1509",
    "Compilations" to "1990",
    "Pamphlets" to "824",
    "Odds & Ends" to "1510",
    "Adult Gags" to "3543",
)

// Slugs of the "Insite" listings, used as ?cbplus=<slug>_l_s_<page>
private val LISTS = listOf(
    "Most viewed" to "mostviewed",
    "Latest uploads" to "latestuploads",
    "Top downloads" to "mostdownloads",
    "Top rated" to "topuserratings",
    "Most rated" to "mostrated",
    "Most commented" to "mostcommented",
)

class SectionFilter : Filter.Select<String>("Section", SECTIONS.map { it.first }.toTypedArray()) {
    val cid: String? get() = SECTIONS[state].second
}

class ListFilter : Filter.Select<String>("Book list", LISTS.map { it.first }.toTypedArray()) {
    val slug: String get() = LISTS[state].second
}
