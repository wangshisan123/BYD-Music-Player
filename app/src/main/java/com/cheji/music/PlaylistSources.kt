package com.cheji.music

import org.json.JSONArray
import org.json.JSONObject

/**
 * 发现页多来源歌单聚合（全部免登录、零第三方依赖）：
 * - tx   QQ 音乐精选歌单（原有）
 * - wy   网易云热门歌单（补齐详情走 Catalog）
 * - soda 汽水音乐官方榜单（免登录直连，点击曲目时由现有 10 音源聚合引擎播完整版）
 * - kg   酷狗推荐歌单
 * - kw   酷我推荐歌单
 */
object PlaylistSources {
    val sources: List<Pair<String, String>> = listOf(
        "tx" to "QQ",
        "wy" to "网易",
        "soda" to "汽水",
        "kg" to "酷狗",
        "kw" to "酷我"
    )

    val wyCats: List<String> = listOf("全部", "华语", "流行", "摇滚", "民谣", "电子", "轻音乐", "驾驶")

    private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/130.0.0.0 Safari/537.36"
    private const val MOB_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148"

    private data class SodaChart(val id: String, val title: String, val cover: String, val desc: String)

    private val sodaCharts = listOf(
        SodaChart(
            "7036274230471712007",
            "汽水热歌榜",
            "https://p3-luna.douyinpic.com/img/tos-cn-i-b829550vbb/d0d8d48461a62748e84689cdf049b19a.png~tplv-b829550vbb-resize:480:480.png",
            "每周热度最高 50 首"
        ),
        SodaChart(
            "7060812597884869927",
            "汽水新歌榜",
            "https://p3-luna.douyinpic.com/img/tos-cn-i-b829550vbb/33747550ed5499b58feda42a21748637.png~tplv-b829550vbb-resize:480:480.png",
            "近期热门新歌"
        ),
        SodaChart(
            "7061475546400005410",
            "汽水欧美榜",
            "https://p3-luna.douyinpic.com/img/tos-cn-i-b829550vbb/f12f7eb5b54d0899c7c724df009668a8.png~tplv-b829550vbb-resize:480:480.png",
            "热门欧美单曲"
        ),
        SodaChart(
            "7415959718721494311",
            "音乐人歌曲榜",
            "",
            "汽水原创音乐人热度榜"
        )
    )

    private fun https(raw: String?): String {
        val u = raw?.trim().orEmpty()
        return when {
            u.startsWith("//") -> "https:$u"
            u.startsWith("http://") -> "https://" + u.removePrefix("http://")
            else -> u
        }
    }

    fun list(source: String, qqCatId: Int, wyCat: String, offset: Int, size: Int): PlaylistResult {
        return when (source) {
            "tx" -> Sources.getQqPlaylists(qqCatId, offset, size)
            "wy" -> neteaseList(wyCat, offset, size)
            "soda" -> sodaList(offset)
            "kg" -> kugouList(offset, size)
            "kw" -> kuwoList(offset, size)
            else -> Sources.getQqPlaylists(qqCatId, offset, size)
        }
    }

    fun detail(source: String, id: String, cap: Int, progress: ((List<Song>, Int) -> Unit)? = null): List<Song> {
        return when (source) {
            "soda" -> sodaDetail(id)
            "kg" -> kugouDetail(id, cap, progress)
            "kw" -> kuwoDetail(id, cap, progress)
            else -> emptyList()
        }
    }

