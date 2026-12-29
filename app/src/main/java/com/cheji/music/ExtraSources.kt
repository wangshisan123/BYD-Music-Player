package com.cheji.music

import org.json.JSONArray
import org.json.JSONObject

/**
 * 扩展免登录音源（协议参考 guohuiyuan/music-lib）：
 * - mg    咪咕音乐（华语/周杰伦部分免费完整曲目）
 * - bili  B 站纯音频流（DASH 音视频分离，只拉纯音频流，翻唱/Live/DJ 串烧/OST 极全）
 * - 5sing 原创音乐基地（冷门/古风/翻唱补充）
 */
object ExtraSources {
    private const val MIGU_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 9_1 like Mac OS X) AppleWebKit/601.1.46 (KHTML, like Gecko) Version/9.0 Mobile/13B143 Safari/601.1"
    private const val MIGU_APP_UA = "Android_migu/7.41.13 okhttp/3.12.13"
    private const val MIGU_REF = "https://music.migu.cn/"

    private const val BILI_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private const val BILI_REF = "https://www.bilibili.com/"
    @Volatile private var biliBuvid3: String = ""
    @Volatile private var biliBuvidAt: Long = 0L

    private fun biliHeaders(forceRefresh: Boolean = false): Map<String, String> {
        val now = System.currentTimeMillis()
        var buvid = biliBuvid3
        if (forceRefresh || buvid.isEmpty() || now - biliBuvidAt > 6 * 3600_000L) {
            val raw = runCatching {
                Http.request(
                    "GET",
                    "https://api.bilibili.com/x/frontend/finger/spi",
                    mapOf("User-Agent" to BILI_UA, "Referer" to BILI_REF),
                    null, 2500, true, BILI_UA
                ).body
            }.getOrNull()
            val fresh = Sources.parseJsonObject(raw)?.optJSONObject("data")?.optString("b_3").orEmpty().trim()
            if (fresh.isNotEmpty()) {
                buvid = fresh
                biliBuvid3 = fresh
                biliBuvidAt = now
            }
        }
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = BILI_UA
        h["Referer"] = BILI_REF
        if (buvid.isNotEmpty()) h["Cookie"] = "buvid3=$buvid"
        return h
    }


    private const val FIVESING_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    private fun stripHtmlEm(s: String?): String =
        Sources.cleanText(
            (s ?: "")
                .replace("<em class=\"keyword\">", "")
                .replace("<em>", "")
                .replace("</em>", "")
        )

    private fun normalizeUrl(raw: String?): String {
        val u = raw?.trim().orEmpty()
        return when {
            u.startsWith("//") -> "https:$u"
            u.startsWith("http://") || u.startsWith("https://") -> u
            else -> ""
        }
    }

    // ------------------------------------------------------------ 咪咕 (mg)
    fun searchMigu(query: String, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>()
        val sw = Http.enc("""{"song":1,"album":0,"singer":0,"tagSong":0,"mvSong":0,"songlist":0,"bestShow":1}""")
        val url = "http://pd.musicapp.migu.cn/MIGUM2.0/v1.0/content/search_all.do?" +
            "ua=Android_migu&version=5.0.1&text=${Http.enc(query)}&pageNo=1&pageSize=$limit&searchSwitch=$sw"
        val headers = mapOf("User-Agent" to MIGU_UA, "Referer" to MIGU_REF)
        val raw = runCatching { Http.request("GET", url, headers, null, 3200, true, MIGU_UA).body }.getOrNull() ?: return out
        val list = Sources.parseJsonObject(raw)
            ?.optJSONObject("songResultData")
            ?.optJSONArray("result") ?: return out
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val contentId = it.optString("contentId").trim()
            val title = Sources.cleanText(it.optString("name"))
            if (contentId.isEmpty() || title.isEmpty()) continue
            val singers = it.optJSONArray("singers")
            val artist = if (singers != null) {
                (0 until singers.length()).mapNotNull { j -> singers.optJSONObject(j)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
                    .joinToString(" / ")
            } else ""
            val albums = it.optJSONArray("albums")
            val albumObj = albums?.optJSONObject(0)
            val album = Sources.cleanText(albumObj?.optString("name"))
            val albumId = albumObj?.optString("id").orEmpty().trim()
            val imgItems = it.optJSONArray("imgItems")
            var cover = ""
            if (imgItems != null) {
                for (j in 0 until imgItems.length()) {
                    val img = normalizeUrl(imgItems.optJSONObject(j)?.optString("img"))
                    if (img.isNotEmpty()) {
                        cover = img
                        break
                    }
                }
            }
            val copyrightId = it.optString("copyrightId").trim()
            val songId = it.optString("id").trim()
            val resourceType = it.optString("resourceType").ifBlank { "2" }
            val s = Song("mg", contentId, title, artist, album, cover, 0)
            // 复用 mediaMid 轻量存放取链辅助参数：copyrightId|songId|albumId|resourceType
            s.mediaMid = "$copyrightId|$songId|$albumId|$resourceType"
            out.add(s)
        }
        return out
    }

    fun miguResolve(song: Song): String? {
        val contentId = song.id.substringBefore('|').trim()
        if (contentId.isEmpty()) return null
        val meta = song.mediaMid.split('|')
        val copyrightId = meta.getOrNull(0).orEmpty().trim()
        val songId = meta.getOrNull(1).orEmpty().trim()
        val albumId = meta.getOrNull(2).orEmpty().trim()
        val resourceType = meta.getOrNull(3).orEmpty().ifBlank { "2" }
        val headers = mapOf(
            "User-Agent" to MIGU_APP_UA,
            "channel" to "0146832",
            "version" to "7.41.13",
            "Referer" to MIGU_REF
        )
        for (tone in arrayOf("HQ", "PQ", "LQ")) {
            val qs = StringBuilder("netType=01&resourceType=").append(Http.enc(resourceType))
                .append("&contentId=").append(Http.enc(contentId))
                .append("&toneFlag=").append(tone)
            if (copyrightId.isNotEmpty()) qs.append("&copyrightId=").append(Http.enc(copyrightId))
            if (songId.isNotEmpty()) qs.append("&songId=").append(Http.enc(songId))
            if (albumId.isNotEmpty()) qs.append("&albumId=").append(Http.enc(albumId))
            val url = "https://c.musicapp.migu.cn/MIGUM2.0/v2.1/content/listen-url?$qs"
            val raw = runCatching { Http.request("GET", url, headers, null, 3800, true, MIGU_APP_UA).body }.getOrNull() ?: continue
            val obj = Sources.parseJsonObject(raw) ?: continue
            val code = obj.optString("code")
            if (code.isNotEmpty() && code != "000000") continue
            val audioUrl = normalizeUrl(obj.optJSONObject("data")?.optString("url"))
            if (audioUrl.isEmpty()) continue
            val low = audioUrl.lowercase()
            if (low.contains(".mg3d") || low.contains("z3d")) continue // 跳过需专用解密的 Z3D
            return audioUrl
        }
        return null
    }

    // ------------------------------------------------------------ B 站纯音频流 (bili)
    fun searchBilibili(query: String, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>()
        val pageSize = limit.coerceIn(1, 15)
        val url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=${Http.enc(query)}&page=1&page_size=$pageSize"
        val headers = biliHeaders()
        val raw = runCatching { Http.request("GET", url, headers, null, 3200, true, BILI_UA).body }.getOrNull() ?: return out
        val arr = Sources.parseJsonObject(raw)
            ?.optJSONObject("data")
            ?.optJSONArray("result") ?: return out
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val bvid = it.optString("bvid").trim()
            val title = stripHtmlEm(it.optString("title"))
            if (bvid.isEmpty() || title.isEmpty()) continue
            val author = stripHtmlEm(it.optString("author"))
            val cover = normalizeUrl(it.optString("pic"))
            val dur = Sources.parseDuration(it.optString("duration"))
            out.add(Song("bili", bvid, title, author, bvid, cover, dur))
        }
        return out
    }

    fun bilibiliResolve(song: Song): String? {
        val parts = song.id.split('|')
        val bvid = parts.getOrNull(0).orEmpty().trim()
        if (bvid.isEmpty()) return null
        val headers = biliHeaders()
        var cid = parts.getOrNull(1).orEmpty().trim()
        if (cid.isEmpty()) {
            val viewRaw = runCatching {
                Http.request("GET", "https://api.bilibili.com/x/web-interface/view?bvid=${Http.enc(bvid)}", headers, null, 3500, true, BILI_UA).body
            }.getOrNull() ?: return null
            val pages = Sources.parseJsonObject(viewRaw)?.optJSONObject("data")?.optJSONArray("pages")
            cid = pages?.optJSONObject(0)?.optString("cid").orEmpty().trim()
            if (cid.isEmpty()) return null
        }
        val playUrl = "https://api.bilibili.com/x/player/playurl?fnval=80&qn=127&bvid=${Http.enc(bvid)}&cid=${Http.enc(cid)}"
        var resp = runCatching { Http.request("GET", playUrl, headers, null, 3800, true, BILI_UA) }.getOrNull()
        if (resp == null || resp.code == 412) {
            val freshHeaders = biliHeaders(forceRefresh = true)
            resp = runCatching { Http.request("GET", playUrl, freshHeaders, null, 3800, true, BILI_UA) }.getOrNull()
        }
        val data = resp?.body?.let { Sources.parseJsonObject(it) }?.takeIf { it.optInt("code", -1) == 0 }?.optJSONObject("data")
        val dash = data?.optJSONObject("dash")
        // 仅拉取纯音频流（DASH audio），绝不拉取视频流；按音质 ID / 带宽选最高音质
        val audioArr = dash?.optJSONArray("audio")
        var bestUrl = ""
        var bestId = -1
        var bestBw = -1L
        if (audioArr != null) {
            for (i in 0 until audioArr.length()) {
                val a = audioArr.optJSONObject(i) ?: continue
                val u = normalizeUrl(a.optString("baseUrl").ifBlank { a.optString("base_url") })
                if (u.isEmpty()) continue
                val id = a.optInt("id", 0)
                val bw = a.optLong("bandwidth", 0L)
                if (id > bestId || (id == bestId && bw > bestBw)) {
                    bestId = id
                    bestBw = bw
                    bestUrl = u
                }
            }
        }
        if (bestUrl.isNotEmpty()) return bestUrl
        // 兜底：无 DASH 时改走 html5 低清 mp4 通道，避免 412
        val html5Raw = runCatching {
            Http.request(
                "GET",
                "https://api.bilibili.com/x/player/playurl?fnval=1&qn=16&platform=html5&bvid=${Http.enc(bvid)}&cid=${Http.enc(cid)}",
                headers, null, 3800, true, BILI_UA
            ).body
        }.getOrNull() ?: return null
        val durl = Sources.parseJsonObject(html5Raw)?.takeIf { it.optInt("code", -1) == 0 }?.optJSONObject("data")?.optJSONArray("durl")
        return normalizeUrl(durl?.optJSONObject(0)?.optString("url")).takeIf { it.isNotEmpty() }
    }

    // ------------------------------------------------------------ 5sing 原创音乐 (5sing)
    fun searchFivesing(query: String, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>()
        val url = "http://search.5sing.kugou.com/home/json?keyword=${Http.enc(query)}&sort=1&page=1&filter=0&type=0"
        val headers = mapOf("User-Agent" to FIVESING_UA)
        val raw = runCatching { Http.request("GET", url, headers, null, 3200, true, FIVESING_UA).body }.getOrNull() ?: return out
        val arr = Sources.parseJsonObject(raw)?.optJSONArray("list") ?: return out
        for (i in 0 until minOf(arr.length(), limit)) {
            val it = arr.optJSONObject(i) ?: continue
            val songId = it.optLong("songId", 0L)
            val typeEname = it.optString("typeEname").trim()
            val title = stripHtmlEm(it.optString("songName"))
            if (songId <= 0L || typeEname.isEmpty() || title.isEmpty()) continue
            val artist = stripHtmlEm(it.optString("singer"))
            val size = it.optLong("songSize", 0L)
            val estDur = if (size > 0L) ((size * 8L) / 320_000L).toInt() else 0
            out.add(Song("5sing", "$songId|$typeEname", title, artist, "", "", estDur))
        }
        return out
    }

    fun fivesingResolve(song: Song): String? {
        val parts = song.id.split('|')
        val songId = parts.getOrNull(0).orEmpty().trim()
        val songType = parts.getOrNull(1).orEmpty().trim()
        if (songId.isEmpty() || songType.isEmpty()) return null
        val url = "http://mobileapi.5sing.kugou.com/song/getSongUrl?songid=${Http.enc(songId)}&songtype=${Http.enc(songType)}"
        val headers = mapOf("User-Agent" to FIVESING_UA)
        val raw = runCatching { Http.request("GET", url, headers, null, 3500, true, FIVESING_UA).body }.getOrNull() ?: return null
        val obj = Sources.parseJsonObject(raw) ?: return null
        if (obj.optInt("code", -1) != 1000) return null
        val d = obj.optJSONObject("data") ?: return null
        val candidates = arrayOf(
            d.optString("squrl"), d.optString("squrl_backup"),
            d.optString("hqurl"), d.optString("hqurl_backup"),
            d.optString("lqurl"), d.optString("lqurl_backup")
        )
        for (c in candidates) {
            val u = normalizeUrl(c)
            if (u.isNotEmpty()) return u
        }
        return null
    }
}
