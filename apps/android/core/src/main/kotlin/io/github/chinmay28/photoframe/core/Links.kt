package io.github.chinmay28.photoframe.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale

/**
 * A share that is text rather than a file: a browser's "share image" hands
 * over the picture's address, not the picture. The links in it are what the
 * app fetches ([LinkFetch]) and sends on as if they had been shared as files.
 */
object SharedText {
    /** More links than this in one share are left out. */
    const val MAX_LINKS = 20

    private val link = Regex("""https?://[^\s<>"'`]+""", RegexOption.IGNORE_CASE)

    /** The http(s) links in [text], in order, each once. */
    fun links(text: String?): List<String> =
        link.findAll(text.orEmpty())
            // Punctuation of the sentence around a link, not of the link.
            .map { it.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}') }
            .filter { runCatching { URL(it).host.isNotEmpty() }.getOrDefault(false) }
            .distinct()
            .take(MAX_LINKS)
            .toList()
}

/** Tells what kind of image a file is from its first bytes. */
object ImageSniff {
    /** How many bytes [mime] needs to see. */
    const val HEAD = 16

    private val heicBrands = setOf("heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs", "mif1", "msf1")
    private val avifBrands = setOf("avif", "avis")

    /** The image type [head] starts, or null when it is none this knows. */
    fun mime(head: ByteArray): String? {
        fun at(offset: Int, vararg bytes: Int) =
            head.size >= offset + bytes.size && bytes.indices.all { (head[offset + it].toInt() and 0xff) == bytes[it] }
        fun text(offset: Int, length: Int) =
            if (head.size >= offset + length) String(head, offset, length, Charsets.ISO_8859_1) else ""
        return when {
            at(0, 0xFF, 0xD8, 0xFF) -> "image/jpeg"
            at(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "image/png"
            text(0, 6) == "GIF87a" || text(0, 6) == "GIF89a" -> "image/gif"
            text(0, 4) == "RIFF" && text(8, 4) == "WEBP" -> "image/webp"
            text(4, 4) == "ftyp" && text(8, 4) in heicBrands -> "image/heic"
            text(4, 4) == "ftyp" && text(8, 4) in avifBrands -> "image/avif"
            else -> null
        }
    }
}

/**
 * Downloads the image behind a shared link to a file on the phone.
 *
 * The phone fetches it, not the frame: the phone is on whatever network the
 * link was shared on, and the frame never goes out to an address someone
 * handed it. Only http(s) is followed, through a few redirects, and only an
 * image is kept: the type is read from the file's first bytes, then from
 * what the server calls it, then from its name ([UploadPlan.decide]), so a
 * link to a web page stops after its first bytes, and nothing larger than
 * the frame accepts is downloaded at all.
 */
object LinkFetch {
    /** The frame's own limit for one photo (internal/api maxUploadFile). */
    const val MAX_BYTES = 40L shl 20
    const val MAX_REDIRECTS = 5

    enum class Problem {
        /** Not an http(s) address, or a redirect to something else. */
        BAD_LINK,

        /** The server answered, but not with the file ([Failed.detail]: the status). */
        HTTP_ERROR,

        /** A web page or other file, not a picture. */
        NOT_AN_IMAGE,

        /** More than [MAX_BYTES]. */
        TOO_LARGE,

        /** Stopped by [download]'s `cancelled`. */
        CANCELLED,
    }

    class Failed(val problem: Problem, val detail: String = "") : IOException("$problem $detail".trim())

    /**
     * What was downloaded: the [file], the [name] the server or the address
     * gave it (null when neither did) and its [mime] type.
     */
    class Fetched(val file: File, val name: String?, val mime: String?)

    /**
     * Fetches [link] into a new file in [dir]. Blocking. Throws [Failed], or
     * the network's own [IOException]; either way it leaves no file behind.
     */
    fun download(
        link: String,
        dir: File,
        userAgent: String = "PhotoframeApp",
        cancelled: () -> Boolean = { false },
        maxBytes: Long = MAX_BYTES,
    ): Fetched {
        var url = httpUrl(link) ?: throw Failed(Problem.BAD_LINK)
        repeat(MAX_REDIRECTS + 1) {
            if (cancelled()) throw Failed(Problem.CANCELLED)
            val c = url.openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 10_000
                c.readTimeout = 30_000
                // Followed by hand, so that each hop is checked and counted.
                c.instanceFollowRedirects = false
                c.setRequestProperty("Accept", "image/*,*/*;q=0.5")
                c.setRequestProperty("User-Agent", userAgent)
                val code = c.responseCode
                if (code in 300..399 && code != HttpURLConnection.HTTP_NOT_MODIFIED) {
                    val next = c.getHeaderField("Location")?.let { runCatching { URL(url, it) }.getOrNull() }
                    url = next?.let { httpUrl(it.toString()) } ?: throw Failed(Problem.BAD_LINK)
                    return@repeat
                }
                if (code != HttpURLConnection.HTTP_OK) throw Failed(Problem.HTTP_ERROR, "HTTP $code")
                if (c.contentLengthLong > maxBytes) throw Failed(Problem.TOO_LARGE)
                val name = nameFrom(url, c.getHeaderField("Content-Disposition"))
                return c.inputStream.use { save(it, dir, name, c.contentType, cancelled, maxBytes) }
            } finally {
                c.disconnect()
            }
        }
        throw Failed(Problem.BAD_LINK, "too many redirects")
    }

    private fun save(input: InputStream, dir: File, name: String?, serverType: String?, cancelled: () -> Boolean, maxBytes: Long): Fetched {
        val head = input.readNBytes(ImageSniff.HEAD)
        val mime = ImageSniff.mime(head) ?: serverType?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim()?.ifEmpty { null }
        if (UploadPlan.decide(name, mime) == UploadAs.REFUSE) throw Failed(Problem.NOT_AN_IMAGE)
        dir.mkdirs()
        val file = File.createTempFile("link", ".img", dir)
        try {
            file.outputStream().use { out ->
                out.write(head)
                var total = head.size.toLong()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (cancelled()) throw Failed(Problem.CANCELLED)
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw Failed(Problem.TOO_LARGE)
                    out.write(buf, 0, n)
                }
            }
            return Fetched(file, name, mime)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    private fun httpUrl(s: String): URL? = runCatching { URL(s.trim()) }.getOrNull()
        ?.takeIf { (it.protocol.equals("http", true) || it.protocol.equals("https", true)) && it.host.isNotEmpty() }

    private val dispositionName = Regex("""filename\*?\s*=\s*(?:UTF-8''|utf-8'')?"?([^";]+)"?""")

    /**
     * The file's name: the one the server sends it under, else the last
     * part of the address. Null when that is empty.
     */
    fun nameFrom(url: URL, contentDisposition: String?): String? {
        val raw = contentDisposition?.let { dispositionName.find(it)?.groupValues?.get(1)?.trim() }?.ifEmpty { null }
            ?: url.path.substringAfterLast('/')
        val decoded = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
        return FileNames.sanitize(decoded, fallback = "").ifEmpty { null }
    }
}