    // ------------------------------------------------------------ 网易云热门歌单
    private fun neteaseList(cat: String, offset: Int, size: Int): PlaylistResult {
        val out = ArrayList<PlaylistInfo>()
        val url = "https://music.163.com/api/playlist/list?cat=${Http.enc(cat.ifBlank { "全部" })}&order=hot&offset=$offset&limit=$size"
        val raw = Http.getText(url, "https://music.163.com/", 6000)
            ?: return PlaylistResult(out, 0, false, 0, true)
        val obj = Sources.parseJsonObject(raw) ?: return PlaylistResult(out, 0, false, 0, true)
        if (obj.optInt("code", -1) != 200) return PlaylistResult(out, 0, false, 0, true)
        val arr = obj.optJSONArray("playlists") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val id = it.optString("id").trim()
            val title = Sources.cleanText(it.optString("name"))
            if (id.isEmpty() || title.isEmpty()) continue
            out.add(PlaylistInfo().apply {
                this.id = id
                this.title = title
                this.cover = https(it.optString("coverImgUrl"))
                this.creator = Sources.cleanText(it.optJSONObject("creator")?.optString("nickname"))
                this.listenNum = it.optLong("playCount", 0L)
            })
        }
        val total = obj.optInt("total", offset + arr.length())
        val more = obj.optBoolean("more", offset + arr.length() < total)
        return PlaylistResult(out, total, more && arr.length() > 0, arr.length(), false)
    }

    // ------------------------------------------------------------ 汽水官方榜单（免登录）
    private fun sodaList(offset: Int): PlaylistResult {
        if (offset > 0) return PlaylistResult(ArrayList(), sodaCharts.size, false, 0, false)
        val out = ArrayList<PlaylistInfo>()
        for (c in sodaCharts) {
            out.add(PlaylistInfo().apply {
                id = c.id
                title = c.title
                cover = c.cover
                creator = c.desc
            })
        }
        return PlaylistResult(out, out.size, false, out.size, false)
    }

    private fun sodaDetail(chartId: String): List<Song> {
        val url = "https://api.qishui.com/luna/pc/charts/${Http.enc(chartId)}?aid=386088&device_platform=web&channel=pc_web"
        val raw = runCatching {
            Http.request("GET", url, mapOf("User-Agent" to WEB_UA, "Accept" to "application/json"), null, 7000, true, WEB_UA).body
        }.getOrNull() ?: return emptyList()
        val ranks = Sources.parseJsonObject(raw)
            ?.optJSONObject("chart")
            ?.optJSONArray("track_ranks") ?: return emptyList()
        val out = ArrayList<Song>()
        for (i in 0 until ranks.length()) {
            val t = ranks.optJSONObject(i)?.optJSONObject("track") ?: continue
            val id = t.optString("id").trim()
            val title = Sources.cleanText(t.optString("name"))
            if (id.isEmpty() || title.isEmpty()) continue
            val ar = t.optJSONArray("artists")
            val artist = if (ar != null) {
                (0 until ar.length()).mapNotNull { j -> ar.optJSONObject(j)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
                    .joinToString(" / ")
            } else ""
            val albumObj = t.optJSONObject("album")
            val album = Sources.cleanText(albumObj?.optString("name"))
            val coverObj = albumObj?.optJSONObject("url_cover")
            var cover = ""
            val urls = coverObj?.optJSONArray("urls")
            if (urls != null && urls.length() > 0) {
                val base = urls.optString(0).trim()
                val uri = coverObj.optString("uri").trim()
                val tpl = coverObj.optString("template_prefix").trim()
                if (base.isNotEmpty() && uri.isNotEmpty()) {
                    cover = https(base + uri + if (tpl.isNotEmpty()) "~${tpl}:300:300.jpeg" else "")
                }
            }
            val dur = t.optInt("duration", 0) / 1000
            out.add(Song("soda", id, title, artist, album, cover, dur))
        }
        return out
    }

    // ------------------------------------------------------------ 酷狗推荐歌单
    private fun kugouList(offset: Int, size: Int): PlaylistResult {
        val out = ArrayList<PlaylistInfo>()
        val page = (offset / maxOf(1, size)) + 1
        val url = "http://m.kugou.com/plist/index&json=true&page=$page"
        val raw = runCatching {
            Http.request("GET", url, mapOf("User-Agent" to MOB_UA, "Referer" to "http://m.kugou.com/"), null, 6000, true, MOB_UA).body
        }.getOrNull() ?: return PlaylistResult(out, 0, false, 0, true)
        val listObj = Sources.parseJsonObject(raw)?.optJSONObject("plist")?.optJSONObject("list")
            ?: return PlaylistResult(out, 0, false, 0, true)
        val arr = listObj.optJSONArray("info") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val id = it.optString("specialid").trim()
            val title = Sources.cleanText(it.optString("specialname"))
            if (id.isEmpty() || title.isEmpty()) continue
            out.add(PlaylistInfo().apply {
                this.id = id
                this.title = title
                this.cover = https(it.optString("imgurl").replace("{size}", "400"))
                this.creator = Sources.cleanText(it.optString("nickname").ifBlank { "${it.optInt("songcount", 0)} 首" })
                this.listenNum = it.optLong("playcount", 0L)
            })
        }
        val total = listObj.optInt("total", offset + arr.length())
        val consumed = arr.length()
        return PlaylistResult(out, total, consumed > 0 && offset + consumed < total, consumed, false)
    }

    private fun kugouDetail(specialId: String, cap: Int, progress: ((List<Song>, Int) -> Unit)?): List<Song> {
        val out = ArrayList<Song>()
        val known = HashSet<String>()
        var page = 1
        val pageSize = 100
        var total = 0
        while (out.size < cap) {
            val url = "http://mobilecdn.kugou.com/api/v3/special/song?specialid=${Http.enc(specialId)}&page=$page&pagesize=$pageSize"
            val raw = runCatching {
                Http.request("GET", url, mapOf("User-Agent" to MOB_UA, "Referer" to "http://m.kugou.com/"), null, 7000, true, MOB_UA).body
            }.getOrNull() ?: break
            val data = Sources.parseJsonObject(raw)?.optJSONObject("data") ?: break
            total = maxOf(total, data.optInt("total", 0))
            val arr = data.optJSONArray("info") ?: break
            if (arr.length() == 0) break
            var added = 0
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val hash = it.optString("hash").trim()
                val fn = Sources.cleanText(it.optString("filename"))
                if (hash.isEmpty() || fn.isEmpty()) continue
                val parts = fn.split(" - ", limit = 2)
                val artist = if (parts.size == 2) parts[0].trim() else ""
                val title = if (parts.size == 2) parts[1].trim() else fn
                val dur = it.optInt("duration", 0)
                val song = Song("kg", hash, title, artist, "", "", dur)
                if (known.add(song.key())) {
                    out.add(song)
                    added++
                }
                if (out.size >= cap) break
            }
            if (total > out.size) progress?.invoke(out.toList(), total)
            if (arr.length() < pageSize || added == 0 || (total > 0 && out.size >= total)) break
            page++
        }
        return out
    }

    // ------------------------------------------------------------ 酷我推荐歌单
    private fun kuwoList(offset: Int, size: Int): PlaylistResult {
        val out = ArrayList<PlaylistInfo>()
        val pn = (offset / maxOf(1, size)) + 1
        val url = "http://wapi.kuwo.cn/api/pc/classify/playlist/getRcmPlayList?loginUid=0&loginSid=0&appUid=38668888&pn=$pn&rn=$size"
        val raw = runCatching {
            Http.request("GET", url, mapOf("User-Agent" to WEB_UA, "Referer" to "http://www.kuwo.cn/"), null, 6000, true, WEB_UA).body
        }.getOrNull() ?: return PlaylistResult(out, 0, false, 0, true)
        val data = Sources.parseJsonObject(raw)?.optJSONObject("data")
            ?: return PlaylistResult(out, 0, false, 0, true)
        val arr = data.optJSONArray("data") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val id = it.optString("id").trim()
            val title = Sources.cleanText(it.optString("name"))
            if (id.isEmpty() || title.isEmpty()) continue
            out.add(PlaylistInfo().apply {
                this.id = id
                this.title = title
                this.cover = https(it.optString("img"))
                this.creator = Sources.cleanText(it.optString("uname").ifBlank { "${it.optInt("total", 0)} 首" })
                this.listenNum = it.optLong("listencnt", 0L)
            })
        }
        val total = data.optInt("total", offset + arr.length())
        val consumed = arr.length()
        return PlaylistResult(out, total, consumed > 0 && offset + consumed < total, consumed, false)
    }

    private fun kuwoDetail(pid: String, cap: Int, progress: ((List<Song>, Int) -> Unit)?): List<Song> {
        val out = ArrayList<Song>()
        val known = HashSet<String>()
        var pn = 0
        val rn = 100
        var total = 0
        while (out.size < cap) {
            val url = "http://nplserver.kuwo.cn/pl.svc?op=getlistinfo&pid=${Http.enc(pid)}&pn=$pn&rn=$rn" +
                "&encode=utf8&keyset=pl2012&identity=kuwo&pcmp4=1&vipver=MUSIC_9.1.1.2_BCS2"
            val raw = runCatching {
                Http.request("GET", url, mapOf("User-Agent" to WEB_UA, "Referer" to "http://www.kuwo.cn/"), null, 7000, true, WEB_UA).body
            }.getOrNull() ?: break
            val obj = Sources.parseJsonObject(raw) ?: break
            total = maxOf(total, obj.optInt("total", 0))
            val arr = obj.optJSONArray("musiclist") ?: break
            if (arr.length() == 0) break
            var added = 0
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val id = it.optString("id").trim()
                val title = Sources.cleanText(it.optString("name"))
                if (id.isEmpty() || title.isEmpty()) continue
                val artist = Sources.cleanText(it.optString("artist"))
                val album = Sources.cleanText(it.optString("album"))
                val dur = it.optString("duration").toIntOrNull() ?: it.optInt("duration", 0)
                val song = Song("kw", id, title, artist, album, "", dur)
                if (known.add(song.key())) {
                    out.add(song)
                    added++
                }
                if (out.size >= cap) break
            }
            if (total > out.size) progress?.invoke(out.toList(), total)
            if (arr.length() < rn || added == 0 || (total > 0 && out.size >= total)) break
            pn++
        }
        return out
    }
}
