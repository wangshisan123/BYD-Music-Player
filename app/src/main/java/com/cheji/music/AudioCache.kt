package com.cheji.music

import android.content.Context
import android.os.StatFs
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 边播边存本地音频缓存引擎：
 * 1. 已缓存歌曲直接返回本地文件路径，MediaPlayer 零网络 <50ms 秒开（断网/地库/隧道可播）。
 * 2. 未缓存歌曲通过 127.0.0.1 随机端口 + 进程级密钥代理播放：单连接顺序落盘，同时支持
 *    Stagefright/MediaHTTPConnection 的尾部 ID3v1 Range 探测与任意拖动定位，不消耗双倍流量。
 * 3. 按歌曲精确 (source+id) 与规范化 (歌名+歌手+近似时长) 双索引命中，LRU 淘汰控制磁盘上限。
 */
object AudioCache {
    private const val TAG = "CheJiCache"
    private const val DIR_NAME = "music-audio-v1"
    private const val PREFS_NAME = "appearance"
    private const val KEY_LIMIT_MB = "audio_cache_mb"
    private const val DEFAULT_LIMIT_MB = 512
    private const val MIN_FREE_SPACE = 384L * 1024L * 1024L

    val LIMIT_OPTIONS_MB = listOf(256, 512, 1024, 0) // 0 表示关闭缓存

    private val ioPool = Executors.newCachedThreadPool()
    private val secret = UUID.randomUUID().toString().replace("-", "")
    private val nextSlotId = AtomicLong(1L)
    private val slots = ConcurrentHashMap<Long, Slot>()

    @Volatile
    private var cacheRoot: File? = null
    @Volatile
    private var cachedLimitMb: Int = DEFAULT_LIMIT_MB
    @Volatile
    private var serverPort = 0
    private val serverLock = Any()

    @Volatile
    private var activeSession: DownloadSession? = null
    private val sessionLock = Any()
    @Volatile
    private var activePassThrough: HttpURLConnection? = null
    private val passThroughLock = Any()

    class Slot(
        val id: Long,
        val song: Song,
        val upstreamUrl: String,
        val primaryHash: String,
        val taHash: String
    )

    data class Stats(val count: Int, val bytes: Long, val limitMb: Int)

    private fun dir(context: Context): File = File(context.cacheDir, DIR_NAME).apply {
        mkdirs()
        cacheRoot = this
    }

    private fun availableBytes(d: File): Long = runCatching { StatFs(d.path).availableBytes }.getOrDefault(Long.MAX_VALUE)

    fun limitMb(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_LIMIT_MB, DEFAULT_LIMIT_MB).also {
            cachedLimitMb = it
        }

    fun setLimitMb(context: Context, mb: Int) {
        cachedLimitMb = mb
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putInt(KEY_LIMIT_MB, mb).apply()
        val d = dir(context)
        if (mb == 0) {
            ioPool.execute { clearDir(d) }
        } else {
            ioPool.execute { trimDir(d, mb) }
        }
    }

    fun enabled(context: Context): Boolean = limitMb(context) > 0

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun primaryHash(s: Song): String =
        if (s.source.isNotBlank() && s.id.isNotBlank()) sha256("id:" + s.source.trim() + "\u0001" + s.id.trim()) else ""

    private fun taHash(s: Song): String {
        val t = Sources.normTitle(s.title)
        val a = Sources.normTitle(s.artist)
        return if (t.isNotEmpty() && a.isNotEmpty()) sha256("ta:$t\u0001$a") else ""
    }

