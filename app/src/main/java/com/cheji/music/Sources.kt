package com.cheji.music

import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * 原生版音乐业务层：多平台聚合搜索 + 多音源并行解析 + 歌词 + QQ 榜单/歌单。
 * 所有逻辑由桌面版 byd_music_server.py / WebView 版 backend.js 移植而来，全部在本机完成。
 * 解析音源：下歌吧(58ae) / QQ(vkeys) / 酷我(antiserver) / 网易云(outer) / 酷狗 / 5nd(直连)
 */
object Sources {

    val POOL: ExecutorService = Executors.newCachedThreadPool()

    // ------------------------------------------------------------ text helpers
    private val VERSION_MARK = Pattern.compile(
        "(live|现场|伴奏|纯音乐|remix|dj|cover|翻唱|合唱|环绕|片段|剪辑|加速|减速|钢琴版|吉他版|串烧|改编|女声版|男声版|instrumental|karaoke|弹唱|清唱)",
        Pattern.CASE_INSENSITIVE
    )
    private val MEDLEY_MARK = Pattern.compile(
        "[+＋]|串烧|联唱|medley|合集|精选|串曲", Pattern.CASE_INSENSITIVE
    )
    private val TRIAL_URL = Pattern.compile(
        "jd-musicrep-ts|/RS0[0-9A-Za-z]+\\.mp3|/O600[0-9A-Za-z]+\\.", Pattern.CASE_INSENSITIVE
    )
    private val KNOWN_FULL_CDN = Pattern.compile(
        "stream\\.qqmusic\\.qq\\.com/(M500|M800|F000|A000)[0-9A-Za-z]+\\.|\\.kuwo\\.cn/.*\\.(mp3|aac|flac|m4a)",
        Pattern.CASE_INSENSITIVE
    )

    private class UrlCacheEntry(val url: String, val resolver: String, val song: Song?, val direct: Boolean, val ts: Long)
    private val URL_CACHE: MutableMap<String, UrlCacheEntry> = Collections.synchronizedMap(HashMap())
    private const val URL_CACHE_TTL_MS = 420_000L // 7 分钟有效期内免重复解析

    private fun urlCacheTaKey(title: String?, artist: String?): String {
        val t = normTitle(title)
        val a = normTitle(artist)
        return if (t.isNotEmpty() && a.isNotEmpty()) "ta:$t\u0001$a" else ""
    }

    private fun putUrlCache(s: Song?, res: Resolved) {
        if (!res.ok || res.url.isBlank()) return
        val entry = UrlCacheEntry(res.url, res.resolver, res.song ?: s, res.direct, System.currentTimeMillis())
        if (s != null && s.source.isNotBlank() && s.id.isNotBlank()) URL_CACHE[s.key()] = entry
        res.song?.takeIf { it.source.isNotBlank() && it.id.isNotBlank() }?.let { URL_CACHE[it.key()] = entry }
        val tk = urlCacheTaKey(s?.title ?: res.song?.title, s?.artist ?: res.song?.artist)
        if (tk.isNotEmpty()) URL_CACHE[tk] = entry
    }

    fun peekCachedUrl(s: Song?): Resolved? {
        if (s == null) return null
        val now = System.currentTimeMillis()
        val entry = (if (s.source.isNotBlank() && s.id.isNotBlank()) URL_CACHE[s.key()] else null)
            ?: urlCacheTaKey(s.title, s.artist).takeIf { it.isNotEmpty() }?.let { URL_CACHE[it] }
            ?: return null
        if (now - entry.ts > URL_CACHE_TTL_MS) return null
        return Resolved().apply {
            ok = true
            url = entry.url
            resolver = entry.resolver
            song = entry.song ?: s
            direct = entry.direct
        }
    }

    fun invalidateUrlCache(s: Song?) {
        if (s == null) return
        if (s.source.isNotBlank() && s.id.isNotBlank()) URL_CACHE.remove(s.key())
        val tk = urlCacheTaKey(s.title, s.artist)
        if (tk.isNotEmpty()) URL_CACHE.remove(tk)
    }

    /** 通过 HEAD 或 Range: bytes=0-0 探测远端音频总长度（过滤 30~60s 试听片段与伪装 200 错误页）。 */
    private fun probeRemoteAudio(url: String): Pair<Int, Long>? {
        val h = Http.head(url, 2200)
        if (h != null && h.code in 200..299 && h.contentLength > 0) {
            val ct = h.contentType.lowercase()
            if (ct.contains("text/html") || ct.contains("json")) return h.code to -2L
            return h.code to h.contentLength
        }
        if (h != null && (h.code == 404 || h.code == 410)) return h.code to -1L
        return try {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 2200
            conn.readTimeout = 2200
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", Http.UA)
            conn.setRequestProperty("Range", "bytes=0-0")
            val code = conn.responseCode
            val ct = (conn.getHeaderField("Content-Type") ?: "").lowercase()
            var total = -1L
            if (ct.contains("text/html") || ct.contains("json")) {
                total = -2L
            } else {
                val cr = conn.getHeaderField("Content-Range") ?: ""
                val slash = cr.lastIndexOf('/')
                if (slash >= 0) total = cr.substring(slash + 1).trim().toLongOrNull() ?: -1L
                if (total <= 0L && code in 200..299) {
                    val cl = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                    if (cl > 1L) total = cl
                }
            }
            conn.disconnect()
            code to total
        } catch (_: Exception) {
            null
        }
    }

    /** 过滤试听残片（30~60s / 320k 短剪辑）与伪装成 200 的 HTML/JSON 错误页。 */
    fun audioLooksFull(url: String?, expectedDurationSec: Int = 0): Boolean {
        val u = url?.trim() ?: return false
        if (!u.startsWith("http://") && !u.startsWith("https://")) return false
        if (TRIAL_URL.matcher(u).find()) return false
        val minBytes = when {
            expectedDurationSec in 1..59 -> 128L * 1024L
            expectedDurationSec >= 60 -> maxOf(1_400_000L, expectedDurationSec * 10_000L)
            else -> 1_500_000L
        }
        val probe = probeRemoteAudio(u) ?: return true
        val (code, len) = probe
        if (code == 404 || code == 410 || len == -2L) return false
        if (len in 1 until minBytes) return false
        return true
    }
    private val ENTITY_NUM = Pattern.compile("&#x([0-9a-fA-F]+);|&#(\\d+);")

    fun cleanText(s0: String?): String {
        var s = s0 ?: return ""
        s = s.replace("\\u0026", "&")
        s = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&apos;", "'")
        val m = ENTITY_NUM.matcher(s)
        val sb = StringBuffer()
        while (m.find()) {
            try {
                val rep = if (m.group(1) != null) String(Character.toChars(m.group(1).orEmpty().toInt(16)))
                else String(Character.toChars(m.group(2).orEmpty().toInt()))
                m.appendReplacement(sb, Matcher.quoteReplacement(rep))
            } catch (e: Exception) {
                m.appendReplacement(sb, Matcher.quoteReplacement(""))
            }
        }
        m.appendTail(sb)
        return sb.toString().trim()
    }

    fun normTitle(s: String?): String {
        if (s == null) return ""
        return s.replace(Regex("[\\s（）()【】\\[\\]·•\\-_]"), "").lowercase()
    }

    fun baseTitle(s: String?): String {
        if (s == null) return ""
        val t = s.split(Regex("[（(《\\-—]"))[0]
        return normTitle(t)
    }

    fun artistMatches(candArtist: String?, artist: String?): Boolean {
        if (artist == null || artist.trim().isEmpty()) return false
        val ca = normTitle(candArtist)
        if (ca.isEmpty()) return false
        val parts = artist.split(Regex("[/、,;&]|\\bfeat\\.?|\\bft\\.?"))
        val names = ArrayList<String>()
        names.add(artist)
        for (p in parts) if (p.trim().isNotEmpty()) names.add(p)
        for (n in names) {
            val an = normTitle(n)
            if (an.isNotEmpty() && (ca == an || ca.contains(an) || an.contains(ca))) return true
        }
        return false
    }

    fun parseDuration(val0: String?): Int {
        val s = val0?.trim() ?: return 0
        if (s.isEmpty()) return 0
        return try {
            if (s.contains(":")) {
                var sec = 0
                for (p in s.split(":")) {
                    sec = sec * 60 + p.trim().toDouble().toInt()
                }
                sec
            } else s.toDouble().toInt()
        } catch (e: Exception) {
            0
        }
    }

