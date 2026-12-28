package eu.kanade.tachiyomi.extension.en.comicbookplus
 
import eu.kanade.tachiyomi.source.model.Filter
 
// Top-level sections from the site's main navigation. Old Time Radio and
// Vintage Movies & TV are left out because they are audio/video.
internal val SECTIONS = listOf<Pair<String, String?>>(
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
 
Claude finished the response
