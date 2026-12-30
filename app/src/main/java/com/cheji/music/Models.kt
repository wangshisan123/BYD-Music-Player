package com.cheji.music

/** 歌曲（统一模型：wy/tx/kg/kw/5nd） */
class Song() {
    var source: String = ""       // wy/tx/kg/kw/5nd
    var id: String = ""
    var title: String = ""
    var artist: String = ""
    var album: String = ""
    var thumb: String = ""
    var duration: Int = 0         // 秒
    var mediaMid: String = ""
    var pin: Boolean = false      // 来自榜单/歌单的精确 QQ songmid
    var resolvedUrl: String = ""  // 仅当直接给出可播地址（如备选版本）

    constructor(
        source: String, id: String, title: String?, artist: String?, album: String?, thumb: String?, duration: Int
    ) : this() {
        this.source = source
        this.id = id
        this.title = title ?: ""
        this.artist = artist ?: ""
        this.album = album ?: ""
        this.thumb = thumb ?: ""
        this.duration = duration
    }

    fun key(): String = source + "\u0001" + id
}

/** 自动解析结果 */
class Resolved {
    var ok: Boolean = false
    var url: String = ""
    var resolver: String = ""     // QQ音乐 / 酷我 / 网易云 / 下歌吧 / 5nd
    var song: Song? = null
    var direct: Boolean = false   // 仅播放器直连可用（5nd）
    var error: String = ""
    val alternatives: MutableList<Song> = ArrayList()
    val candidates: MutableList<Song> = ArrayList()
    var tried: Int = 0
}

/** 歌词（LRC 解析 + 按播放位置定位当前行） */
class Lyrics {
    var synced: Boolean = false
    var lrc: String? = ""
    var source: String = ""
    val times: MutableList<LongArray> = ArrayList()   // ms
    val lines: MutableList<String> = ArrayList()

    fun parse() {
        times.clear()
        lines.clear()
        val lrc = lrc ?: return
        for (raw in lrc.split(Regex("\r?\n"))) {
            val s = raw.trim()
            if (s.isEmpty()) continue
            // 支持一行多个时间标签 [mm:ss.xx][mm:ss.xx]词
            var idx = 0
            val stamps = ArrayList<Long>()
            while (idx < s.length && s.startsWith("[", idx)) {
                val close = s.indexOf(']', idx)
                if (close < 0) break
                val tag = s.substring(idx + 1, close)
                val t = parseTag(tag)
                if (t >= 0) stamps.add(t)
                idx = close + 1
            }
            if (stamps.isEmpty()) continue
            val text = s.substring(idx).trim()
            for (t in stamps) {
                times.add(longArrayOf(t))
                lines.add(text)
            }
        }
        if (times.isEmpty()) {
            // 纯文本歌词（无时间戳）：逐行展示
            for (raw in lrc.split(Regex("\r?\n"))) {
                val s = raw.trim()
                if (s.isEmpty()) continue
                times.add(longArrayOf(-1))
                lines.add(s)
            }
            return
        }
        // 按时间排序（插入排序，保持稳定）
        for (i in 1 until times.size) {
            val tk = times[i]
            val ln = lines[i]
            var j = i - 1
            while (j >= 0 && times[j][0] > tk[0]) {
                times[j + 1] = times[j]
                lines[j + 1] = lines[j]
                j--
            }
            times[j + 1] = tk
            lines[j + 1] = ln
        }
    }

    fun lineAt(posMs: Long): Int {
        var idx = -1
        for (i in times.indices) {
            if (times[i][0] <= posMs + 150) idx = i else break
        }
        return idx
    }

    companion object {
        private fun parseTag(tag: String): Long {
            return try {
                if (tag.length < 5 || tag[2] != ':') return -1
                val mm = tag.substring(0, 2).toInt()
                val ss = tag.substring(3, 5).toInt()
                var ms = (mm * 60L + ss) * 1000L
                if (tag.length > 5) {
                    var frac = tag.substring(5).replace(":", ".").replace(".", "")
                    while (frac.length < 3) frac += "0"
                    ms += frac.substring(0, 3).toInt()
                }
                ms
            } catch (e: Exception) {
                -1
            }
        }
    }
}

class ChartGroup {
    var name: String = ""
    val items: MutableList<ChartInfo> = ArrayList()
}

class ChartInfo {
    var id: String = ""
    var title: String = ""
    var period: String = ""
    val highlights = mutableListOf<String>()
    var cover: String = ""
    var update: String = ""
}

class PlaylistInfo {
    var id: String = ""
    var title: String = ""
    var cover: String = ""
    var creator: String = ""
    var listenNum: Long = 0
}

class ChartDetail {
    var title: String = ""
    val songs: MutableList<Song> = ArrayList()
}

class PlaylistPage {
    var consumed=0
    var failed=true
    var title: String = ""
    var total: Int = 0
    var hasMore: Boolean = false
    val songs: MutableList<Song> = ArrayList()
}

/** 歌单分类列表分页结果 */
class PlaylistResult(val items: MutableList<PlaylistInfo>, val total: Int, val hasMore: Boolean, val consumed:Int, val failed:Boolean)