    private fun findInDir(d: File, song: Song?, touch: Boolean = false): File? {
        if (song == null) return null
        val ph = primaryHash(song)
        if (ph.isNotEmpty()) {
            val f = File(d, "$ph.audio")
            if (f.isFile && f.length() >= 8 * 1024L) {
                if (touch) runCatching { f.setLastModified(System.currentTimeMillis()) }
                return f
            }
        }
        val th = taHash(song)
        if (th.isNotEmpty()) {
            val ref = File(d, "$th.ref")
            if (ref.isFile) {
                val lines = runCatching { ref.readLines() }.getOrNull()
                if (lines != null && lines.size >= 2) {
                    val savedDur = lines[0].trim().toIntOrNull() ?: 0
                    val targetName = lines[1].trim()
                    val durOk = song.duration <= 0 || savedDur <= 0 || kotlin.math.abs(song.duration - savedDur) <= 8
                    if (durOk && targetName.endsWith(".audio") && !targetName.contains('/')) {
                        val f = File(d, targetName)
                        if (f.isFile && f.length() >= 8 * 1024L) {
                            if (touch) runCatching { f.setLastModified(System.currentTimeMillis()) }
                            return f
                        } else if (!f.exists()) {
                            runCatching { ref.delete() }
                        }
                    }
                }
            }
        }
        return null
    }

    /** 查找本地已完整缓存的音频文件；命中时刷新访问时间供 LRU 使用（touch=true）。 */
    fun find(context: Context, song: Song?, touch: Boolean = false): File? = findInDir(dir(context), song, touch)

    fun has(context: Context, song: Song?): Boolean = find(context, song, touch = false) != null

    /** 返回可直接交给 MediaPlayer 的播放地址：已缓存用本地路径，未缓存走本地边播边存代理。 */
    fun wrapPlayableUrl(context: Context, song: Song?, upstreamUrl: String): String {
        val d = dir(context)
        val maxMb = limitMb(context)
        findInDir(d, song, touch = true)?.let { return it.absolutePath }
        if (song == null || !upstreamUrl.startsWith("http") || maxMb <= 0) return upstreamUrl
        if (availableBytes(d) < MIN_FREE_SPACE) return upstreamUrl
        val ph = primaryHash(song).ifEmpty { taHash(song) }
        if (ph.isEmpty()) return upstreamUrl
        val port = ensureServer(d)
        if (port <= 0) return upstreamUrl

        cancelUnfinishedExcept(ph)
        val id = nextSlotId.getAndIncrement()
        // 清理旧 slot 避免长时间运行累积
        if (slots.size > 64) {
            val cutoff = id - 32
            for (k in slots.keys) if (k < cutoff) slots.remove(k)
        }
        slots[id] = Slot(id, song, upstreamUrl, ph, taHash(song))
        return "http://127.0.0.1:$port/stream?t=$secret&s=$id"
    }

    /** 切歌或停止时：若上一首尚未下载过 70%，立即中止后台流以免快速切歌浪费流量；已接近完成则顺带落盘。 */
    fun cancelUnfinishedExcept(keepPrimaryHash: String = "") {
        synchronized(passThroughLock) {
            runCatching { activePassThrough?.disconnect() }
            activePassThrough = null
        }
        synchronized(sessionLock) {
            val cur = activeSession ?: return
            if (keepPrimaryHash.isNotEmpty() && cur.slot.primaryHash == keepPrimaryHash) return
            val keepFinishing = cur.totalBytes > 0 && cur.downloaded * 100L / cur.totalBytes >= 70L
            if (!keepFinishing) {
                cur.cancel()
                activeSession = null
            }
        }
    }

    /** 删除单首已缓存歌曲（同时清理指向它的 .ref 跨源索引）。 */
    fun remove(context: Context, song: Song?): Boolean {
        if (song == null) return false
        val d = dir(context)
        val target = findInDir(d, song, touch = false) ?: return false
        val name = target.name
        val deleted = target.delete()
        d.listFiles()?.filter { it.isFile && it.extension == "ref" }?.forEach { ref ->
            val refTarget = runCatching { ref.readLines().getOrNull(1)?.trim() }.getOrNull()
            if (refTarget == name || refTarget == null) ref.delete()
        }
        return deleted
    }

    fun stats(context: Context): Stats {
        val files = dir(context).listFiles()?.filter { it.isFile && it.extension == "audio" }.orEmpty()
        return Stats(files.size, files.sumOf { it.length() }, limitMb(context))
    }