    fun parseJsonObject(raw: String?): JSONObject? {
        if (raw == null) return null
        return try {
            val t = raw.trim()
            if (!t.startsWith("{")) return null
            JSONObject(t)
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------ search: NetEase
    fun searchNetease(query: String, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>()
        val urls = arrayOf(
            "https://music.163.com/api/cloudsearch/pc?s=" + Http.enc(query) + "&type=1&limit=" + limit,
            "https://music.163.com/api/search/get/web?s=" + Http.enc(query) + "&type=1&limit=" + limit
        )
        var songs: JSONArray? = null
        for (url in urls) {
            val d = parseJsonObject(Http.getText(url, "https://music.163.com/", 4000)) ?: continue
            val res = d.optJSONObject("result")
            songs = res?.optJSONArray("songs")
            if (songs != null && songs.length() > 0) break
        }
        if (songs == null) return out
        for (i in 0 until songs.length()) {
            val s = songs.optJSONObject(i) ?: continue
            val id: String = s.optString("id")
            val title = cleanText(s.optString("name"))
            if (id.isEmpty() || title.isEmpty()) continue
            var ar = s.optJSONArray("ar")
            if (ar == null) ar = s.optJSONArray("artists")
            val artists = StringBuilder()
            var pic = ""
            if (ar != null) {
                for (j in 0 until ar.length()) {
                    val a = ar.optJSONObject(j) ?: continue
                    val nm: String = a.optString("name")
                    if (nm.isEmpty()) continue
                    if (artists.isNotEmpty()) artists.append(" / ")
                    artists.append(nm)
                    if (pic.isEmpty()) pic = a.optString("img1v1Url", a.optString("avatar", ""))
                }
            }
            var al = s.optJSONObject("al")
            if (al == null) al = s.optJSONObject("album")
            val album = if (al == null) "" else cleanText(al.optString("name"))
            var cover = if (al == null) "" else al.optString("picUrl", "")
            if (cover.isEmpty()) cover = pic
            if (cover.startsWith("http://")) cover = "https://" + cover.substring(7)
            val durMs = s.optLong("dt", s.optLong("duration", 0))
            out.add(Song("wy", id, title, artists.toString(), album, cover, (durMs / 1000).toInt()))
        }
        return out
    }

    fun neteaseOuter(id0: String?): String? {
        val id = (id0 ?: "").replace(Regex("[^0-9]"), "")
        if (id.isEmpty()) return null
        try {
            val h = HashMap<String, String>()
            h["Referer"] = "https://music.163.com/"
            val r = Http.request("GET", "https://music.163.com/song/media/outer/url?id=$id.mp3", h, null, 6000, false, Http.UA)
            if (r.code >= 300 && r.code < 400) {
                val loc = r.location
                if (loc.contains("music.126.net") && !loc.contains("/404")) {
                    return if (loc.startsWith("http://")) "https://" + loc.substring(7) else loc
                }
            }
        } catch (ignore: Exception) {
        }
        return null
    }

    // ------------------------------------------------------------ search: QQ
    fun searchQq(query: String, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>()
        val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?p=1&n=$limit&format=json&w=" + Http.enc(query)
        val d = parseJsonObject(Http.getText(url, "https://y.qq.com/", 4000)) ?: return out
        val data = d.optJSONObject("data")
        val song = data?.optJSONObject("song")
        val list = song?.optJSONArray("list") ?: return out
        for (i in 0 until list.length()) {
            val s = list.optJSONObject(i) ?: continue
            val mid: String = s.optString("songmid")
            if (mid.isEmpty()) continue
            val artists = StringBuilder()
            val singers = s.optJSONArray("singer")
            if (singers != null) for (j in 0 until singers.length()) {
                val a = singers.optJSONObject(j) ?: continue
                val nm: String = a.optString("name")
                if (nm.isEmpty()) continue
                if (artists.isNotEmpty()) artists.append(" / ")
                artists.append(nm)
            }
            val albumMid: String = s.optString("albummid")
            val thumb = if (albumMid.isEmpty()) "" else "https://y.qq.com/music/photo_new/T002R300x300M000$albumMid.jpg"
            out.add(
                Song(
                    "tx", mid, cleanText(s.optString("songname")), artists.toString(),
                    cleanText(s.optString("albumname")), thumb, s.optInt("interval", 0)
                )
            )
        }
        return out
    }

    // ------------------------------------------------------------ search: KuGou（Web + Mobile 双路并发）
    fun searchKugou(query: String, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>()
        val seen = HashMap<String, Boolean>()
        val q = Http.enc(query)
        val webFuture = POOL.submit(Callable {
            parseJsonObject(Http.getText("https://songsearch.kugou.com/song_search_v2?keyword=$q&page=1&pagesize=$limit", "https://www.kugou.com/", 3000))
        })
        val mobFuture = POOL.submit(Callable {
            val h2 = HashMap<String, String>()
            h2["User-Agent"] = Http.UA_IPHONE
            parseJsonObject(Http.request("GET", "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=$q&page=1&pagesize=$limit&showtype=1", h2, null, 3000, true, Http.UA_IPHONE).body)
        })
        val d = runCatching { webFuture.get(3200, TimeUnit.MILLISECONDS) }.getOrNull()
        if (d != null) {
            val data = d.optJSONObject("data")
            val lists = data?.optJSONArray("lists")
            if (lists != null) for (i in 0 until lists.length()) {
                val s = lists.optJSONObject(i) ?: continue
                val h: String = s.optString("FileHash", s.optString("SQFileHash"))
                if (h.isEmpty() || seen.containsKey(h.lowercase())) continue
                seen[h.lowercase()] = true
                var img: String = s.optString("AlbumImage", s.optString("Image", "")).replace("{size}", "150")
                if (img.startsWith("//")) img = "https:$img"
                if (!img.startsWith("http")) img = ""
                out.add(
                    Song(
                        "kg", h, cleanText(s.optString("SongName")), cleanText(s.optString("SingerName")),
                        cleanText(s.optString("AlbumName")), img, s.optInt("Duration", 0)
                    )
                )
            }
        }
        val m = runCatching { mobFuture.get(3200, TimeUnit.MILLISECONDS) }.getOrNull()
        val data = m?.optJSONObject("data")
        val info = data?.optJSONArray("info")
        if (info != null) for (i in 0 until info.length()) {
            val s = info.optJSONObject(i) ?: continue
            val h: String = s.optString("hash")
            if (h.isEmpty() || seen.containsKey(h.lowercase())) continue
            seen[h.lowercase()] = true
            var title = cleanText(s.optString("songname"))
            var artist = cleanText(s.optString("singername"))
            if (artist.isEmpty()) {
                val fn = cleanText(s.optString("filename"))
                val idx = fn.indexOf(" - ")
                if (idx >= 0) {
                    artist = fn.substring(0, idx)
                    title = fn.substring(idx + 3)
                }
            }
            if (title.isEmpty()) continue
            out.add(Song("kg", h, title, artist, cleanText(s.optString("album_name")), "", s.optInt("duration", 0)))
        }
        webFuture.cancel(true)
        mobFuture.cancel(true)
        return out
    }

    // ------------------------------------------------------------ search: KuWo
    private val PY_STR = Pattern.compile("'((?:\\\\.|[^'\\\\])*)'")

    fun pyLiteralToJson(s: String): String {
        val m = PY_STR.matcher(s)
        val sb = StringBuffer()
        while (m.find()) {
            val inner = m.group(1).orEmpty().replace("\\'", "'").replace("\\\\", "\\")
            m.appendReplacement(sb, Matcher.quoteReplacement(JSONObject.quote(inner)))
        }
        m.appendTail(sb)
        var out = sb.toString()
        out = out.replace(Regex("\\bNone\\b"), "null").replace(Regex("\\bTrue\\b"), "true").replace(Regex("\\bFalse\\b"), "false")
        return out
    }

    fun searchKuwo(query: String, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>()
        val url = "https://search.kuwo.cn/r.s?all=" + Http.enc(query) + "&ft=music&itemset=web_2013&client=kt&pn=0&rn=$limit&rformat=json&encoding=utf8"
        val raw = Http.getText(url, "http://www.kuwo.cn/", 3000)
        if (raw == null || raw.isEmpty()) return out
        try {
            val data = JSONObject(pyLiteralToJson(raw))
            val list = data.optJSONArray("abslist") ?: return out
            for (i in 0 until list.length()) {
                val s = list.optJSONObject(i) ?: continue
                val rid = cleanText(s.optString("MUSICRID")).replace("MUSIC_", "")
                if (rid.isEmpty()) continue
                out.add(
                    Song(
                        "kw", rid, cleanText(s.optString("NAME")), cleanText(s.optString("ARTIST")),
                        cleanText(s.optString("ALBUM")), "", parseDuration(s.optString("DURATION"))
                    )
                )
            }
        } catch (ignore: Exception) {
        }
        return out
    }

    // ------------------------------------------------------------ 下歌吧 58ae（带冷却熔断）
    const val JX_BASE = "https://music.58ae.com"
    const val JX_SEARCH_TIMEOUT = 3400
    const val JX_PREVIEW_TIMEOUT = 4000
    const val JX_COOLDOWN_MS = 90000L
    private var jxFails = 0
    private var jxDownUntil = 0L

    @Synchronized
    fun jxAvailable(): Boolean = System.currentTimeMillis() >= jxDownUntil

    @Synchronized
    fun jxNoteFail() {
        jxFails++
        if (jxFails >= 4) jxDownUntil = System.currentTimeMillis() + JX_COOLDOWN_MS
    }

    @Synchronized
    fun jxNoteOk() {
        jxFails = 0
        jxDownUntil = 0
    }

    fun jxSearchSrc(query: String, src: String, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>()
        if (!jxAvailable()) return out
        val url = "$JX_BASE/v1/search/v2/?keyword=" + Http.enc(query) + "&src=$src&page=1"
        val h = HashMap<String, String>()
        h["Referer"] = "https://music.58ae.com/"
        try {
            val r = Http.request("GET", url, h, null, JX_SEARCH_TIMEOUT, true, Http.UA)
            if (r.code < 200 || r.code >= 300) {
                jxNoteFail()
                return out
            }
            val data = parseJsonObject(r.body)
            if (data == null) {
                jxNoteFail()
                return out
            }
            jxNoteOk()
            val d = data.optJSONObject("data")
            val list = d?.optJSONArray("list") ?: return out
            for (i in 0 until list.length()) {
                if (i >= limit) break
                val x = list.optJSONObject(i) ?: continue
                val sid: String = x.optString("id").trim()
                val title = cleanText(x.optString("name"))
                if (sid.isEmpty() || title.isEmpty()) continue
                val s = Song(if (src == "wyy") "wy" else src, sid, title, cleanText(x.optString("author")),
                    cleanText(x.optString("albumName")), x.optString("pic", ""), x.optDouble("dtime", 0.0).toInt())
                val mm: String = x.optString("strMediaMid", "").trim()
                if (mm.isNotEmpty()) s.mediaMid = mm
                else if (x.optString("hash", "").isNotEmpty()) s.mediaMid = x.optString("hash")
                out.add(s)
            }
        } catch (e: Exception) {
            jxNoteFail()
        }
        return out
    }

    fun search58ae(query: String, limit: Int): MutableList<Song> {
        if (!jxAvailable()) return ArrayList()
        val tasks = ArrayList<Callable<MutableList<Song>>>()
        for (src in arrayOf("tx", "kw", "wyy")) {
            tasks.add(Callable { jxSearchSrc(query, src, limit) })
        }
        val out = ArrayList<Song>()
        for (part in parallel(tasks, 4000)) out.addAll(part)
        return out
    }

    val QQ_MEDIA_MID: MutableMap<String, String> = Collections.synchronizedMap(HashMap())

    fun qqMediaMid(songmid0: String?): String {
        val songmid = songmid0?.trim() ?: ""
        if (songmid.isEmpty()) return ""
        val cached = QQ_MEDIA_MID[songmid]
        if (cached != null) return cached
        val url = "https://c.y.qq.com/v8/fcg-bin/fcg_play_single_song.fcg?songmid=" + Http.enc(songmid) + "&format=json&platform=yqq"
        val d = parseJsonObject(Http.getText(url, "https://y.qq.com/", 3500))
        var mid = ""
        if (d != null) {
            val songs = d.optJSONArray("data")
            if (songs != null && songs.length() > 0) {
                val s0 = songs.optJSONObject(0)
                val file = s0?.optJSONObject("file")
                mid = file?.optString("media_mid", "")?.trim() ?: ""
            }
        }
        if (mid.isNotEmpty()) QQ_MEDIA_MID[songmid] = mid
        return mid
    }

    class Try {
        var ok = false
        var url = ""
        var resolver = ""
        var error = ""
        var direct = false
        var song: Song? = null

        companion object {
            fun ok(c: Song?, url: String, resolver: String): Try {
                val t = Try()
                t.ok = true
                t.song = c
                t.url = url
                t.resolver = resolver
                return t
            }

            fun fail(c: Song?, error: String): Try {
                val t = Try()
                t.song = c
                t.error = error
                return t
            }
        }
    }

    fun jxPreview(src: String?, sid: String?, mediaMid: String?): Try {
        if (!jxAvailable()) return Try.fail(null, "下歌吧冷却中")
        var params = "id=" + Http.enc(sid) + "&src=" + Http.enc(src)
        if (!mediaMid.isNullOrEmpty()) params += "&str_media_mid=" + Http.enc(mediaMid)
        val h = HashMap<String, String>()
        h["Referer"] = "https://music.58ae.com/"
        try {
            val r = Http.request("GET", "$JX_BASE/v1/jx/preview?$params", h, null, JX_PREVIEW_TIMEOUT, true, Http.UA)
            if (r.code >= 200 && r.code < 300) jxNoteOk() else jxNoteFail()
            val data = parseJsonObject(r.body) ?: return Try.fail(null, "下歌吧返回异常")
            if (data.optInt("code", -1) == 0) {
                val d = data.optJSONObject("data")
                val url = d?.optString("url", "") ?: ""
                if (url.isNotEmpty()) {
                    if (d != null && d.optBoolean("trial", false)) return Try.fail(null, "下歌吧仅返回试听片段")
                    if (!audioLooksFull(url)) return Try.fail(null, "下歌吧仅返回试听片段")
                    return Try.ok(null, url, "下歌吧")
                }
            }
            return Try.fail(null, data.optString("message", data.optString("err", "下歌吧解析失败")))
        } catch (e: Exception) {
            jxNoteFail()
            return Try.fail(null, "下歌吧请求失败")
        }
    }

    fun jxResolveCandidate(c: Song): Try {
        val src: String
        if ("tx" == c.source) src = "tx"
        else if ("kg" == c.source) src = "kg"
        else if ("kw" == c.source) src = "kw"
        else if ("wy" == c.source) src = "wyy"
        else return Try.fail(c, "下歌吧不支持该来源")
        val sid = c.id.trim()
        if (sid.isEmpty()) return Try.fail(c, "下歌吧不支持该来源")
        var mm = c.mediaMid.trim()
        if (src == "tx") {
            if (mm.isEmpty()) {
                mm = qqMediaMid(sid)
                if (mm.isNotEmpty()) c.mediaMid = mm
            }
            if (mm.isEmpty()) return Try.fail(c, "缺少 QQ media_mid")
        }
        val t = jxPreview(src, sid, if (src == "tx") mm else "")
        t.song = c
        return t
    }

    // ------------------------------------------------------------ 5nd
    private val FIVE_ND_PAT = Pattern.compile(
        "data-id=\"(\\d+)\"[\\s\\S]{0,400}?<a href=\"/ting/\\d+\\.html\">([^<]+)</a>[\\s\\S]{0,200}?<p class=\"gs\"><a href=\"/s/[^\"]+\">([^<]+)</a>"
    )
    private val FIVE_ND_CACHE: MutableMap<String, String> = Collections.synchronizedMap(HashMap())

    fun fiveNdSearchOnce(keyword: String, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>()
        val raw = Http.getText("https://www.5nd.com/so/ss_" + Http.enc(keyword), "https://www.5nd.com/", 3000)
        if (raw == null || !raw.contains("/ting/")) return out
        val m = FIVE_ND_PAT.matcher(raw)
        val seen = HashMap<String, Boolean>()
        while (m.find() && out.size < limit) {
            val sid = m.group(1) ?: continue
            val title = cleanText(m.group(2))
            val artist = cleanText(m.group(3))
            if (seen.containsKey(sid) || title.isEmpty()) continue
            seen[sid] = true
            out.add(Song("5nd", sid, title, artist, "", "", 0))
        }
        return out
    }

    fun search5nd(query: String, limit: Int): MutableList<Song> {
        val out = fiveNdSearchOnce(query, limit)
        if (out.size < 3) {
            val tokens = query.trim().split(Regex("\\s+"))
            if (tokens.size > 1) {
                val seen = HashMap<String, Boolean>()
                for (s in out) seen[s.id] = true
                val kws = ArrayList<String>()
                for (t in tokens) if (t.isNotEmpty()) kws.add(t)
                Collections.sort(kws) { a, b -> b.length - a.length }
                var i = 0
                while (i < Math.min(2, kws.size) && out.size < limit) {
                    for (s in fiveNdSearchOnce(kws[i], limit)) {
                        if (!seen.containsKey(s.id)) {
                            seen[s.id] = true
                            out.add(s)
                        }
                    }
                    i++
                }
            }
        }
        return if (out.size > limit) ArrayList(out.subList(0, limit)) else out
    }

    fun resolve5nd(c: Song): Try {
        val key = c.id.trim()
        if (!key.matches(Regex("\\d+"))) return Try.fail(c, "5nd 歌曲 ID 无效")
        val cached = FIVE_ND_CACHE[key]
        if (cached != null) {
            val t = Try.ok(c, cached, "5nd")
            t.direct = true
            return t
        }
        val page = Http.getText("https://www.5nd.com/ting/$key.html", "https://www.5nd.com/", 6000)
        var url: String? = null
        if (page != null) {
            val m = Pattern.compile("(?:var\\s+urlht\\s*=\\s*|data-play=)\"([^\"]+\\.mp3)\"").matcher(page)
            if (m.find()) {
                val path = m.group(1).orEmpty().replaceFirst(Regex("^https?://[^/]+/"), "").replaceFirst(Regex("^/+"), "")
                url = "https://mpge.5nd.com/$path"
            }
        }
        if (url == null) return Try.fail(c, "5nd 页面未找到音频地址")
        FIVE_ND_CACHE[key] = url
        val t = Try.ok(c, url, "5nd")
        t.direct = true
        return t
    }

    // ------------------------------------------------------------ native resolvers（替代洛雪 JS）
    fun qqResolveVkeys(mid: String): String? {
        val d = parseJsonObject(Http.getText("https://api.vkeys.cn/v2/music/tencent/geturl?mid=" + Http.enc(mid) + "&quality=6", "https://api.vkeys.cn/", 4500)) ?: return null
        var url: String = d.optString("url", "")
        if (url.isEmpty()) {
            val data = d.optJSONObject("data")
            if (data != null) url = data.optString("url", "")
        }
        return if (url.startsWith("http")) url else null
    }

    fun kuwoAnti(rid: String): String? {
        var body = Http.getText("http://antiserver.kuwo.cn/anti.s?type=convert_url&format=mp3&response=url&rid=MUSIC_" + Http.enc(rid), "http://www.kuwo.cn/", 6000) ?: return null
        body = body.trim()
        return if (body.startsWith("http")) body else null
    }

    fun kugouResolve(hash: String): String? {
        val body = Http.getText("http://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo&hash=" + Http.enc(hash), "http://m.kugou.com/", 6000)
        val d = parseJsonObject(body) ?: return null
        val url: String = d.optString("url", "")
        return if (url.startsWith("http")) url else null
    }

    /** 不走洛雪 JS 的原生解析分支：按来源平台选免费/公开接口，并过滤试听残片。 */
    fun resolveNative(c: Song): Try {
        try {
            if ("tx" == c.source) {
                val url = qqResolveVkeys(c.id) ?: return Try.fail(c, "QQ音乐取链失败")
                if (audioLooksFull(url, c.duration)) return Try.ok(c, url, "QQ音乐")
                return Try.fail(c, "QQ音乐仅返回试听片段")
            }
            if ("wy" == c.source) {
                val url = neteaseOuter(c.id)
                if (url != null) {
                    if (audioLooksFull(url, c.duration)) return Try.ok(c, url, "网易云")
                    return Try.fail(c, "网易云仅返回试听片段")
                }
                return Try.fail(c, "网易云无免费外链")
            }
            if ("kw" == c.source) {
                val url = kuwoAnti(c.id)
                if (url != null) {
                    if (audioLooksFull(url, c.duration)) return Try.ok(c, url, "酷我")
                    return Try.fail(c, "酷我仅返回试听片段")
                }
                return Try.fail(c, "酷我取链失败")
            }
            if ("kg" == c.source) {
                val url = kugouResolve(c.id)
                if (url != null) {
                    if (audioLooksFull(url, c.duration)) return Try.ok(c, url, "酷狗")
                    return Try.fail(c, "酷狗仅返回试听片段")
                }
                return Try.fail(c, "酷狗无免费外链")
            }
            if ("mg" == c.source) {
                val url = ExtraSources.miguResolve(c)
                if (url != null) {
                    if (audioLooksFull(url, c.duration)) return Try.ok(c, url, "咪咕")
                    return Try.fail(c, "咪咕仅返回试听片段")
                }
                return Try.fail(c, "咪咕取链失败")
            }
            if ("bili" == c.source) {
                val url = ExtraSources.bilibiliResolve(c)
                if (url != null) {
                    if (audioLooksFull(url, c.duration)) return Try.ok(c, url, "B站音频")
                    return Try.fail(c, "B站音频长度不足")
                }
                return Try.fail(c, "B站音频取链失败")
            }
            if ("5sing" == c.source) {
                val url = ExtraSources.fivesingResolve(c)
                if (url != null) {
                    if (audioLooksFull(url, c.duration)) return Try.ok(c, url, "5sing")
                    return Try.fail(c, "5sing仅返回试听片段")
                }
                return Try.fail(c, "5sing取链失败")
            }
            return Try.fail(c, "不支持的来源")
        } catch (e: Exception) {
            return Try.fail(c, e.message ?: "")
        }
    }

    // ------------------------------------------------------------ aggregation
    fun <T> parallel(tasks: List<Callable<T>>, timeoutMs: Long): MutableList<T> {
        val ecs = ExecutorCompletionService<T>(POOL)
        val fs = ArrayList<Future<T>>()
        for (t in tasks) fs.add(ecs.submit(t))
        val out = ArrayList<T>()
        val deadline = System.currentTimeMillis() + timeoutMs
        for (i in fs.indices) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            try {
                val f = ecs.poll(left, TimeUnit.MILLISECONDS) ?: break
                val v = f.get()
                if (v != null) out.add(v)
            } catch (ignore: Exception) {
            }
        }
        for (f in fs) f.cancel(true)
        return out
    }

    private fun parallelSongLists(tasks: List<Callable<MutableList<Song>>>, timeoutMs: Long, minNonEmpty: Int, softDeadlineMs: Long): MutableList<MutableList<Song>> {
        val ecs = ExecutorCompletionService<MutableList<Song>>(POOL)
        val fs = ArrayList<Future<MutableList<Song>>>()
        for (t in tasks) fs.add(ecs.submit(t))
        val out = ArrayList<MutableList<Song>>()
        var nonEmpty = 0
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs
        val softDeadline = started + softDeadlineMs
        for (i in fs.indices) {
            val now = System.currentTimeMillis()
            val targetEnd = if (nonEmpty >= minNonEmpty) minOf(deadline, maxOf(now + 150L, softDeadline)) else deadline
            val left = targetEnd - now
            if (left <= 0) break
            try {
                val f = ecs.poll(left, TimeUnit.MILLISECONDS) ?: break
                val v = f.get()
                if (v != null) {
                    out.add(v)
                    if (v.isNotEmpty()) nonEmpty++
                }
            } catch (ignore: Exception) {
            }
        }
        for (f in fs) f.cancel(true)
        return out
    }

    const val PREF_WY = 0
    const val PREF_TX = 1
    const val PREF_MG = 2
    const val PREF_KG = 3
    const val PREF_KW = 4
    const val PREF_5SING = 6
    const val PREF_BILI = 7
    const val PREF_5ND = 8

    fun searchAll(query: String?, artist: String?): MutableList<Song> {
        val q = query?.trim() ?: ""
        val tasks = ArrayList<Callable<MutableList<Song>>>()
        tasks.add(Callable { searchNetease(q, 10) })
        tasks.add(Callable { searchQq(q, 10) })
        tasks.add(Callable { ExtraSources.searchMigu(q, 10) })
        tasks.add(Callable { searchKugou(q, 10) })
        tasks.add(Callable { searchKuwo(q, 10) })
        tasks.add(Callable { search58ae(q, 10) })
        tasks.add(Callable { ExtraSources.searchFivesing(q, 8) })
        tasks.add(Callable { ExtraSources.searchBilibili(q, 8) })
        tasks.add(Callable { search5nd(q, 8) })
        val results = parallelSongLists(tasks, timeoutMs = 4800, minNonEmpty = 4, softDeadlineMs = 2800)

        val dedupMap = LinkedHashMap<String, Song>()
        for (part in results) for (it in part) {
            if (it.title.isEmpty()) continue
            val k = it.key()
            val ex = dedupMap[k]
            if (ex != null) {
                if (it.mediaMid.isNotEmpty() && ex.mediaMid.isEmpty()) ex.mediaMid = it.mediaMid
                continue
            }
            dedupMap[k] = it
        }
        var dedup: MutableList<Song> = ArrayList(dedupMap.values)

        // 同平台同题同歌手：有专辑版则丢弃无专辑的副本（多为伴奏/纯音乐重传）
        val hasAlbum = HashMap<String, Boolean>()
        for (it in dedup) if (it.album.isNotEmpty()) hasAlbum[it.source + "\u0001" + normTitle(it.title) + "\u0001" + normTitle(it.artist)] = true
        val filtered = ArrayList<Song>()
        for (it in dedup) {
            if (it.album.isNotEmpty() || !hasAlbum.containsKey(it.source + "\u0001" + normTitle(it.title) + "\u0001" + normTitle(it.artist))) filtered.add(it)
        }
        dedup = filtered

        // 封面补全（优先网易云封面，再退到同名 base title）
        val covers = HashMap<String, String>()
        for (it in dedup) if ("wy" == it.source && it.thumb.isNotEmpty()) {
            val k1 = normTitle(it.title) + "\u0001" + normTitle(it.artist)
            if (!covers.containsKey(k1)) covers[k1] = it.thumb
            val k2 = normTitle(it.title)
            if (!covers.containsKey(k2)) covers[k2] = it.thumb
        }
        for (it in dedup) {
            if (it.thumb.isNotEmpty()) continue
            val t = covers[normTitle(it.title) + "\u0001" + normTitle(it.artist)]
            it.thumb = t ?: (covers[normTitle(it.title)] ?: "")
        }
        val baseCovers = HashMap<String, String>()
        val baseCoversAny = HashMap<String, String>()
        for (it in dedup) if (it.thumb.isNotEmpty()) {
            val b = baseTitle(it.title)
            val k = b + "\u0001" + normTitle(it.artist)
            if (!baseCovers.containsKey(k)) baseCovers[k] = it.thumb
            if (!baseCoversAny.containsKey(b)) baseCoversAny[b] = it.thumb
        }
        for (it in dedup) {
            if (it.thumb.isNotEmpty()) continue
            val b = baseTitle(it.title)
            val t = baseCovers[b + "\u0001" + normTitle(it.artist)]
            it.thumb = t ?: (baseCoversAny[b] ?: "")
        }
        // 5nd 无时长：按同名同歌手（或唯一 base title）从其他平台补齐
        val durExact = HashMap<String, Int>()
        val durBase = HashMap<String, HashMap<Int, Boolean>>()
        for (it in dedup) {
            if (it.duration <= 0) continue
            val a = normTitle(it.artist)
            val t = normTitle(it.title)
            if (!durExact.containsKey(t + "\u0001" + a)) durExact[t + "\u0001" + a] = it.duration
            if (!VERSION_MARK.matcher(it.title).find()) {
                val k = baseTitle(it.title) + "\u0001" + a
                var mm = durBase[k]
                if (mm == null) {
                    mm = HashMap()
                    durBase[k] = mm
                }
                mm[it.duration] = true
            }
        }
        for (it in dedup) {
            if (it.duration > 0) continue
            val a = normTitle(it.artist)
            var d: Int? = durExact[normTitle(it.title) + "\u0001" + a]
            if (d == null && !VERSION_MARK.matcher(it.title).find()) {
                val mm = durBase[baseTitle(it.title) + "\u0001" + a]
                if (mm != null && mm.size == 1) d = mm.keys.iterator().next()
            }
            if (d != null) it.duration = d
        }

        val qn = normTitle(q)
        val tokens = if (q.trim().isEmpty()) emptyArray() else q.trim().split(Regex("\\s+")).toTypedArray()
        val cleanQ = !VERSION_MARK.matcher(q).find()
        val art = artist ?: ""
        Collections.sort(dedup) { a, b -> score(b, tokens, qn, cleanQ, art) - score(a, tokens, qn, cleanQ, art) }
        return dedup
    }

    private fun prefOf(source: String?): Int = when (source) {
        "wy" -> PREF_WY
        "tx" -> PREF_TX
        "mg" -> PREF_MG
        "kg" -> PREF_KG
        "kw" -> PREF_KW
        "5sing" -> PREF_5SING
        "bili" -> PREF_BILI
        "5nd" -> PREF_5ND
        else -> 8
    }

    private fun score(it: Song, tokens: Array<String>, qn: String, cleanQ: Boolean, artist: String): Int {
        val tn = normTitle(it.title)
        val ca = normTitle(it.artist)
        val artistHits = ArrayList<String>()
        for (t in tokens) {
            if (t.length >= 2 && ca.isNotEmpty()) {
                val nt = normTitle(t)
                if (ca.contains(nt) || nt.contains(ca)) artistHits.add(t)
            }
        }
        val restB = StringBuilder()
        for (t in tokens) if (!artistHits.contains(t)) restB.append(normTitle(t))
        val rest = if (restB.isNotEmpty()) restB.toString() else qn
        var s = 0
        if (tn.isNotEmpty() && rest.isNotEmpty()) {
            if (tn == rest) s += 100
            else if (rest.contains(tn) || tn.contains(rest)) s += 55
        }
        if (artistHits.isNotEmpty()) s += 90
        if (artist.isNotEmpty() && artistMatches(it.artist, artist)) s += 80
        if (cleanQ && VERSION_MARK.matcher(it.title).find()) s -= 40
        if (cleanQ && MEDLEY_MARK.matcher(it.title).find()) s -= 70
        if (cleanQ && it.duration > 0 && it.duration < 60) s -= 50
        return s + (8 - prefOf(it.source))
    }

    fun searchRelevant(cand: Song, query: String): Boolean {
        val qn = normTitle(query)
        val tn = normTitle(cand.title)
        val an = normTitle(cand.artist)
        if (qn.isEmpty() || tn.isEmpty()) return true
        if (tn == qn || tn.contains(qn) || qn.contains(tn)) return true
        val tokens = query.trim().split(Regex("\\s+"))
        var any = false
        for (t in tokens) {
            if (t.length < 2) continue
            any = true
            if (!(tn + an).contains(normTitle(t))) return false
        }
        return any
    }

    fun relevanceScore(cand: Song, title: String?, artist: String?): Int {
        val tn = normTitle(title)
        val an = normTitle(artist)
        val ct = normTitle(cand.title)
        val ca = normTitle(cand.artist)
        if (tn.isEmpty() || ct.isEmpty()) return 0
        if (ct != tn && !ct.contains(tn) && !tn.contains(ct)) return 0
        val mn = Math.min(tn.length, ct.length)
        val mx = Math.max(tn.length, ct.length)
        if (mx > 0 && mn.toDouble() / mx < 0.75) return 0
        var score = 60
        if (an.isNotEmpty() && ca.isNotEmpty() && (ca == an || ca.contains(an) || an.contains(ca))) score += 40
        return score
    }

    // ------------------------------------------------------------ auto resolve（竞速：下歌吧 vs 原生）
    fun attempt(c: Song): Try {
        if ("5nd" == c.source) return resolve5nd(c)
        if (c.source == "mg" || c.source == "bili" || c.source == "5sing") {
            return resolveNative(c)
        }
        val ecs = ExecutorCompletionService<Try>(POOL)
        var branches = 0
        if (jxAvailable()) {
            ecs.submit(Callable { jxResolveCandidate(c) })
            branches++
        }
        ecs.submit(Callable { resolveNative(c) })
        branches++
        val errs = ArrayList<String>()
        for (i in 0 until branches) {
            try {
                val f = ecs.poll(16000, TimeUnit.MILLISECONDS)
                if (f == null) {
                    errs.add("超时")
                    break
                }
                val t = f.get()
                if (t != null && t.ok) return t
                if (t != null) errs.add(t.error)
            } catch (e: Exception) {
                errs.add(e.message ?: "")
            }
        }
        val sb = StringBuilder()
        for (e in errs) {
            if (sb.isNotEmpty()) sb.append(" / ")
            sb.append(e)
        }
        return Try.fail(c, if (sb.isNotEmpty()) sb.toString() else "解析失败")
    }

    /**
     * 快速点播通道：
     * 1) 命中 7 分钟 URL 内存缓存 -> 0ms 返回；
     * 2) 已知平台与曲目 ID（tx/kw/kg/5nd）直接先并发取链，省去 6 平台聚合搜索的 3~7s 等待；
     * 3) wy（常有 VIP 需跨平台替补）将直连尝试与跨平台解析并发竞速；直连失败再兜底跨平台。
     */
    fun fastResolve(s: Song): Resolved {
        if (s.resolvedUrl.startsWith("/")) {
            return Resolved().apply { ok = true; url = s.resolvedUrl; song = s; resolver = "本地缓存" }
        }
        peekCachedUrl(s)?.let { return it }
        if (s.source.isNotBlank() && s.id.isNotBlank() && s.source != "soda") {
            if ("wy" == s.source) {
                val ecs = ExecutorCompletionService<Resolved>(POOL)
                val fDirect = ecs.submit(Callable {
                    val t = attempt(s)
                    Resolved().apply {
                        ok = t.ok; url = t.url; resolver = t.resolver; song = t.song ?: s; direct = t.direct; error = t.error; tried = 1
                    }
                })
                val fAuto = ecs.submit(Callable { autoResolve(s.title, s.artist, s.album, "", s.duration, "") })
                try {
                    for (k in 0 until 2) {
                        val f = ecs.poll(18000, TimeUnit.MILLISECONDS) ?: break
                        val r = runCatching { f.get() }.getOrNull() ?: continue
                        if (r.ok && r.url.isNotBlank()) {
                            putUrlCache(s, r)
                            return r
                        }
                        if (f === fAuto) return r
                    }
                } finally {
                    fDirect.cancel(true)
                    fAuto.cancel(true)
                }
            } else {
                val t0 = System.currentTimeMillis()
                val directTry = attempt(s)
                if (directTry.ok && directTry.url.isNotBlank()) {
                    android.util.Log.i(
                        "CheJiResolver",
                        "fast-resolved in ${System.currentTimeMillis() - t0}ms via ${directTry.resolver} -> ${s.source} | ${s.title} | ${s.artist} | id=${s.id}"
                    )
                    val res = Resolved().apply {
                        ok = true
                        url = directTry.url
                        resolver = directTry.resolver
                        song = directTry.song ?: s
                        direct = directTry.direct
                        tried = 1
                    }
                    putUrlCache(s, res)
                    return res
                }
            }
        }
        val fallback = autoResolve(s.title, s.artist, s.album, "", s.duration, if ("tx" == s.source) s.id else "")
        if (fallback.ok) putUrlCache(s, fallback)
        return fallback
    }

    private fun cleanSearchArtist(raw: String?): String {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return ""
        return s.split('/', '、', ',', '，', '&')
            .firstOrNull { it.isNotBlank() }
            ?.replace(Regex("[（(][^）)]*[）)]"), "")
            ?.trim()
            .orEmpty()
    }

    fun autoResolve(title: String?, artist0: String?, album0: String?, query: String?, duration: Int, mid0: String?): Resolved {
        val artist = artist0 ?: ""
        val primaryArtist = cleanSearchArtist(artist)
        val album = album0 ?: ""
        val targetDur = duration
        val q = if (query == null || query.trim().isEmpty()) "$title $primaryArtist".trim() else query
        var candidates: MutableList<Song> = ArrayList(searchAll(q, artist))
        if (candidates.size < 4 && artist.isNotEmpty()) {
            val seen = HashMap<String, Boolean>()
            for (c in candidates) seen[c.key()] = true
            for (c in searchAll(title, artist)) if (!seen.containsKey(c.key())) {
                seen[c.key()] = true
                candidates.add(c)
            }
        }
        val rel = ArrayList<Song>()
        for (c in candidates) {
            if (relevanceScore(c, title, artist) < 60) continue
            // 收紧时长容差（80%~120%），拦截短剪辑、试听版和加速版
            if (targetDur >= 60 && c.duration > 0 && (c.duration < targetDur * 80 / 100 || c.duration > targetDur * 120 / 100)) continue
            rel.add(c)
        }
        candidates = rel
        if (candidates.isEmpty()) {
            val r = Resolved()
            r.error = "未找到匹配歌曲（各平台均无对应曲目）"
            return r
        }
        val mid = mid0?.trim() ?: ""
        if (mid.isNotEmpty()) {
            val pinned = candidates.firstOrNull { "tx" == it.source && it.id.equals(mid, ignoreCase = true) }
            if (pinned != null) pinned.pin = true
            else {
                val p = Song("tx", mid, title, artist, album, "", targetDur)
                p.pin = true
                candidates.add(0, p)
            }
        }
        val cleanQ = !VERSION_MARK.matcher(title ?: "").find()
        val fTitle = title ?: ""
        val fArtist = artist
        fun rank(c: Song): IntArray {
            val fallbackOnly = if ("5nd" == c.source || "bili" == c.source) 2 else 0
            val pin = if (c.pin) 0 else 1
            val artistOk = if (artistMatches(c.artist, fArtist)) 0 else 1
            val ver = if (cleanQ && (VERSION_MARK.matcher(c.title).find() || MEDLEY_MARK.matcher(c.title).find())) 1 else 0
            return intArrayOf(fallbackOnly, pin, artistOk, ver, -relevanceScore(c, fTitle, fArtist))
        }
        candidates.sortWith(Comparator { a, b ->
            val ra = rank(a)
            val rb = rank(b)
            for (i in ra.indices) if (ra[i] != rb[i]) return@Comparator ra[i] - rb[i]
            0
        })
        val mainExact = ArrayList<Song>()
        val five = ArrayList<Song>()
        var pinnedSong: Song? = null
        val primaryArtNorm = normTitle(cleanSearchArtist(fArtist))
        for (c in candidates) {
            if (c.pin && "tx" == c.source && pinnedSong == null) {
                pinnedSong = c
                continue
            }
            if ("5nd" == c.source || "bili" == c.source) {
                val ok = fArtist.isEmpty() || artistMatches(c.artist, fArtist) ||
                    (primaryArtNorm.length >= 2 && normTitle(c.title).contains(primaryArtNorm))
                if (ok && five.size < 3) five.add(c)
            } else if (fArtist.isEmpty() || artistMatches(c.artist, fArtist)) {
                if (mainExact.size < 12) mainExact.add(c)
            }
        }
        val batches = ArrayList<List<Song>>()
        if (pinnedSong != null) {
            batches.add(listOf(pinnedSong))
        }
        var i = 0
        while (i < mainExact.size) {
            batches.add(ArrayList(mainExact.subList(i, Math.min(mainExact.size, i + 4))))
            i += 4
        }
        if (five.isNotEmpty()) batches.add(five)
        if (batches.isEmpty()) {
            val r = Resolved()
            r.error = "未找到匹配的完整音源（已过滤异名/翻唱）"
            return r
        }

        val errors = ArrayList<String>()
        for (batch in batches) {
            val ecs = ExecutorCompletionService<Try>(POOL)
            val fs = ArrayList<Future<Try>>()
            for (c in batch) fs.add(ecs.submit(Callable { attempt(c) }))
            for (j in fs.indices) {
                var t: Try? = null
                try {
                    val f = ecs.poll(20000, TimeUnit.MILLISECONDS) ?: break
                    t = f.get()
                } catch (ignore: Exception) {
                    continue
                }
                if (t == null) continue
                if (t.ok) {
                    for (ff in fs) ff.cancel(true)
                    android.util.Log.i(
                        "CheJiResolver",
                        "resolved via ${t.resolver} -> ${t.song?.let { "${it.source} | ${it.title} | ${it.artist} | ${it.duration}s | id=${it.id}" } ?: "?"} | url=${t.url}"
                    )
                    val res = Resolved()
                    res.ok = true
                    res.url = t.url
                    res.resolver = t.resolver
                    res.song = t.song
                    res.direct = t.direct
                    res.tried = errors.size + 1
                    res.candidates.addAll(candidates.take(8))
                    putUrlCache(t.song, res)
                    return res
                }
                errors.add(batchLabel(t!!))
            }
        }

        // 全部失败：探测同名其他歌手版本作为备选
        val out = Resolved()
        try {
            val tried = HashMap<String, Boolean>()
            for (c in candidates) tried[c.key()] = true
            val tn = normTitle(title)
            val seenTA = HashMap<String, Boolean>()
            val alts = ArrayList<Song>()
            for (c in searchAll(title, 30, artist)) {
                val k = normTitle(c.title) + "\u0001" + normTitle(c.artist)
                if (tried.containsKey(c.key()) || seenTA.containsKey(k)) continue
                if (normTitle(c.title) != tn || artistMatches(c.artist, artist)) continue
                seenTA[k] = true
                alts.add(c)
                if (alts.size >= 5) break
            }
            if (alts.isNotEmpty()) {
                val ecs = ExecutorCompletionService<Try>(POOL)
                val fs = ArrayList<Future<Try>>()
                for (c in alts) fs.add(ecs.submit(Callable { attempt(c) }))
                for (j in fs.indices) {
                    try {
                        val f = ecs.poll(15000, TimeUnit.MILLISECONDS) ?: break
                        val t = f.get()
                        if (t != null && t.ok) {
                            val ts = t.song!!
                            val s = Song(ts.source, ts.id, ts.title, ts.artist, ts.album, ts.thumb, ts.duration)
                            s.resolvedUrl = t.url
                            out.alternatives.add(s)
                        }
                    } catch (ignore: Exception) {
                    }
                }
                if (targetDur > 0) Collections.sort(out.alternatives) { a, b -> Math.abs(a.duration - targetDur) - Math.abs(b.duration - targetDur) }
            }
        } catch (ignore: Exception) {
        }
        out.ok = false
        out.error = "各音源（QQ音乐/酷我/网易云/酷狗/下歌吧/5nd）在 ${errors.size} 个候选中均未找到可播链接（原曲可能是付费专享）"
        if (out.alternatives.isNotEmpty()) out.error += "，可改播下列同名版本"
        if (errors.isNotEmpty()) out.resolver = errors[0]
        return out
    }

    private fun batchLabel(t: Try): String {
        val src = t.song?.source ?: "?"
        val e = t.error
        return src + ":" + (if (e.length > 40) e.substring(0, 40) else e)
    }

    fun searchAll(q: String?, limit: Int, artist: String?): MutableList<Song> {
        val all = searchAll(q, artist)
        return if (all.size > limit) ArrayList(all.subList(0, limit)) else all
    }

    // ------------------------------------------------------------ lyrics
    private val LYRIC_CACHE: MutableMap<String, Lyrics> = Collections.synchronizedMap(HashMap())

    fun fetchLyrics(title0: String?, artist0: String?): Lyrics? {
        val title = title0 ?: ""
        val artist = artist0 ?: ""
        val primaryArtist = cleanSearchArtist(artist)
        val q = "$title $primaryArtist".trim()
        if (q.isEmpty()) return null
        val key = (title.trim() + "\u0001" + artist.trim()).lowercase()
        val cached = LYRIC_CACHE[key]
        if (cached != null) return cached
        val ecs = ExecutorCompletionService<Lyrics>(POOL)
        ecs.submit(Callable { lyricsNetease(title, artist) })
        ecs.submit(Callable { lyricsKugou(title, artist) })
        ecs.submit(Callable { lyricsLrclib(title, artist) })
        var best: Lyrics? = null
        for (i in 0 until 3) {
            try {
                val f = ecs.poll(6000, TimeUnit.MILLISECONDS) ?: break
                val l = f.get()
                if (l != null && !l.lrc.isNullOrBlank()) {
                    if (best == null || (!best.synced && l.synced)) best = l
                    if (best.synced) break
                }
            } catch (ignore: Exception) {
            }
        }
        if (best != null) {
            best.lrc = best.lrc!!.trim()
            best.parse()
            LYRIC_CACHE[key] = best
        }
        return best
    }

    private fun lyricArtistOk(candArtist: String?, wantArtist: String): Boolean {
        if (wantArtist.isBlank()) return true
        return artistMatches(candArtist, wantArtist)
    }

    fun lyricsNetease(title: String, artist: String): Lyrics? {
        try {
            val primaryArtist = cleanSearchArtist(artist)
            val q = "$title $primaryArtist".trim()
            var cands = searchNetease(q, 8)
            if (cands.isEmpty() && artist.isNotEmpty()) cands = searchNetease(title, 8)
            val rel = ArrayList<Song>()
            for (c in cands) {
                if (relevanceScore(c, title, artist) >= 60 && lyricArtistOk(c.artist, artist)) rel.add(c)
            }
            for (i in 0 until Math.min(rel.size, 3)) {
                val url = "https://music.163.com/api/song/lyric?id=${rel[i].id}&lv=1&kv=1&tv=-1"
                val d = parseJsonObject(Http.getText(url, "https://music.163.com/", 4000)) ?: continue
                val lrcO = d.optJSONObject("lrc")
                val lrc = (if (lrcO == null) "" else lrcO.optString("lyric", "")).trim()
                if (lrc.isEmpty()) continue
                val l = Lyrics()
                l.synced = lrc.contains("[")
                l.lrc = lrc
                l.source = "网易云词库"
                return l
            }
        } catch (ignore: Exception) {
        }
        return null
    }

    /** 酷狗免费公开歌词接口（补齐抖音/冷门独立曲目同步歌词）。 */
    fun lyricsKugou(title: String, artist: String): Lyrics? {
        try {
            val primaryArtist = cleanSearchArtist(artist)
            val q = "$title $primaryArtist".trim()
            if (q.isEmpty()) return null
            val searchUrl = "http://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=${Http.enc(q)}&hash="
            val d = parseJsonObject(Http.getText(searchUrl, "http://www.kugou.com/", 4000)) ?: return null
            val cands = d.optJSONArray("candidates") ?: return null
            for (i in 0 until Math.min(cands.length(), 5)) {
                val o = cands.optJSONObject(i) ?: continue
                val sName = o.optString("song", "")
                val sArt = o.optString("singer", "")
                val probeSong = Song("kg", "", sName, sArt, "", "", 0)
                if (relevanceScore(probeSong, title, artist) < 60 || !lyricArtistOk(sArt, artist)) continue
                val id = o.optString("id", "")
                val key = o.optString("accesskey", "")
                if (id.isEmpty() || key.isEmpty()) continue
                val dlUrl = "http://lyrics.kugou.com/download?ver=1&client=pc&id=${Http.enc(id)}&accesskey=${Http.enc(key)}&fmt=lrc&charset=utf8"
                val r = parseJsonObject(Http.getText(dlUrl, "http://www.kugou.com/", 4000)) ?: continue
                val b64 = r.optString("content", "").trim()
                if (b64.isEmpty()) continue
                val text = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8).trim()
                if (text.isEmpty()) continue
                val l = Lyrics()
                l.synced = text.contains("[")
                l.lrc = text
                l.source = "酷狗词库"
                return l
            }
        } catch (ignore: Exception) {
        }
        return null
    }

