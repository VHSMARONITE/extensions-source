package eu.kanade.tachiyomi.extension.en.comicbookplus

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstance
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParseDate
import keiyoushi.zip.dataRange
import keiyoushi.zip.range
import keiyoushi.zip.zipDirectory
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Two kinds of entries, told apart by SManga.url:
 *  - "cid=<id>"  : a title/series page; its issue rows become chapters.
 *  - "dlid=<id>" : a standalone book; one chapter.
 * SChapter.url is always the book's dlid.
 */
@Source
abstract class ComicBookPlus : KeiSource() {

    // One site page per second at most; the download host is not limited.
    override fun OkHttpClient.Builder.configureClient() = rateLimit(1) { it.host == baseUrl.toHttpUrl().host }
        .addInterceptor(ZipInterceptor())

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
    // One request per screen: books are shown as they are listed, each opening as a single chapter.
    private suspend fun feedPage(slug: String, page: Int): MangasPage {
        val document = client.get("$baseUrl/?cbplus=${slug}_l_s_${page - 1}", Fetch.DOCUMENT).asJsoup()
        val books = document.select("a > img[alt^='Cover For ']").mapNotNull { img ->
            val id = DLID.find(img.parent()?.attr("href").orEmpty())?.groupValues?.get(1) ?: return@mapNotNull null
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

    // Section pages (Comic Books, Pulp Magazines, ...) show one block per group. Each block lists its
    // titles as "Name (count)" links; a block without any is itself a title.
    private suspend fun sectionTitles(cid: String): List<SManga> {
        val document = client.get("$baseUrl/?cid=$cid", Fetch.DOCUMENT).asJsoup()
        return document.select("a[href*='cid='] > img[alt^='Thumbnail for ']").flatMap { img ->
            val block = blockOf(img)
            val blockName = img.attr("alt").removePrefix("Thumbnail for ")
            val thumbnail = img.absUrl("src")
            val titleLinks = block.select("a[href*='cid=']").filter { COUNT_SUFFIX.containsMatchIn(it.text()) }

            val own = listOfNotNull(titleEntry(img.parent()?.attr("href").orEmpty(), blockName, thumbnail))
            val subTitles = titleLinks.mapNotNull { link ->
                val name = link.text().replace(COUNT_SUFFIX, "")
                titleEntry(link.attr("href"), if (name == "One Shots") "$blockName One Shots" else name, null)
            }
            own + subTitles
        }.distinctBy { it.url }
    }

    // Smallest ancestor of a block's thumbnail that still holds only that one block.
    private fun blockOf(img: Element): Element {
        var block: Element = img
        while (true) {
            val parent = block.parent() ?: return block
            if (parent.select("img[alt^='Thumbnail for ']").size > 1) return block
            block = parent
        }
    }

    private fun titleEntry(href: String, name: String, thumbnail: String?): SManga? {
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
            thumbnailUrl = document.meta("og:image"),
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
        val blurb = document.meta("description").orEmpty()
        val details = SManga(
            url = manga.url,
            title = manga.title,
            thumbnailUrl = document.meta("og:image"),
            author = parseTitle(document).second?.takeIf { it != "Unknown" },
            description = blurb.ifEmpty { null },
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
            thumbnailUrl = document.meta("og:image"),
            author = publisher,
            genres = document.labeled("Categories:")?.select("a")?.map { it.text() }.orEmpty(),
            description = listOfNotNull(
                about,
                document.meta("description"),
                history?.text()?.let { "Publication history: $it" },
            ).joinToString("\n\n").ifEmpty { null },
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

    // Donor accounts get a download link on every book page. The CBZ behind it is read in place
    // with range requests, so only the pages actually viewed are transferred.
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        val link = document.selectFirst("a[href*='/dload/']")?.absUrl("href")
            ?: throw IOException("No download link found. Log in with a donor account: open this source in WebView and sign in.")
        val directory = try {
            client.zipDirectory(link)
        } catch (e: IOException) {
            throw IOException("Could not read the download (${e.message}). Make sure you are logged in as a donor.")
        }
        return directory.entries
            .filter { entry -> IMAGE_EXTENSIONS.any { entry.name.lowercase().endsWith(it) } }
            .sortedWith { a, b -> naturalCompare(a.name, b.name) }
            .mapIndexed { index, entry ->
                val image = ZipImage(entry.name, entry.localHeaderOffset, entry.compressedSize, entry.method, entry.localHeaderAllowance)
                Page(index, imageUrl = "$link#${image.toJsonString()}")
            }
    }

    // Mihon resumes a stopped download with a Range of its own unless the request already has one
    override fun getImageRequest(page: Page): Request {
        val request = super.getImageRequest(page)
        val fragment = request.url.fragment?.takeIf { request.url.host == DOWNLOAD_HOST } ?: return request
        return request.newBuilder().range(fragment.parseAs<ZipImage>().dataRange()).build()
    }

    private fun naturalCompare(a: String, b: String): Int {
        val x = NUMBER_SPLIT.findAll(a.lowercase()).map { it.value }.toList()
        val y = NUMBER_SPLIT.findAll(b.lowercase()).map { it.value }.toList()
        for (i in 0 until minOf(x.size, y.size)) {
            val p = x[i]
            val q = y[i]
            val c = if (p[0].isDigit() && q[0].isDigit()) p.toBigInteger().compareTo(q.toBigInteger()) else p.compareTo(q)
            if (c != 0) return c
        }
        return x.size.compareTo(y.size)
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
        val raw = document.meta("og:title") ?: document.title()
        val match = TITLE.matchEntire(raw) ?: return raw.removeSuffix(" - Comic Book Plus") to null
        return match.groupValues[1] to match.groupValues[2].ifEmpty { null }
    }

    private fun Document.meta(key: String): String? =
        selectFirst("meta[property=$key], meta[name=$key]")?.attr("content")?.takeIf { it.isNotBlank() }

    // Value cell that follows a "Label:" cell in the info table.
    private fun Document.labeled(label: String): Element? =
        select("td, th").firstOrNull { it.text().trim() == label }?.nextElementSibling()

    companion object {
        private const val PAGE_SIZE = 30
        private val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp", ".gif")
        private val NUMBER_SPLIT = Regex("""\d+|\D+""")

        private val CID = Regex("""cid=(\d+)""")
        private val DLID = Regex("""dlid=(\d+)""")
        private val PAGE_OF = Regex("""(\d+) of (\d+)\s*$""")
        private val COUNT_SUFFIX = Regex("""\s*\(\d+\)$""")
        private val PAGES_SUFFIX = Regex("""\s\d+ pages?$""")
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

const val DOWNLOAD_HOST = "box01.comicbookplus.com"

// Image page inside a CBZ, carried in the page URL's fragment for ZipInterceptor
@Serializable
class ZipImage(
    val name: String,
    val offset: Long,
    val compressedSize: Long,
    val method: Int,
    val localHeaderAllowance: Int,
) {
    fun dataRange() = dataRange(offset, compressedSize, localHeaderAllowance)
}