    fun clear(context: Context): Boolean = clearDir(dir(context))

    private fun clearDir(d: File): Boolean {
        cancelUnfinishedExcept("")
        return d.listFiles()?.map { it.delete() }?.all { it } ?: true
    }

    internal fun trim(context: Context) = trimDir(dir(context), limitMb(context))

    private fun trimDir(d: File, maxMb: Int) {
        runCatching {
            val maxBytes = maxMb.coerceAtLeast(0).toLong() * 1024L * 1024L
            // 顺带清理超过 10 分钟遗留的 .part 临时文件
            val now = System.currentTimeMillis()
            d.listFiles()?.filter { it.isFile && it.extension == "part" && now - it.lastModified() > 600_000L }
                ?.forEach { it.delete() }
            val audioFiles = d.listFiles()?.filter { it.isFile && it.extension == "audio" }
                ?.sortedBy { it.lastModified() }.orEmpty()
            var total = audioFiles.sumOf { it.length() }
            val removedNames = HashSet<String>()
            for (f in audioFiles) {
                if (total <= maxBytes && availableBytes(d) >= MIN_FREE_SPACE) break
                total -= f.length()
                removedNames.add(f.name)
                f.delete()
            }
            if (removedNames.isNotEmpty()) {
                d.listFiles()?.filter { it.isFile && it.extension == "ref" }?.forEach { ref ->
                    val target = runCatching { ref.readLines().getOrNull(1)?.trim() }.getOrNull()
                    if (target == null || target in removedNames || !File(d, target).isFile) ref.delete()
                }
            }
        }
    }

    private fun ensureServer(d: File): Int {
        cacheRoot = d
        if (serverPort > 0) return serverPort
        synchronized(serverLock) {
            if (serverPort > 0) return serverPort
            return try {
                val ss = ServerSocket(0, 24, InetAddress.getByName("127.0.0.1"))
                serverPort = ss.localPort
                Thread({
                    while (!ss.isClosed) {
                        val client = try {
                            ss.accept()
                        } catch (_: Exception) {
                            break
                        }
                        ioPool.execute { handleClient(client) }
                    }
                }, "CheJiAudioProxy").apply { isDaemon = true; start() }
                serverPort
            } catch (e: Exception) {
                Log.w(TAG, "proxy start failed", e)
                0
            }
        }
    }

    private fun refererFor(url: String): String {
        val host = runCatching { URL(url).host.lowercase() }.getOrDefault("")
        return when {
            host.contains("bilivideo") || host.contains("bilibili") -> "https://www.bilibili.com/"
            host.contains("migu.cn") || host.contains("12530.com") -> "https://music.migu.cn/"
            host.contains("91q.com") || host.contains("taihe.com") -> "https://music.91q.com/player"
            host.contains("5sing") || host.contains("kugou.com") -> "http://m.kugou.com/"
            host.contains("5nd.com") -> "https://www.5nd.com/"
            host.contains("qq.com") -> "https://y.qq.com/"
            host.contains("126.net") || host.contains("163.com") -> "https://music.163.com/"
            host.contains("kuwo.cn") -> "http://www.kuwo.cn/"
            else -> ""
        }
    }

