package eu.kanade.tachiyomi.extension.en.comicbookplus

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import keiyoushi.utils.applicationContext
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.sink
import okio.source
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * Serves a page out of a saved download. The page URL's fragment says where the page is:
 * "z:<entry>" in a ZIP, "f:<file>" in an unpacked archive, "p:<n>" for page n of a PDF.
 */
class ZipInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val fragment = request.url.fragment
        if (fragment == null || request.url.host != DOWNLOAD_HOST) return chain.proceed(request)

        val url = request.url.newBuilder().fragment(null).build()
        val slow = chain.withReadTimeout(3, TimeUnit.MINUTES).withWriteTimeout(3, TimeUnit.MINUTES)
        val file = ZipStore.fetch(url) { slow.proceed(request.newBuilder().url(url).build()) }
        val name = fragment.substringAfter(':')

        val body: ResponseBody = when (fragment.substringBefore(':')) {
            "z" -> ZipFile(file).use { zip ->
                val entry = zip.getEntry(name) ?: throw IOException("Page $name is missing from the download")
                zip.getInputStream(entry).use { it.readBytes() }
            }.toResponseBody(imageType(name))

            "f" -> File(ZipStore.unpacked(file).first, name).source().buffer().asResponseBody(imageType(name))

            "p" -> ZipStore.renderPdfPage(file, name.toInt()).toResponseBody(JPEG)

            else -> throw IOException("Unknown page address")
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()
    }
}

private val JPEG = "image/jpeg".toMediaType()

private val IMAGE_TYPES = mapOf(
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "png" to "image/png",
    "gif" to "image/gif",
    "webp" to "image/webp",
    "avif" to "image/avif",
    "bmp" to "image/bmp",
)

private val String.extension get() = substringAfterLast('.', "").lowercase()

// Images, leaving out macOS resource forks and hidden files
private fun String.isImage() = extension in IMAGE_TYPES && split('/').none { it.startsWith('.') || it == "__MACOSX" }

private fun imageType(name: String) = (IMAGE_TYPES[name.extension] ?: "image/jpeg").toMediaType()

/** Downloaded books in the app cache, whatever their format, and the remembered series names. */
object ZipStore {
    private const val MAX_FILES = 3
    private const val BLOCK_SIZE = 10240L
    private const val MAX_WIDTH = 2000f
    private const val MAX_SCALE = 3f
    private val locks = ConcurrentHashMap<String, Any>()

    private val NUMBER_SPLIT = Regex("\\d+|\\D+")
    private val WHITESPACE = Regex("\\s+")

    private val dir: File get() = applicationContext.cacheDir.resolve("comicbookplus").apply { mkdirs() }

    private fun lock(file: File) = locks.getOrPut(file.name) { Any() }

    private fun fileFor(url: HttpUrl) = dir.resolve((url.queryParameter("f") ?: url.toString().hashCode().toString()) + ".book")

    /** The saved download for [url], downloading it with [download] first when it isn't saved yet. */
    fun fetch(url: HttpUrl, download: () -> Response): File {
        val file = fileFor(url)
        synchronized(lock(file)) {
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
            if (kind(file) == Kind.HTML) {
                val reason = describe(file)
                file.delete()
                throw IOException("The site sent a web page instead of the file ($reason). Log in with a donor account in WebView.")
            }
            prune(file)
        }
        return file
    }

    private enum class Kind { ZIP, PDF, HTML, ARCHIVE }

    private fun header(file: File): String = file.inputStream().use { input ->
        val bytes = ByteArray(200)
        String(bytes, 0, maxOf(input.read(bytes), 0), Charsets.ISO_8859_1)
    }

    private fun kind(file: File): Kind {
        val head = header(file)
        return when {
            head.startsWith("PK") -> Kind.ZIP
            head.startsWith("%PDF") -> Kind.PDF
            head.trimStart().startsWith("<") -> Kind.HTML
            else -> Kind.ARCHIVE // RAR, 7z, tar, ...: left to libarchive
        }
    }

