package com.local.motioncam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 局域网查看：一个极简 HTTP 服务，只接受局域网地址的访问，并要求访问码。
 * 提供实时画面（MJPEG）、片段列表和片段播放（支持拖动进度，即 Range 请求）。
 */
class LanServer(
    private val context: Context,
    private val keyProvider: () -> String,
    private val statusProvider: () -> String,
) {
    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(THREADS)
    /** 同时处理的连接数上限：局域网里任何人都能连，不设上限会被连接数拖垮 */
    private val slots = java.util.concurrent.Semaphore(THREADS)
    private val sockets = java.util.concurrent.CopyOnWriteArrayList<Socket>()
    private val liveClients = AtomicInteger(0)
    private val frameLock = Object()
    @Volatile private var frame: ByteArray? = null
    @Volatile private var frameSeq = 0L
    @Volatile private var lastFrameAt = 0L

    private class Session(val key: String, val expiresAt: Long)
    private class Failure(var count: Int = 0, var lockedUntil: Long = 0L)

    /** 会话只存在内存里：服务重启后需要重新输入访问码 */
    private val sessions = HashMap<String, Session>()
    private val failures = HashMap<String, Failure>()
    private val random = java.security.SecureRandom()

    val running get() = server != null

    fun start() {
        if (server != null) return
        val s = ServerSocket(PORT)
        server = s
        pool.execute {
            while (!s.isClosed) {
                val socket = try { s.accept() } catch (e: Exception) { break }
                if (!slots.tryAcquire()) {
                    // 忙不过来就直接断开，不让连接排队占着资源
                    try { socket.close() } catch (_: Exception) {}
                    continue
                }
                sockets.add(socket)
                pool.execute { handle(socket) }
            }
        }
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        // 断开所有连接，否则卡在实时画面上的线程会在服务销毁后一直留着
        sockets.forEach { try { it.close() } catch (_: Exception) {} }
        sockets.clear()
        synchronized(frameLock) { frameLock.notifyAll() }
    }

    /** 有人在看实时画面且距上一帧超过间隔时才需要编码新帧 */
    fun wantsFrame(): Boolean =
        liveClients.get() > 0 && System.currentTimeMillis() - lastFrameAt >= LIVE_INTERVAL_MS

    fun offer(image: ImageProxy) {
        lastFrameAt = System.currentTimeMillis()
        val jpeg = try { toJpeg(image) } catch (e: Exception) { return }
        synchronized(frameLock) {
            frame = jpeg
            frameSeq++
            frameLock.notifyAll()
        }
    }

    // ---------------- HTTP ----------------

    private fun handle(socket: Socket) {
        try {
            socket.use { sock ->
                try {
                if (!isLocal(sock.inetAddress)) return
                sock.soTimeout = 15_000
                val input = sock.getInputStream()
                val out = sock.getOutputStream()
                val requestLine = readLine(input) ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0) ?: return
                val target = parts.getOrNull(1) ?: return
                val path = target.substringBefore('?')
                val ip = sock.inetAddress.hostAddress ?: ""
                if (path == "/login") {
                    login(method, ip, headers, input, out)
                    return
                }
                route(path, headers, out)
                } catch (_: Exception) {
                }
            }
        } finally {
            sockets.remove(socket)
            slots.release()
        }
    }

    /** 访问码只接受 POST 表单提交（不会留在浏览器历史和地址栏里），按 IP 限制失败次数 */
    private fun login(method: String, ip: String, headers: Map<String, String>, input: InputStream, out: OutputStream) {
        if (method != "POST") {
            writeHtml(out, 200, LanPage.login(error = null))
            return
        }
        val now = System.currentTimeMillis()
        val wait = synchronized(failures) { (failures[ip]?.lockedUntil ?: 0L) - now }
        if (wait > 0) {
            writeHtml(out, 429, LanPage.login(error = "尝试次数过多，请 ${(wait + 999) / 1000} 秒后再试"))
            return
        }
        val len = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 1024) ?: 0
        val body = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(body, read, len - read)
            if (n < 0) break
            read += n
        }
        val key = parseQuery(String(body, 0, read, Charsets.UTF_8))["key"]?.trim() ?: ""
        val current = keyProvider()
        if (constantEquals(key, current)) {
            synchronized(failures) { failures.remove(ip) }
            val token = newSessionToken()
            synchronized(sessions) {
                sessions.entries.removeIf { it.value.expiresAt < now }
                sessions[token] = Session(current, now + SESSION_MS)
            }
            writeHead(out, 303, "text/plain", 0, listOf(
                "Location: /",
                "Set-Cookie: $COOKIE=$token; Path=/; HttpOnly; SameSite=Strict; Max-Age=${SESSION_MS / 1000}"
            ))
        } else {
            val n = synchronized(failures) {
                val f = failures.getOrPut(ip) { Failure() }
                f.count++
                f.lockedUntil = now + Settings.pinLockoutMs(f.count)
                if (failures.size > 256) failures.entries.removeIf { it.value.lockedUntil < now && it.key != ip }
                f.count
            }
            val left = Settings.PIN_FREE_ATTEMPTS - n
            writeHtml(out, 403, LanPage.login(
                error = if (left > 0) "访问码错误，再错 $left 次将暂时锁定" else "访问码错误，已暂时锁定"
            ))
        }
    }

    /** 会话令牌有效：存在、未过期、且签发后访问码没有重新生成过 */
    private fun validSession(token: String): Boolean {
        if (token.isEmpty()) return false
        val key = keyProvider()
        val now = System.currentTimeMillis()
        return synchronized(sessions) {
            val s = sessions[token] ?: return@synchronized false
            if (s.expiresAt < now || !constantEquals(s.key, key)) {
                sessions.remove(token)
                false
            } else true
        }
    }

    private fun newSessionToken(): String {
        val b = ByteArray(24).also { random.nextBytes(it) }
        return android.util.Base64.encodeToString(b, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
    }

    private fun route(path: String, headers: Map<String, String>, out: OutputStream) {
        val token = headers["cookie"]?.split(";")?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$COOKIE=") }?.removePrefix("$COOKIE=") ?: ""
        if (!validSession(token)) {
            if (path == "/") writeHtml(out, 200, LanPage.login(error = null))
            else writeHead(out, 401, "text/plain", 0)
            return
        }
        when {
            path == "/" -> writeHtml(out, 200, LanPage.main())
            path == "/live" -> serveLive(out)
            path == "/api/status" -> writeJson(out, statusProvider())
            path == "/api/clips" -> writeJson(out, clipsJson())
            path.startsWith("/clip/") -> serveClip(URLDecoder.decode(path.removePrefix("/clip/"), "UTF-8"), headers["range"], out)
            else -> writeHead(out, 404, "text/plain", 0)
        }
    }

    private fun serveLive(out: OutputStream) {
        if (liveClients.get() >= MAX_LIVE_CLIENTS) {
            val body = "too many live viewers".toByteArray()
            writeHead(out, 503, "text/plain", body.size.toLong())
            out.write(body)
            return
        }
        liveClients.incrementAndGet()
        try {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
            var seen = -1L
            while (server != null) {
                val jpeg = synchronized(frameLock) {
                    while (frameSeq == seen && server != null) frameLock.wait(2000)
                    seen = frameSeq
                    frame
                } ?: continue
                out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n".toByteArray())
                out.write(jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } finally {
            liveClients.decrementAndGet()
        }
    }

    private fun clipsJson(): String {
        val locked = ClipStore.lockedNames(context)
        return ClipStore.list(context).joinToString(",", "[", "]") { f ->
            "{\"name\":\"${f.name}\",\"time\":\"${ClipStore.displayTime(f)}\"," +
                "\"size\":\"${ClipStore.formatSize(f.length())}\",\"locked\":${f.name in locked}}"
        }
    }

    private fun serveClip(name: String, range: String?, out: OutputStream) {
        // 只允许访问片段目录下的录像文件，防止路径穿越
        val file = File(ClipStore.dir(context), name)
        if (!NAME_PATTERN.matches(name) || !file.isFile) {
            writeHead(out, 404, "text/plain", 0)
            return
        }
        val total = file.length()
        var start = 0L
        var end = total - 1
        val m = range?.let { Regex("bytes=(\\d*)-(\\d*)").find(it) }
        if (m != null) {
            val (a, b) = m.destructured
            if (a.isNotEmpty()) start = a.toLong()
            if (b.isNotEmpty()) end = minOf(b.toLong(), total - 1)
            if (a.isEmpty() && b.isNotEmpty()) { start = maxOf(0, total - b.toLong()); end = total - 1 }
        }
        if (start > end) {
            writeHead(out, 416, "text/plain", 0, listOf("Content-Range: bytes */$total"))
            return
        }
        val len = end - start + 1
        writeHead(out, if (m != null) 206 else 200, "video/mp4", len, listOfNotNull(
            "Accept-Ranges: bytes",
            if (m != null) "Content-Range: bytes $start-$end/$total" else null
        ))
        file.inputStream().use { input ->
            input.skip(start)
            val buf = ByteArray(64 * 1024)
            var left = len
            while (left > 0) {
                val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (r < 0) break
                out.write(buf, 0, r)
                left -= r
            }
        }
        out.flush()
    }

    // ---------------- 工具 ----------------

    private fun writeHead(out: OutputStream, code: Int, type: String, length: Long, extra: List<String> = emptyList()) {
        val reason = when (code) {
            200 -> "OK"; 206 -> "Partial Content"; 302 -> "Found"; 303 -> "See Other"; 401 -> "Unauthorized"
            403 -> "Forbidden"; 404 -> "Not Found"; 416 -> "Range Not Satisfiable"; 429 -> "Too Many Requests"; else -> "OK"
        }
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: $length\r\n")
        sb.append("Connection: close\r\nX-Content-Type-Options: nosniff\r\n")
        extra.forEach { sb.append(it).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray())
    }

    private fun writeHtml(out: OutputStream, code: Int, html: String) {
        val body = html.toByteArray()
        writeHead(out, code, "text/html; charset=utf-8", body.size.toLong(), listOf("Cache-Control: no-store"))
        out.write(body)
        out.flush()
    }

    private fun writeJson(out: OutputStream, json: String) {
        val body = json.toByteArray()
        writeHead(out, 200, "application/json; charset=utf-8", body.size.toLong(), listOf("Cache-Control: no-store"))
        out.write(body)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun parseQuery(q: String): Map<String, String> =
        q.split("&").filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

    private fun constantEquals(a: String, b: String): Boolean =
        java.security.MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    /** 只接受局域网/本机地址 */
    private fun isLocal(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        // IPv6 唯一本地地址 fc00::/7
        return addr is Inet6Address && (addr.address[0].toInt() and 0xFE) == 0xFC
    }

    /** YUV_420_888 → NV21 → JPEG，并按 rotationDegrees 转正 */
    private fun toJpeg(image: ImageProxy): ByteArray {
        val w = image.width
        val h = image.height
        val nv21 = ByteArray(w * h * 3 / 2)
        val yp = image.planes[0]
        val yb = yp.buffer
        for (row in 0 until h) {
            yb.position(row * yp.rowStride)
            if (yp.pixelStride == 1) yb.get(nv21, row * w, w)
            else for (col in 0 until w) nv21[row * w + col] = yb.get(row * yp.rowStride + col * yp.pixelStride)
        }
        val up = image.planes[1]
        val vp = image.planes[2]
        var o = w * h
        for (row in 0 until h / 2) for (col in 0 until w / 2) {
            nv21[o++] = vp.buffer.get(row * vp.rowStride + col * vp.pixelStride)
            nv21[o++] = up.buffer.get(row * up.rowStride + col * up.pixelStride)
        }
        yb.rewind()
        val bos = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 70, bos)
        val rotation = image.imageInfo.rotationDegrees
        if (rotation == 0) return bos.toByteArray()
        val src = BitmapFactory.decodeByteArray(bos.toByteArray(), 0, bos.size())
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height,
            Matrix().apply { postRotate(rotation.toFloat()) }, true)
        val out = ByteArrayOutputStream()
        rotated.compress(Bitmap.CompressFormat.JPEG, 70, out)
        src.recycle()
        rotated.recycle()
        return out.toByteArray()
    }

    companion object {
        const val PORT = 8080
        private const val THREADS = 8
        /** 同时看实时画面的上限，每个都占一个线程 */
        private const val MAX_LIVE_CLIENTS = 4
        private const val LIVE_INTERVAL_MS = 200L
        private const val COOKIE = "ms"
        private const val SESSION_MS = 30L * 24 * 3600 * 1000
        private val NAME_PATTERN = Regex("^motion_[0-9_]+\\.mp4$")

        /** 手机在局域网中的 IPv4 地址 */
        fun localIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        } catch (e: Exception) {
            null
        }
    }
}
