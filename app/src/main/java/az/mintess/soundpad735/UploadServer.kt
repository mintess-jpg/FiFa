package az.mintess.soundpad735

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class UploadServer(
    private val dir: File,
    private val pin: String,
    private val page: String,
    private val action: (String, String) -> String
) {
    @Volatile private var server: ServerSocket? = null
    private val slots = java.util.concurrent.Semaphore(8)
    private val upload = java.util.concurrent.Semaphore(1)
    private var failures = 0
    private var lockedUntil = 0L

    @Synchronized private fun valid(value: String?): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < lockedUntil) return false
        if (value == pin) return true
        if (++failures >= 8) { lockedUntil = now + 30000; failures = 0 }
        return false
    }

    fun start(port: Int = 8080) {
        if (server != null) return
        val s = ServerSocket(port)
        server = s
        thread(isDaemon = true) {
            while (!s.isClosed) {
                try {
                    val c = s.accept()
                    if (!slots.tryAcquire()) c.close() else thread(isDaemon = true) {
                        try { handle(c) } finally { slots.release() }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    val running: Boolean get() = server != null

    private fun handle(sock: Socket) {
        sock.use { s ->
            try {
                s.soTimeout = 15000
                val input = s.getInputStream().buffered()
                val out = s.getOutputStream()
                val head = readHeaders(input) ?: return
                val lines = head.split("\r\n")
                val reqLine = lines.firstOrNull()?.split(" ") ?: return
                if (reqLine.size < 2) return
                val method = reqLine[0]
                val path = reqLine[1].substringBefore('?')
                val headers = HashMap<String, String>()
                for (l in lines.drop(1)) {
                    val i = l.indexOf(':')
                    if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                if (method == "GET" && path == "/") {
                    respond(out, 200, page)
                    return
                }
                if (method != "POST" || !running || !valid(headers["x-pin"])) {
                    respond(out, 403, "PIN səhvdir və ya müvəqqəti bloklanıb.")
                    return
                }
                val name = java.net.URLDecoder.decode(headers["x-name"] ?: "", "UTF-8")
                when (path) {
                    "/upload" -> {
                        val len = headers["content-length"]?.toLongOrNull() ?: 0L
                        if (len !in 1L..262144000L || !upload.tryAcquire()) {
                            respond(out, 400, "Maksimum 250 MB. Eyni anda bir fayl göndər.")
                            return
                        }
                        try {
                            val saved = save(input, len, name)
                            action("/uploaded", saved)
                            respond(out, 200, saved)
                        } catch (e: Exception) {
                            respond(out, 400, "Oxunmadı. Audio faylı və ya AAC səsli MP4/MOV seç.")
                        } finally { upload.release() }
                    }
                    "/list", "/play", "/star", "/stop" -> respond(out, 200, action(path, name))
                    else -> respond(out, 404, "Tapılmadı")
                }
            } catch (_: Exception) {}
        }
    }

    private fun save(input: InputStream, size: Long, name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        val base = name.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N} _-]"), "_")
            .take(55).trim().ifBlank { "Siqnal" }
        val temp = File.createTempFile("incoming", ".tmp", dir.parentFile)
        val audio = File.createTempFile("audio", ".m4a", dir.parentFile)
        try {
            temp.outputStream().use { out ->
                val buf = ByteArray(65536)
                var left = size
                while (left > 0 && running) {
                    val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    check(n > 0)
                    out.write(buf, 0, n)
                    left -= n
                }
                check(left == 0L)
            }
            val ex = android.media.MediaExtractor()
            val video: Boolean
            try {
                ex.setDataSource(temp.path)
                val tracks = (0 until ex.trackCount).map { ex.getTrackFormat(it) }
                val types = tracks.map { it.getString("mime").orEmpty() }
                val index = types.indexOfFirst { it.startsWith("audio/") }
                require(index >= 0)
                video = types.any { it.startsWith("video/") } || ext in setOf("mp4","mov","m4v","3gp","mkv")
                if (video) {
                    require(types[index] == "audio/mp4a-latm")
                    ex.selectTrack(index)
                    val mux = android.media.MediaMuxer(audio.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    try {
                        val dest = mux.addTrack(tracks[index])
                        mux.start()
                        val buf = java.nio.ByteBuffer.allocateDirect(1024 * 1024)
                        val info = android.media.MediaCodec.BufferInfo()
                        val start = ex.sampleTime
                        require(start >= 0)
                        while (running && ex.sampleTime >= 0) {
                            buf.clear()
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0) break
                            info.set(0, n, ex.sampleTime - start, ex.sampleFlags and 1)
                            mux.writeSampleData(dest, buf, info)
                            if (!ex.advance()) break
                        }
                        mux.stop()
                    } finally { mux.release() }
                } else require(ext in setOf("mp3","wav","m4a","ogg","aac","flac","opus"))
            } finally { ex.release() }
            val suffix = if (video) "m4a" else ext
            var target = File(dir, "$base.$suffix")
            var i = 2
            while (target.exists()) target = File(dir, "$base (${i++}).$suffix")
            check(running && (if (video) audio else temp).renameTo(target))
            return target.name
        } finally { temp.delete(); audio.delete() }
    }
    private fun readHeaders(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (buf.size() < 16384) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
        }
        return buf.toString("ISO-8859-1").trimEnd()
    }

    private fun respond(out: OutputStream, code: Int, html: String) {
        val b = html.toByteArray(Charsets.UTF_8)
        val status = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; else -> "Not Found" }
        out.write(
            ("HTTP/1.1 $code $status\r\nContent-Type: ${if (html === page) "text/html" else "text/plain"}; charset=utf-8\r\nCache-Control: no-store\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff\r\n" +
                "Content-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray()
        )
        out.write(b)
        out.flush()
    }
}

