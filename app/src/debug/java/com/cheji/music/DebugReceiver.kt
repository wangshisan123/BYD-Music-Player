package com.cheji.music

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * adb 调试入口：adb shell am broadcast -n com.cheji.music.dev/com.cheji.music.DebugReceiver -a com.cheji.music.DEBUG --es cmd auto --es q 晴天 ...
 * 结果输出到 logcat 标签 CheJiDebug，便于无界面自动化验证原生业务层。
 */
class DebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")
        val a1 = intent.getStringExtra("q")       // 也用作 title
        val a2 = intent.getStringExtra("artist")
        val a3 = intent.getStringExtra("album")
        val a4 = intent.getStringExtra("duration")
        val a5 = intent.getStringExtra("mid")
        val a6 = intent.getStringExtra("id")
        val a7 = intent.getStringExtra("src")
        val pr = goAsync()
        Thread {
            try {
                logChunks(execute(context.applicationContext, cmd, a1, a2, a3, a4, a5, a6, a7))
            } catch (t: Throwable) {
                Log.e(TAG, "ERR $t")
            } finally {
                pr.finish()
            }
        }.start()
    }

    companion object {
        private const val TAG = "CheJiDebug"

        private fun logChunks(s: String) {
            val n = 3500
            var i = 0
            while (i < s.length) {
                Log.i(TAG, s.substring(i, Math.min(s.length, i + n)))
                i += n
            }
            Log.i(TAG, "===END===")
        }

        private fun execute(ctx: Context, cmd: String?, q: String?, artist: String?, album: String?, duration: String?, mid: String?, id: String?, src: String?): String {
            if ("fast" == cmd) {
                val t0 = System.currentTimeMillis()
                val dur = duration?.toIntOrNull() ?: 0
                val s = Song(src ?: "tx", id ?: mid ?: "", q ?: "", artist ?: "", album ?: "", "", dur)
                val cached = AudioCache.find(ctx, s, touch = false)
                if (cached != null) {
                    return "fast title=$q cached=true file=${cached.name} bytes=${cached.length()} ms=${System.currentTimeMillis() - t0}"
                }
                val r = Sources.fastResolve(s)
                return "fast src=${s.source} id=${s.id} title=$q artist=$artist ok=${r.ok} resolver=${r.resolver}" +
                    " ms=${System.currentTimeMillis() - t0} url=${r.url} err=${r.error}"
            }
            if ("extra" == cmd) {
                val term = q ?: "晴天 周杰伦"
                val sb = StringBuilder("extra-sources probe q=$term\n")
                fun probe(label: String, searchFn: () -> List<Song>) {
                    val t0 = System.currentTimeMillis()
                    val list = runCatching(searchFn).getOrDefault(emptyList())
                    val first = list.firstOrNull()
                    val url = if (first != null) runCatching { Sources.resolveNative(first) }.getOrNull() else null
                    sb.append("[$label] count=${list.size} ms=${System.currentTimeMillis() - t0}")
                    if (first != null) sb.append(" first=${first.title}/${first.artist}(${first.duration}s) ok=${url?.ok} url=${url?.url?.take(70)} err=${url?.error}")
                    sb.append("\n")
                }
                probe("migu") { ExtraSources.searchMigu(term, 5) }
                probe("bilibili") { ExtraSources.searchBilibili(term, 5) }
                probe("fivesing") { ExtraSources.searchFivesing(term, 5) }
                return sb.toString()
            }
            if ("cache" == cmd) {
                val st = AudioCache.stats(ctx)
                return "cache count=${st.count} bytes=${st.bytes} limitMb=${st.limitMb}"
            }
            if ("search" == cmd) {
                val t0 = System.currentTimeMillis()
                val items = Sources.searchAll(q ?: "", "")
                val sb = StringBuilder("search q=$q n=${items.size} ms=${System.currentTimeMillis() - t0}\n")
                var i = 0
                for (s in items) {
                    if (i++ >= 40) break
                    sb.append(" - ").append(s.source).append(" | ").append(s.title).append(" | ").append(s.artist)
                        .append(" | ").append(s.duration).append("s | ").append(s.album).append(" | id=").append(s.id).append("\n")
                }
                return sb.toString()
            }
            if ("auto" == cmd) {
                val t0 = System.currentTimeMillis()
                var dur = 0
                try {
                    dur = duration!!.toInt()
                } catch (ignore: Exception) {
                }
                val r = Sources.autoResolve(q ?: "", artist ?: "", album ?: "", "", dur, mid ?: "")
                return "auto title=$q artist=$artist ok=${r.ok} resolver=${r.resolver} tried=${r.tried}" +
                    " ms=${System.currentTimeMillis() - t0} url=${r.url} err=${r.error}" +
                    " alts=${r.alternatives.size}\n" + Sources.stateInfo()
            }
            if ("lyrics" == cmd) {
                val t0 = System.currentTimeMillis()
                val l = Sources.fetchLyrics(q ?: "", artist ?: "") ?: return "lyrics none ms=${System.currentTimeMillis() - t0}"
                val lrc = l.lrc ?: ""
                return "lyrics source=${l.source} synced=${l.synced} lines=${l.lines.size} ms=${System.currentTimeMillis() - t0}" +
                    "\n" + lrc.substring(0, Math.min(300, lrc.length))
            }
            if ("charts" == cmd) {
                val t0 = System.currentTimeMillis()
                val gs = Sources.getQqCharts()
                val sb = StringBuilder("charts groups=${gs.size} ms=${System.currentTimeMillis() - t0}\n")
                var n = 0
                for (g in gs) for (ci in g.items) {
                    if (n++ < 8) sb.append(" - ").append(g.name).append(" / ").append(ci.title).append(" id=").append(ci.id).append("\n")
                }
                return sb.toString()
            }
            if ("chart" == cmd) {
                val t0 = System.currentTimeMillis()
                val d = Sources.getQqChartDetail(id ?: "", 10)
                val sb = StringBuilder("chart id=$id title=${d.title} n=${d.songs.size} ms=${System.currentTimeMillis() - t0}\n")
                for (i in 0 until Math.min(5, d.songs.size)) {
                    val s = d.songs[i]
                    sb.append(" - ").append(s.title).append(" | ").append(s.artist).append(" | mid=").append(s.id).append("\n")
                }
                return sb.toString()
            }
            if ("playlists" == cmd) {
                val t0 = System.currentTimeMillis()
                val r = Sources.getQqPlaylists(id?.toIntOrNull() ?: 10000000, 0, 10)
                val items = r.items
                val sb = StringBuilder("playlists n=${items.size} total=${r.total} hasMore=${r.hasMore} ms=${System.currentTimeMillis() - t0}\n")
                for (i in 0 until Math.min(5, items.size)) {
                    val p = items[i]
                    sb.append(" - ").append(p.title).append(" id=").append(p.id).append(" cover=").append(p.cover.isNotEmpty()).append("\n")
                }
                return sb.toString()
            }
            if ("playlist" == cmd) {
                val t0 = System.currentTimeMillis()
                val p = Sources.getQqPlaylistDetail(id ?: "", 0, 5, false)
                val sb = StringBuilder("playlist id=$id title=${p.title} total=${p.total} n=${p.songs.size} ms=${System.currentTimeMillis() - t0}\n")
                for (i in 0 until Math.min(3, p.songs.size)) {
                    val s = p.songs[i]
                    sb.append(" - ").append(s.title).append(" | ").append(s.artist).append(" | mid=").append(s.id).append("\n")
                }
                return sb.toString()
            }
            if ("resolvers" == cmd) {
                val sb = StringBuilder("single-resolver probes:\n")
                var t0 = System.currentTimeMillis()
                t0 = System.currentTimeMillis()
                sb.append("kuwo antiserver 196955024 -> ").append(Sources.kuwoAnti("196955024")).append(" ms=").append(System.currentTimeMillis() - t0).append("\n")
                t0 = System.currentTimeMillis()
                sb.append("netease outer 2644128621 -> ").append(Sources.neteaseOuter("2644128621")).append(" ms=").append(System.currentTimeMillis() - t0).append("\n")
                t0 = System.currentTimeMillis()
                sb.append("kugou 615bec64e6b8ccc5b4ef0c04c3ee482c -> ").append(Sources.kugouResolve("615bec64e6b8ccc5b4ef0c04c3ee482c")).append(" ms=").append(System.currentTimeMillis() - t0).append("\n")
                return sb.toString()
            }
            return "unknown cmd=$cmd"
        }
    }
}