    private fun openUpstream(url0: String, rangeHeader: String?): HttpURLConnection {
        var cur = url0
        for (hop in 0 until 6) {
            val conn = URL(cur).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 5000
            conn.readTimeout = 12000
            conn.setRequestProperty("User-Agent", Http.UA)
            conn.setRequestProperty("Accept-Encoding", "identity")
            val ref = refererFor(cur)
            if (ref.isNotEmpty()) conn.setRequestProperty("Referer", ref)
            if (!rangeHeader.isNullOrEmpty()) conn.setRequestProperty("Range", rangeHeader)
            val code = conn.responseCode
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location").orEmpty()
                conn.disconnect()
                if (loc.isEmpty()) break
                cur = if (loc.startsWith("http://") || loc.startsWith("https://")) loc else URL(URL(cur), loc).toString()
                continue
            }
            return conn
        }
        throw java.io.IOException("too many redirects")
    }

    private class DownloadSession(val rootDir: File, val slot: Slot) {
        val lock = Object()
        val tempFile = File(rootDir, "${slot.primaryHash}.${System.nanoTime()}.part")
        @Volatile var responseReady = false
        @Volatile var contentType = "audio/mpeg"
        @Volatile var totalBytes = -1L
        @Volatile var downloaded = 0L
        @Volatile var done = false
        @Volatile var failed = false
        @Volatile var cancelled = false

        fun cancel() {
            cancelled = true
            synchronized(lock) { lock.notifyAll() }
        }

        fun start() {
            ioPool.execute {
                var conn: HttpURLConnection? = null
                var committed = false
                try {
                    conn = openUpstream(slot.upstreamUrl, null)
                    val code = conn.responseCode
                    val ct = (conn.getHeaderField("Content-Type") ?: "audio/mpeg").trim()
                    val ctLow = ct.lowercase()
                    if (code !in 200..299 || ctLow.contains("text/html") || ctLow.contains("json")) {
                        failed = true
                        synchronized(lock) { responseReady = true; done = true; lock.notifyAll() }
                        return@execute
                    }
                    contentType = ct
                    totalBytes = parseTotalLength(conn)
                    synchronized(lock) { responseReady = true; lock.notifyAll() }

                    FileOutputStream(tempFile).use { fos ->
                        val ins = conn.inputStream
                        val buf = ByteArray(16384)
                        while (!cancelled) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            synchronized(lock) {
                                downloaded += n
                                lock.notifyAll()
                            }
                        }
                        fos.flush()
                    }

                    val complete = !cancelled && !failed && (
                        (totalBytes > 0L && downloaded == totalBytes && downloaded >= 8 * 1024L) ||
                            (totalBytes <= 0L && downloaded >= 128 * 1024L)
                        )
                    if (complete && cachedLimitMb > 0) {
                        val target = File(rootDir, "${slot.primaryHash}.audio")
                        if (tempFile.renameTo(target)) {
                            committed = true
                        } else {
                            tempFile.copyTo(target, overwrite = true)
                            tempFile.delete()
                            committed = true
                        }
                        target.setLastModified(System.currentTimeMillis())
                        if (slot.taHash.isNotEmpty()) {
                            runCatching {
                                File(rootDir, "${slot.taHash}.ref").writeText("${slot.song.duration}\n${target.name}")
                            }
                        }
                        Log.i(TAG, "cached ${slot.song.title} - ${slot.song.artist} (${target.length() / 1024} KiB)")
                        trimDir(rootDir, cachedLimitMb)
                    }
                } catch (e: Exception) {
                    if (!cancelled) Log.w(TAG, "cache download interrupted: ${e.message}")
                    failed = true
                } finally {
                    conn?.disconnect()
                    if (!committed) runCatching { tempFile.delete() }
                    synchronized(lock) {
                        responseReady = true
                        done = true
                        lock.notifyAll()
                    }
                    synchronized(sessionLock) {
                        if (activeSession === this) activeSession = null
                    }
                }
            }
        }

        private fun parseTotalLength(conn: HttpURLConnection): Long {
            val cr = conn.getHeaderField("Content-Range").orEmpty()
            val slash = cr.lastIndexOf('/')
            if (slash >= 0) {
                cr.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0 }?.let { return it }
            }
            return conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: -1L
        }
    }

    private fun getOrStartSession(rootDir: File, slot: Slot): DownloadSession {
        synchronized(sessionLock) {
            val cur = activeSession
            if (cur != null && cur.slot.primaryHash == slot.primaryHash && !cur.cancelled && !cur.failed &&
                (!cur.done || cur.tempFile.isFile)
            ) {
                return cur
            }
            val next = DownloadSession(rootDir, slot)
            activeSession = next
            next.start()
            return next
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            handleClientInner(socket)
        } catch (_: Exception) {
        }
    }

    private fun handleClientInner(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 15000
            sock.tcpNoDelay = true
            val ins = BufferedInputStream(sock.getInputStream())
            val out = BufferedOutputStream(sock.getOutputStream())
            val reqLine = readLineAscii(ins) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val pathAndQuery = parts[1]
            var rangeHeader: String? = null
            while (true) {
                val h = readLineAscii(ins) ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = h.substring(6).trim()
                }
            }

            val qIdx = pathAndQuery.indexOf('?')
            if (qIdx < 0) return
            val params = HashMap<String, String>()
            for (kv in pathAndQuery.substring(qIdx + 1).split('&')) {
                val eq = kv.indexOf('=')
                if (eq > 0) params[kv.substring(0, eq)] = kv.substring(eq + 1)
            }
            if (params["t"] != secret) {
                writeHeaders(out, "403 Forbidden", emptyList())
                return
            }
            val slotId = params["s"]?.toLongOrNull() ?: return
            val slot = slots[slotId] ?: run {
                writeHeaders(out, "404 Not Found", emptyList())
                return
            }
            val rootDir = cacheRoot ?: return

            // 1. 若本地已缓存完成，直接走随机读写文件响应（支持任意 Range）
            findInDir(rootDir, slot.song, touch = true)?.let { cached ->
                serveLocalFile(cached, method, rangeHeader, out)
                return
            }

            val range = parseRange(rangeHeader)
            val start = range.first
            val reqEnd = range.second

            // 2. 获取或启动单连接后台下载会话
            val session = getOrStartSession(rootDir, slot)
            synchronized(session.lock) {
                if (!session.responseReady) session.lock.wait(8000)
            }
            if (!session.responseReady || session.failed) {
                passThrough(slot.upstreamUrl, method, rangeHeader, out)
                return
            }

            // 若等待期间已完成落盘重命名，直接切到本地正式文件服务
            findInDir(rootDir, slot.song, touch = true)?.let { cached ->
                serveLocalFile(cached, method, rangeHeader, out)
                return
            }

            // 3. 若请求起点远超已下载位置（如 MP3Extractor 探测末尾 128 字节 ID3v1，或大幅向前拖动进度条），
            //    单独透传该 Range 请求，绝不打断后台从 0 顺序缓存的主连接！
            val canTailSession = !session.cancelled && !session.failed &&
                start <= session.downloaded + 256 * 1024L && session.tempFile.isFile
            if (!canTailSession) {
                passThrough(slot.upstreamUrl, method, rangeHeader, out)
                return
            }

            val raf = runCatching { RandomAccessFile(session.tempFile, "r") }.getOrNull()
            if (raf == null) {
                findInDir(rootDir, slot.song, touch = true)?.let { serveLocalFile(it, method, rangeHeader, out); return }
                passThrough(slot.upstreamUrl, method, rangeHeader, out)
                return
            }
            raf.use { reader ->
                val total = session.totalBytes
                var limit = -1L
                val headers = ArrayList<String>()
                headers.add("Content-Type: ${session.contentType}")
                headers.add("Accept-Ranges: bytes")
                headers.add("Connection: close")
                val status: String
                if (rangeHeader != null && total > 0) {
                    val actualEnd = if (reqEnd in start until total) reqEnd else total - 1
                    val len = (actualEnd - start + 1).coerceAtLeast(0L)
                    limit = actualEnd + 1
                    status = "206 Partial Content"
                    headers.add("Content-Range: bytes $start-$actualEnd/$total")
                    headers.add("Content-Length: $len")
                } else {
                    status = "200 OK"
                    if (total > 0 && start == 0L) {
                        limit = total
                        headers.add("Content-Length: $total")
                    }
                }
                writeHeaders(out, status, headers)
                if (method == "HEAD") return

                val buf = ByteArray(16384)
                var pos = start
                while (limit < 0L || pos < limit) {
                    val avail: Long
                    synchronized(session.lock) {
                        while (session.downloaded <= pos && !session.done && !session.failed && !session.cancelled) {
                            session.lock.wait(1000)
                        }
                        avail = session.downloaded - pos
                    }
                    if (avail <= 0L) {
                        if (session.done || session.failed || session.cancelled) break
                        continue
                    }
                    reader.seek(pos)
                    val maxChunk = if (limit > 0L) minOf(buf.size.toLong(), avail, limit - pos) else minOf(buf.size.toLong(), avail)
                    val n = reader.read(buf, 0, maxChunk.toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    pos += n
                }
                out.flush()
            }
        }
    }

    private fun serveLocalFile(file: File, method: String, rangeHeader: String?, out: OutputStream) {
        val total = file.length()
        val (start0, reqEnd) = parseRange(rangeHeader)
        val start = start0.coerceIn(0L, (total - 1).coerceAtLeast(0L))
        val actualEnd = if (reqEnd in start until total) reqEnd else total - 1
        val len = (actualEnd - start + 1).coerceAtLeast(0L)
        val headers = ArrayList<String>()
        headers.add("Content-Type: audio/mpeg")
        headers.add("Accept-Ranges: bytes")
        headers.add("Connection: close")
        if (rangeHeader != null && total > 0) {
            headers.add("Content-Range: bytes $start-$actualEnd/$total")
            headers.add("Content-Length: $len")
            writeHeaders(out, "206 Partial Content", headers)
        } else {
            headers.add("Content-Length: $total")
            writeHeaders(out, "200 OK", headers)
        }
        if (method == "HEAD" || len <= 0L) return
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(16384)
            var left = len
            while (left > 0L) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                left -= n
            }
            out.flush()
        }
    }

    private fun passThrough(upstreamUrl: String, method: String, rangeHeader: String?, out: OutputStream) {
        var conn: HttpURLConnection? = null
        try {
            conn = openUpstream(upstreamUrl, rangeHeader)
            // 仅保留最新一条拖拽透传流，连续拖动进度条时立即中止前一条，避免多路并发浪费流量
            synchronized(passThroughLock) {
                val prev = activePassThrough
                if (prev != null && prev !== conn) runCatching { prev.disconnect() }
                activePassThrough = conn
            }
            val code = conn.responseCode
            val status = if (code == 206) "206 Partial Content" else if (code in 200..299) "200 OK" else "$code Upstream Error"
            val headers = ArrayList<String>()
            headers.add("Content-Type: ${conn.getHeaderField("Content-Type") ?: "audio/mpeg"}")
            conn.getHeaderField("Accept-Ranges")?.let { headers.add("Accept-Ranges: $it") }
            conn.getHeaderField("Content-Range")?.let { headers.add("Content-Range: $it") }
            conn.getHeaderField("Content-Length")?.let { headers.add("Content-Length: $it") }
            headers.add("Connection: close")
            writeHeaders(out, status, headers)
            if (method == "HEAD" || code >= 400) return
            val ins = conn.inputStream
            val buf = ByteArray(16384)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        } catch (_: Exception) {
        } finally {
            synchronized(passThroughLock) {
                if (activePassThrough === conn) activePassThrough = null
            }
            conn?.disconnect()
        }
    }

    private fun parseRange(rangeHeader: String?): Pair<Long, Long> {
        if (rangeHeader == null || !rangeHeader.startsWith("bytes=", ignoreCase = true)) return 0L to -1L
        val spec = rangeHeader.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return 0L to -1L
        val start = spec.substring(0, dash).trim().toLongOrNull() ?: 0L
        val end = spec.substring(dash + 1).trim().toLongOrNull() ?: -1L
        return start.coerceAtLeast(0L) to end
    }

    private fun writeHeaders(out: OutputStream, status: String, headers: List<String>) {
        val sb = StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
        for (h in headers) sb.append(h).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun readLineAscii(ins: InputStream): String? {
        val sb = StringBuilder()
        var sawByte = false
        while (true) {
            val b = ins.read()
            if (b < 0) return if (sawByte) sb.toString() else null
            sawByte = true
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 4096) break
        }
        return sb.toString()
    }
}
