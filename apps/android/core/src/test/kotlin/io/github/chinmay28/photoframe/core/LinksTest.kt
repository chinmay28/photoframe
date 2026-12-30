package io.github.chinmay28.photoframe.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.net.URL

class LinksTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var base: String
    private lateinit var dir: File

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(2000) { it.toByte() }
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(100)

    private fun serve(path: String, handler: (HttpExchange) -> Unit) {
        server.createContext(path) { x -> x.use { handler(it) } }
    }

    private fun HttpExchange.send(body: ByteArray, type: String?, code: Int = 200) {
        if (type != null) responseHeaders.add("Content-Type", type)
        sendResponseHeaders(code, body.size.toLong().takeIf { it > 0 } ?: -1)
        if (body.isNotEmpty()) responseBody.write(body)
    }

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
        dir = tmp.newFolder("share")
    }

    @After
    fun stop() = server.stop(0)

    private fun problem(link: String, maxBytes: Long = LinkFetch.MAX_BYTES): LinkFetch.Problem = try {
        LinkFetch.download(link, dir, maxBytes = maxBytes)
        fail("$link was downloaded")
        throw AssertionError()
    } catch (e: LinkFetch.Failed) {
        assertEquals("a failed download left a file behind", emptyList<String>(), dir.list()!!.toList())
        e.problem
    }

    @Test
    fun findsTheLinksInSharedText() {
        assertEquals(
            listOf("https://example.com/a.jpg", "http://10.0.0.2:2283/photo?id=1&size=full"),
            SharedText.links("Look at this (https://example.com/a.jpg). And http://10.0.0.2:2283/photo?id=1&size=full, and https://example.com/a.jpg!"),
        )
        assertEquals(listOf("HTTPS://Example.com/x"), SharedText.links("HTTPS://Example.com/x"))
        assertEquals(emptyList<String>(), SharedText.links("see ftp://example.com/a.jpg or file:///sdcard/a.jpg, or https://"))
        assertEquals(emptyList<String>(), SharedText.links(null))
        assertEquals(SharedText.MAX_LINKS, SharedText.links((1..50).joinToString(" ") { "https://example.com/$it.jpg" }).size)
    }

    @Test
    fun tellsImagesByTheirFirstBytes() {
        assertEquals("image/jpeg", ImageSniff.mime(jpeg))
        assertEquals("image/png", ImageSniff.mime(png))
        assertEquals("image/gif", ImageSniff.mime("GIF89a....".toByteArray()))
        assertEquals("image/webp", ImageSniff.mime("RIFF\u0001\u0002\u0003\u0004WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("image/heic", ImageSniff.mime("\u0000\u0000\u0000\u0018ftypheic\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("image/avif", ImageSniff.mime("\u0000\u0000\u0000\u001cftypavif\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)))
        assertNull(ImageSniff.mime("<!doctype html><html>".toByteArray()))
        assertNull(ImageSniff.mime("\u0000\u0000\u0000\u0018ftypisom\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1))) // a video
        assertNull(ImageSniff.mime(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        assertNull(ImageSniff.mime(ByteArray(0)))
    }

    @Test
    fun downloadsAnImageWithItsNameAndType() {
        serve("/pics/Beach Day.jpg") { it.send(jpeg, "image/jpeg") }
        val got = LinkFetch.download("$base/pics/Beach%20Day.jpg?size=full", dir)
        assertArrayEquals(jpeg, got.file.readBytes())
        assertEquals("Beach Day.jpg", got.name)
        assertEquals("image/jpeg", got.mime)
        assertEquals(dir, got.file.parentFile)
    }

    // What the file is decides, not what the server or the address call it.
    @Test
    fun theBytesDecideTheType() {
        serve("/api/assets/42/original") { it.send(png, "application/octet-stream") }
        serve("/wrong.jpg") { it.send(png, "image/jpeg") }
        val nameless = LinkFetch.download("$base/api/assets/42/original", dir)
        assertEquals("image/png", nameless.mime)
        assertEquals("original.png", UploadPlan.nameFor(nameless.name, nameless.mime, UploadPlan.decide(nameless.name, nameless.mime)))
        val wrong = LinkFetch.download("$base/wrong.jpg", dir)
        assertEquals("wrong.png", UploadPlan.nameFor(wrong.name, wrong.mime, UploadPlan.decide(wrong.name, wrong.mime)))
    }

    // An image the bytes don't give away is taken on the server's word, to
    // be converted on the phone like any other the frame can't read.
    @Test
    fun theServersTypeStandsWhenTheBytesSayNothing() {
        serve("/scan") { it.send("II*\u0000".toByteArray() + ByteArray(50), "image/tiff; charset=binary") }
        val got = LinkFetch.download("$base/scan", dir)
        assertEquals("image/tiff", got.mime)
        assertEquals(UploadAs.JPEG, UploadPlan.decide(got.name, got.mime))
    }

    @Test
    fun aNameTheServerSendsWins() {
        serve("/download") {
            it.responseHeaders.add("Content-Disposition", """attachment; filename="IMG_0042.png"""")
            it.send(png, "image/png")
        }
        assertEquals("IMG_0042.png", LinkFetch.download("$base/download", dir).name)
        assertEquals("Café.jpg", LinkFetch.nameFrom(URL("$base/x"), "attachment; filename*=UTF-8''Caf%C3%A9.jpg"))
        assertEquals("a+b.jpg", LinkFetch.nameFrom(URL("$base/dir/a+b.jpg"), null))
        assertEquals("passwd", LinkFetch.nameFrom(URL("$base/x"), """inline; filename="../../etc/passwd""""))
        assertNull(LinkFetch.nameFrom(URL("$base/"), null))
    }

    @Test
    fun followsRedirectsButOnlySoFarAndOnlyHttp() {
        serve("/a.jpg") { it.send(jpeg, "image/jpeg") }
        serve("/moved") { it.responseHeaders.add("Location", "/a.jpg"); it.send(ByteArray(0), null, 302) }
        serve("/loop") { it.responseHeaders.add("Location", "/loop"); it.send(ByteArray(0), null, 301) }
        serve("/file") { it.responseHeaders.add("Location", "file:///etc/passwd"); it.send(ByteArray(0), null, 302) }
        serve("/nowhere") { it.send(ByteArray(0), null, 302) }
        val got = LinkFetch.download("$base/moved", dir)
        assertArrayEquals(jpeg, got.file.readBytes())
        assertEquals("a.jpg", got.name)
        got.file.delete()
        assertEquals(LinkFetch.Problem.BAD_LINK, problem("$base/loop"))
        assertEquals(LinkFetch.Problem.BAD_LINK, problem("$base/file"))
        assertEquals(LinkFetch.Problem.BAD_LINK, problem("$base/nowhere"))
    }

    @Test
    fun refusesWhatIsNotAnImage() {
        serve("/album") { it.send("<!doctype html><html><body>An album</body></html>".toByteArray(), "text/html; charset=utf-8") }
        serve("/clip.mp4") { it.send("\u0000\u0000\u0000\u0018ftypisom".toByteArray(Charsets.ISO_8859_1) + ByteArray(50), "video/mp4") }
        serve("/gone.jpg") { it.send("no".toByteArray(), "text/plain", 404) }
        assertEquals(LinkFetch.Problem.NOT_AN_IMAGE, problem("$base/album"))
        assertEquals(LinkFetch.Problem.NOT_AN_IMAGE, problem("$base/clip.mp4"))
        assertEquals(LinkFetch.Problem.HTTP_ERROR, problem("$base/gone.jpg"))
        assertEquals(LinkFetch.Problem.BAD_LINK, problem("file:///sdcard/DCIM/a.jpg"))
        assertEquals(LinkFetch.Problem.BAD_LINK, problem("content://media/external/images/media/1"))
        assertEquals(LinkFetch.Problem.BAD_LINK, problem("not a link"))
    }

    @Test
    fun stopsAtTheSizeLimit() {
        serve("/big.jpg") { it.send(jpeg, "image/jpeg") }
        // Length unknown until it has been read: a chunked answer.
        serve("/stream.jpg") {
            it.responseHeaders.add("Content-Type", "image/jpeg")
            it.sendResponseHeaders(200, 0)
            it.responseBody.write(jpeg)
        }
        assertEquals(LinkFetch.Problem.TOO_LARGE, problem("$base/big.jpg", maxBytes = 1000))
        assertEquals(LinkFetch.Problem.TOO_LARGE, problem("$base/stream.jpg", maxBytes = 1000))
        assertEquals(jpeg.size.toLong(), LinkFetch.download("$base/stream.jpg", dir, maxBytes = jpeg.size.toLong()).file.length())
    }

    @Test
    fun stopsWhenCancelled() {
        serve("/a.jpg") { it.send(jpeg, "image/jpeg") }
        try {
            LinkFetch.download("$base/a.jpg", dir, cancelled = { true })
            fail("downloaded although cancelled")
        } catch (e: LinkFetch.Failed) {
            assertEquals(LinkFetch.Problem.CANCELLED, e.problem)
        }
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    // The frame's own limit for one photo: larger would be downloaded only
    // to be refused.
    @Test
    fun theSizeLimitIsTheFrames() {
        val go = File("../../../internal/api/upload.go").readText()
        val mb = Regex("""maxUploadFile\s*=\s*(\d+) << 20""").find(go)!!.groupValues[1].toLong()
        assertEquals(mb shl 20, LinkFetch.MAX_BYTES)
    }
}
