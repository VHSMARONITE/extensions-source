package eu.kanade.tachiyomi.extension.en.comicbookplus

import keiyoushi.utils.applicationContext
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.sink
import java.io.File
import java.io.IOException
import java.net.URLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/** Serves a page out of a saved download: the page's URL carries the entry name in its fragment. */
class ZipInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val name = request.url.fragment
        if (name == null || request.url.host != DOWNLOAD_HOST) return chain.proceed(request)

        val url = request.url.newBuilder().fragment(null).build()
        val file = ZipStore.fetch(url) { chain.proceed(request.newBuilder().url(url).build()) }
        val bytes = ZipFile(file).use { zip ->
            val entry = zip.getEntry(name) ?: throw IOException("Page $name is missing from the download")
            zip.getInputStream(entry).use { it.readBytes() }
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody(URLConnection.guessContentTypeFromName(name)?.toMediaTypeOrNull()))
            .build()
    }
}

/** Downloaded books and the remembered series names, both kept in the app cache. */
object ZipStore {
    private const val MAX_FILES = 3
    private val locks = ConcurrentHashMap<String, Any>()

    private val dir: File get() = applicationContext.cacheDir.resolve("comicbookplus").apply { mkdirs() }

    private fun fileFor(url: HttpUrl) = dir.resolve((url.queryParameter("f") ?: url.toString().hashCode().toString()) + ".cbz")

    /** The saved download for [url], downloading it with [download] first when it isn't saved yet. */
    fun fetch(url: HttpUrl, download: () -> Response): File {
        val file = fileFor(url)
        synchronized(locks.getOrPut(file.name) { Any() }) {
            if (file.exists() && file.length() > 0) {
                file.setLastModified(System.currentTimeMillis())
                return file
            }
            val part = File(file.path + ".part")
            download().use { response ->
                if (!response.isSuccessful) throw IOException("Download failed with HTTP ${response.code}")
                if (response.header("Content-Type").orEmpty().contains("text/html")) {
                    throw IOException("The site sent a web page instead of the file. Log in with a donor account in WebView.")
                }
                part.sink().buffer().use { it.writeAll(response.body.source()) }
            }
            if (!part.renameTo(file)) throw IOException("Could not save the download")
            prune(file)
        }
        return file
    }

    private fun prune(keep: File) {
        dir.listFiles { f -> f.extension == "cbz" && f != keep }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_FILES - 1)
            ?.forEach { it.delete() }
    }

    private val seriesFile: File get() = dir.resolve("series.tsv")

    fun loadSeries(): ConcurrentHashMap<String, Pair<String, String>> {
        val map = ConcurrentHashMap<String, Pair<String, String>>()
        runCatching {
            seriesFile.takeIf { it.exists() }?.forEachLine { line ->
                val parts = line.split('\t')
                if (parts.size == 3) map[parts[0]] = parts[1] to parts[2]
            }
        }
        return map
    }

    @Synchronized
    fun saveSeries(map: Map<String, Pair<String, String>>) {
        runCatching {
            seriesFile.writeText(map.entries.joinToString("\n") { "${it.key}\t${it.value.first}\t${it.value.second}" })
        }
    }
}