    /** The page addresses of a saved book, in reading order. */
    fun pages(file: File): List<String> = when (kind(file)) {
        Kind.ZIP -> ZipFile(file).use { zip ->
            zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.filter { it.isImage() }.toList()
        }.sortedWith { a, b -> naturalCompare(a, b) }.map { "z:$it" }

        Kind.PDF -> (0 until file.openPdf { it.pageCount }).map { "p:$it" }

        Kind.ARCHIVE -> unpacked(file).second.map { "f:$it" }

        Kind.HTML -> throw IOException("The download is a web page")
    }

    /** A saved archive's images unpacked under their page numbers, and their names in page order. */
    fun unpacked(file: File): Pair<File, List<String>> {
        val target = File(file.path + ".d")
        synchronized(lock(file)) {
            if (!target.exists()) {
                val part = File(file.path + ".d.part")
                part.deleteRecursively()
                part.mkdirs()
                try {
                    val names = mutableListOf<String>()
                    readArchive(file) { name, write ->
                        if (name.isImage()) {
                            write(File(part, "${names.size}"))
                            names += name
                        }
                    }
                    names.withIndex().sortedWith { a, b -> naturalCompare(a.value, b.value) }.forEachIndexed { page, (index, name) ->
                        File(part, "$index").renameTo(File(part, "$page.${name.extension}"))
                    }
                    if (!part.renameTo(target)) throw IOException("Could not unpack the download")
                } finally {
                    part.deleteRecursively()
                }
            }
        }
        return target to target.list()!!.sortedBy { it.substringBefore('.').toInt() }
    }

    private fun readArchive(file: File, onEntry: (name: String, write: (File) -> Unit) -> Unit) {
        val archive = Archive.readNew()
        try {
            Archive.setCharset(archive, Charsets.UTF_8.name().encodeToByteArray())
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatAll(archive)
            Archive.readOpenFileName(archive, file.absolutePath.encodeToByteArray(), BLOCK_SIZE)
            while (true) {
                val entry = Archive.readNextHeader(archive).takeIf { it != 0L } ?: break
                if (ArchiveEntry.filetype(entry) != ArchiveEntry.AE_IFREG) continue
                val name = ArchiveEntry.pathnameUtf8(entry) ?: ArchiveEntry.pathname(entry)?.decodeToString() ?: continue
                onEntry(name) { target ->
                    ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use {
                        Archive.readDataIntoFd(archive, it.fd)
                    }
                }
            }
        } finally {
            Archive.readFree(archive)
        }
    }

    fun renderPdfPage(file: File, index: Int): ByteArray = file.openPdf { renderer ->
        renderer.openPage(index).use { page ->
            val scale = minOf(MAX_SCALE, MAX_WIDTH / page.width)
            val bitmap = Bitmap.createBitmap((page.width * scale).toInt(), (page.height * scale).toInt(), Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    private fun <T> File.openPdf(block: (PdfRenderer) -> T): T {
        val descriptor = ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY)
        return descriptor.use { PdfRenderer(it).use(block) }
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

        /** A short description of what a saved file actually is, for error messages. */
    fun describe(file: File): String {
        val head = header(file)
        val kind = when {
            head.startsWith("PK") -> "ZIP"
            head.startsWith("Rar!") -> "RAR archive"
            head.startsWith("7z") -> "7z archive"
            head.startsWith("%PDF") -> "PDF"
            head.trimStart().startsWith("<") -> "web page: " + head.replace(WHITESPACE, " ").take(120)
            else -> "unknown, starts with " + head.take(8).map { it.code }.joinToString(" ") { "%02x".format(it) }
        }
        return "$kind, ${file.length()} bytes"
    }

    private fun prune(keep: File) {
        dir.listFiles { f -> f.extension == "book" && f != keep }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_FILES - 1)
            ?.forEach {
                File(it.path + ".d").deleteRecursively()
                it.delete()
            }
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