    fun lyricsLrclib(title: String, artist: String): Lyrics? {
        try {
            val primaryArtist = cleanSearchArtist(artist)
            val q = "$title $primaryArtist".trim()
            val raw = Http.getText("https://lrclib.net/api/search?q=" + Http.enc(q), "https://lrclib.net/", 4500) ?: return null
            val arr = JSONArray(raw)
            val matched = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val tn = o.optString("trackName", "")
                val an = o.optString("artistName", "")
                val probeSong = Song("lrc", "", tn, an, "", "", 0)
                if (relevanceScore(probeSong, title, artist) >= 60 && lyricArtistOk(an, artist)) matched.add(o)
            }
            for (o in matched) {
                val s = o.optString("syncedLyrics", "").trim()
                if (s.isNotEmpty()) {
                    val l = Lyrics()
                    l.synced = true
                    l.lrc = s
                    l.source = "LRCLIB"
                    return l
                }
            }
            for (o in matched) {
                val s = o.optString("plainLyrics", "").trim()
                if (s.isNotEmpty()) {
                    val l = Lyrics()
                    l.synced = false
                    l.lrc = s
                    l.source = "LRCLIB"
                    return l
                }
            }
        } catch (ignore: Exception) {
        }
        return null
    }

    // ------------------------------------------------------------ QQ charts / playlists
    fun qqPost(payload: JSONObject): JSONObject? {
        return try {
            val h = HashMap<String, String>()
            h["Referer"] = "https://y.qq.com/"
            h["Origin"] = "https://y.qq.com"
            h["Content-Type"] = "application/json"
            val r = Http.request("POST", "https://u.y.qq.com/cgi-bin/musicu.fcg", h, payload.toString(), 10000, true, Http.UA)
            if (r.code < 200 || r.code >= 300) return null
            parseJsonObject(r.body)
        } catch (e: Exception) {
            null
        }
    }

    fun commObj(): JSONObject {
        val comm = JSONObject()
        comm.put("ct", 24)
        comm.put("cv", 0)
        return comm
    }

    fun getQqCharts(): MutableList<ChartGroup> {
        val groups = ArrayList<ChartGroup>()
        try {
            val param = JSONObject()
            val top = JSONObject().put("module", "musicToplist.ToplistInfoServer").put("method", "GetAll").put("param", param)
            val payload = JSONObject().put("comm", commObj()).put("toplist", top)
            val res = qqPost(payload) ?: return groups
            val toplist = res.optJSONObject("toplist")
            val data = toplist?.optJSONObject("data")
            val gs = data?.optJSONArray("group") ?: return groups
            for (i in 0 until gs.length()) {
                val g = gs.optJSONObject(i) ?: continue
                val cg = ChartGroup()
                cg.name = g.optString("groupName", "排行榜")
                val ts = g.optJSONArray("toplist")
                if (ts != null) for (j in 0 until ts.length()) {
                    val t = ts.optJSONObject(j) ?: continue
                    val id: String = t.optString("topId")
                    val title: String = t.optString("title", "").trim()
                    if (id.isEmpty() || title.isEmpty()) continue
                    val ci = ChartInfo()
                    ci.id = id
                    ci.title = title
                    ci.period = t.optString("period", "")
                    ci.cover = t.optString("frontPicUrl", t.optString("mbFrontPicUrl", ""))
                    ci.update = t.optString("updateTips", "")
                    val hits = t.optJSONArray("song")
                    if (hits != null) for (n in 0 until minOf(3, hits.length())) {
                        val hit = hits.optJSONObject(n) ?: continue
                        val songTitle = hit.optString("title")
                        val singer = hit.optString("singerName")
                        if (songTitle.isNotBlank()) ci.highlights.add(listOf(songTitle, singer).filter { it.isNotBlank() }.joinToString(" · "))
                    }
                    cg.items.add(ci)
                }
                if (cg.items.isNotEmpty()) groups.add(cg)
            }
        } catch (ignore: Exception) {
        }
        return groups
    }

    fun getQqChartDetail(topId: String?, num: Int): ChartDetail {
        val out = ChartDetail()
        var offset = 0
        try {
            val top = topId!!.trim().toLong()
            while (out.songs.size < num) {
                val batch = Math.min(100, num - out.songs.size)
                val param = JSONObject().put("topId", top).put("offset", offset).put("num", batch)
                val payload = JSONObject().put("comm", commObj())
                    .put("detail", JSONObject().put("module", "musicToplist.ToplistInfoServer").put("method", "GetDetail").put("param", param))
                val res = qqPost(payload) ?: break
                val detail = res.optJSONObject("detail")
                val data = detail?.optJSONObject("data") ?: break
                val info = data.optJSONObject("data")
                if (offset == 0 && info != null) out.title = info.optString("title", "")
                val raw = data.optJSONArray("songInfoList")
                if (raw == null || raw.length() == 0) break
                for (i in 0 until raw.length()) {
                    val s = raw.optJSONObject(i) ?: continue
                    val name = s.optString("name", s.optString("title", "")).trim()
                    if (name.isEmpty()) continue
                    val mid: String = s.optString("mid", s.optString("songmid", ""))
                    val so = Song("tx", mid, name, joinSinger(s.optJSONArray("singer")), albumName(s.optJSONObject("album")), qqAlbumCover(s.optJSONObject("album")), s.optInt("interval", 0))
                    so.pin = true
                    out.songs.add(so)
                }
                offset += raw.length()
                if (raw.length() < batch) break
            }
        } catch (ignore: Exception) {
        }
        return out
    }

    private fun joinSinger(arr: JSONArray?): String {
        val sb = StringBuilder()
        if (arr != null) for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            if (a.optString("name").isEmpty()) continue
            if (sb.isNotEmpty()) sb.append(" / ")
            sb.append(a.optString("name"))
        }
        return sb.toString()
    }

    private fun albumName(al: JSONObject?): String = al?.optString("name", "") ?: ""

    private fun qqAlbumCover(al: JSONObject?): String {
        val mid = al?.optString("mid", "")?.trim() ?: ""
        return if (mid.isEmpty()) "" else "https://y.qq.com/music/photo_new/T002R300x300M000$mid.jpg"
    }

    /** 歌单分类列表 [items, total, hasMore] */
    fun getQqPlaylists(catId: Int, offset: Int, size: Int): PlaylistResult {
        val items = ArrayList<PlaylistInfo>()
        var consumed = -1
        var total = 0
        try {
            val param = JSONObject().put("id", catId).put("sin", offset).put("size", size).put("order", 5).put("is_parent", 0)
            val payload = JSONObject().put("comm", commObj())
                .put("pl", JSONObject().put("module", "playlist.PlayListPlazaServer").put("method", "get_playlist_by_tag").put("param", param))
            val res = qqPost(payload)
            val pl = res?.optJSONObject("pl")
            val d = pl?.optJSONObject("data")
            if (d != null) {
                total = d.optInt("total", 0)
                val arr = d.optJSONArray("v_playlist")
                consumed = arr?.length() ?: -1
                if (arr != null) for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val pid: String = p.optString("tid")
                    val title: String = p.optString("title", "").trim()
                    if (pid.isEmpty() || pid == "0" || title.isEmpty()) continue
                    val pi = PlaylistInfo()
                    pi.id = pid
                    pi.title = title
                    pi.cover = p.optString("cover_url_medium", p.optString("cover_url_small", ""))
                    pi.listenNum = p.optLong("access_num", 0)
                    val creator = p.optJSONObject("creator_info")
                    pi.creator = if (creator == null) "" else creator.optString("nick", "")
                    items.add(pi)
                }
            }
        } catch (ignore: Exception) {
        }
        val hasMore = if (total > 0) (offset + consumed) < total else consumed == size
        return PlaylistResult(items, total, hasMore, consumed.coerceAtLeast(0), consumed < 0)
    }

    fun getQqPlaylistDetail(dissId: String?, offset: Int, num: Int, fetchAll: Boolean): PlaylistPage {
        val page = PlaylistPage()
        val maxTotal = 500
        var curOffset = offset
        var total = 0
        try {
            val id = dissId!!.trim().toLong()
            while (true) {
                val batch = if (fetchAll) 100 else num
                val param = JSONObject().put("disstid", id).put("song_begin", curOffset).put("song_num", batch)
                val payload = JSONObject().put("comm", commObj())
                    .put("detail", JSONObject().put("module", "srf_diss_info.DissInfoServer").put("method", "CgiGetDiss").put("param", param))
                val res = qqPost(payload) ?: break
                val detail = res.optJSONObject("detail")
                val data = detail?.optJSONObject("data") ?: break
                val dirinfo = data.optJSONObject("dirinfo")
                if (total == 0) total = data.optInt("total_song_num", dirinfo?.optInt("songnum", 0) ?: 0)
                if (curOffset == offset) page.title = if (dirinfo != null && dirinfo.optString("title", "").isNotEmpty()) dirinfo.optString("title") else data.optString("dissname", page.title)
                val raw = data.optJSONArray("songlist") ?: break
                page.failed=false
                page.consumed+=raw.length()
                if (raw.length() == 0) break
                for (i in 0 until raw.length()) {
                    val s = raw.optJSONObject(i) ?: continue
                    val name = s.optString("name", s.optString("title", "")).trim()
                    if (name.isEmpty()) continue
                    val mid: String = s.optString("mid", s.optString("songmid", ""))
                    val so = Song("tx", mid, name, joinSinger(s.optJSONArray("singer")), albumName(s.optJSONObject("album")), qqAlbumCover(s.optJSONObject("album")), s.optInt("interval", 0))
                    so.pin = true
                    page.songs.add(so)
                }
                curOffset += raw.length()
                if (!fetchAll) break
                if (raw.length() < batch || page.songs.size >= maxTotal) break
                if (total > 0 && curOffset >= total) break
            }
        } catch (ignore: Exception) {
        }
        page.total = if (total > 0) total else page.songs.size
        page.hasMore = if (total > 0) curOffset < total else (!fetchAll && page.songs.size == num)
        return page
    }

    @Volatile
    private var prewarmedAt = 0L

    /** 启动时后台预热音源域名 DNS 与 TLS 连接池，消除首首歌点击时的冷握手延迟（6s -> ~250ms）。 */
    fun prewarm() {
        val now = System.currentTimeMillis()
        if (now - prewarmedAt < 180_000L) return
        prewarmedAt = now
        val endpoints = arrayOf(
            "https://api.vkeys.cn/",
            "https://music.58ae.com/",
            "https://u.y.qq.com/"
        )
        for (ep in endpoints) {
            POOL.execute { runCatching { Http.head(ep, 3500) } }
        }
    }

    fun stateInfo(): String = "jx=" + (if (jxAvailable()) "up" else "cooldown")
}
