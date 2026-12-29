package com.cheji.music

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.util.Random

/**
 * 接收比亚迪 DiLink 小迪语音指令（`com.byd.action.AUTOVOICE_*`）。
 *
 * 参考公开 BYD DiLink 语音广播协议独立实现（结合本应用在线曲库与本地缓存能力）：
 * - 完整保留小迪 NLU 槽位重解读链：
 *   1. `EXTRA_KEYWORDS_SEARCH` 优先，空则回退 `EXTRA_PROGRAM_TAGS`（处理「播放情歌」等分类词抢槽）
 *   2. 剥离口语前缀（「播放」「来一首」「我想听」等）与动词粘连首字（「放爱」→「爱」）
 *   3. 优先匹配本地曲库（我喜欢 / 最近播放 / 本地歌单 / 播放队列），未命中自动回退在线聚合搜索
 *   4. 仅给歌手（「播放周杰伦的歌」）→ 本地歌手池随机播，无本地则在线搜索该歌手播放
 *   5. 收藏 / 最近 / 下载(缓存) / 推荐 / 跳转指令全部原生映射
 * - Android 8+/10+ 冷启动后台拉起服务走 `startForegroundService` 通道，保证语音指令不因后台限制丢失。
 * - 方向盘 / 系统 `MEDIA_BUTTON` 仍由 `MediaButtonReceiver` 统一处理，避免同一按键双次触发。
 */
class VoiceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        val appCtx = context.applicationContext
        // 收到语音广播时顺带重新注册，避免车机小迪进程重启后丢失注册信息
        VoiceRegistrar.register(appCtx)
        val extras = intent.extras

        val pending = goAsync()
        Sources.POOL.execute {
            try {
                handleAction(appCtx, action, extras?.getString(EXTRA_BYD_KEYWORDS), extras?.getString(EXTRA_BYD_ARTIST), extras?.getString(EXTRA_BYD_TAGS))
            } catch (t: Throwable) {
                Log.w(TAG, "处理小迪语音指令异常: ${t.message}")
            } finally {
                pending.finish()
            }
        }
    }

    private fun handleAction(ctx: Context, action: String, keyword: String?, artist: String?, tags: String?) {
        val lib = Library(ctx)
        when (action) {
            ACTION_BYD_SEARCH, ACTION_BYD_SEARCH_PLUS -> resolveAndPlay(ctx, lib, keyword, artist, tags)
            ACTION_BYD_PLAY_RANDOM -> {
                val pool = allLocalSongs(lib)
                if (pool.isNotEmpty()) {
                    val start = if (pool.size == 1) 0 else Random().nextInt(pool.size)
                    showToast(ctx, "随机播放 ${pool.size} 首")
                    playQueue(ctx, pool, start, enableShuffle = true)
                } else {
                    openMainActivity(ctx)
                }
            }
            ACTION_BYD_PLAY_FAVORITE -> {
                if (lib.likes.songs.isNotEmpty()) {
                    showToast(ctx, "播放我喜欢 (${lib.likes.songs.size} 首)")
                    playQueue(ctx, lib.likes.songs.toList(), 0, enableShuffle = false)
                } else {
                    showToast(ctx, "我喜欢暂无歌曲")
                    openMainActivity(ctx)
                }
            }
            ACTION_BYD_PLAY_LATELY -> {
                if (lib.recent.songs.isNotEmpty()) {
                    showToast(ctx, "播放最近播放 (${lib.recent.songs.size} 首)")
                    playQueue(ctx, lib.recent.songs.toList(), 0, enableShuffle = false)
                } else {
                    showToast(ctx, "最近播放为空")
                    openMainActivity(ctx)
                }
            }
            ACTION_BYD_PLAY_DOWNLOAD -> {
                val cached = allLocalSongs(lib).filter { AudioCache.has(ctx, it) }
                if (cached.isNotEmpty()) {
                    showToast(ctx, "播放已缓存歌曲 (${cached.size} 首)")
                    playQueue(ctx, cached, 0, enableShuffle = false)
                } else {
                    showToast(ctx, "暂无已缓存歌曲，播放最近曲库")
                    val fallback = allLocalSongs(lib)
                    if (fallback.isNotEmpty()) playQueue(ctx, fallback, 0, enableShuffle = false) else openMainActivity(ctx)
                }
            }
            ACTION_BYD_RECOMMEND -> {
                val pool = lib.likes.songs.ifEmpty { lib.queue.ifEmpty { lib.recent.songs } }
                if (pool.isNotEmpty()) {
                    val start = if (pool.size == 1) 0 else Random().nextInt(pool.size)
                    showToast(ctx, "推荐播放 (${pool.size} 首)")
                    playQueue(ctx, pool.toList(), start, enableShuffle = false)
                } else {
                    openMainActivity(ctx)
                }
            }
            ACTION_BYD_JUMP_TO -> openMainActivity(ctx)
        }
    }

    private fun resolveAndPlay(ctx: Context, lib: Library, rawKeyword: String?, rawArtist: String?, rawTags: String?) {
        val parsed = interpretSlots(rawKeyword, rawArtist, rawTags)
        val art = parsed.artist
        val word = parsed.keyword
        if (word == null && art == null) {
            openMainActivity(ctx)
            return
        }

        val localPool = allLocalSongs(lib)
        if (word != null) {
            // 1. 先查本地曲库（精确 -> 模糊 -> 剥离粘连首字）
            if (tryPlayLocalTitle(ctx, localPool, art, word)) return
            if (parsed.degluedKeyword != null && tryPlayLocalTitle(ctx, localPool, art, parsed.degluedKeyword)) return

            // 2. 本地未命中：回退在线聚合搜索（本应用核心优势：在线 + 边播边存）
            val q = listOfNotNull(word, art).joinToString(" ")
            val onlineHits = runCatching {
                Sources.searchAll(q, art ?: "").filter { Sources.searchRelevant(it, word) }
            }.getOrDefault(emptyList())
            val preferred = if (art != null) {
                onlineHits.filter { Sources.artistMatches(it.artist, art) }.ifEmpty { onlineHits }
            } else onlineHits
            if (preferred.isNotEmpty()) {
                val target = preferred.first()
                showToast(ctx, "在线播放: ${target.title} - ${target.artist}")
                playQueue(ctx, preferred.take(30), 0, enableShuffle = false)
                return
            }

            // 3. 歌名仍未命中但有歌手：退化为该歌手本地随机播放
            if (art != null) {
                val byArtist = localPool.filter { Sources.artistMatches(it.artist, art) }
                if (byArtist.isNotEmpty()) {
                    showToast(ctx, "未找到《$word》，按歌手播放 ${byArtist.size} 首")
                    playQueue(ctx, byArtist, Random().nextInt(byArtist.size), enableShuffle = false)
                    return
                }
            }
            showToast(ctx, "未找到: $word")
            Log.w(TAG, "语音点播未找到: keyword=$word artist=$art")
            return
        }

        // 仅歌手（「播放周杰伦的歌」）
        if (art != null) {
            val byArtist = localPool.filter { Sources.artistMatches(it.artist, art) }
            if (byArtist.isNotEmpty()) {
                showToast(ctx, "按歌手播放 ${byArtist.size} 首: $art")
                playQueue(ctx, byArtist, Random().nextInt(byArtist.size), enableShuffle = false)
                return
            }
            val onlineByArtist = runCatching {
                Sources.searchAll(art, art).filter { Sources.artistMatches(it.artist, art) }
            }.getOrDefault(emptyList())
            if (onlineByArtist.isNotEmpty()) {
                showToast(ctx, "在线播放 $art (${onlineByArtist.size} 首)")
                playQueue(ctx, onlineByArtist.take(30), 0, enableShuffle = false)
                return
            }
            showToast(ctx, "未找到歌手: $art")
        }
    }

    private fun tryPlayLocalTitle(ctx: Context, localPool: List<Song>, art: String?, word: String): Boolean {
        if (localPool.isEmpty()) return false
        val wNorm = Sources.normTitle(word)
        if (wNorm.isEmpty()) return false
        val candidates = if (art != null) {
            localPool.filter { Sources.artistMatches(it.artist, art) }
        } else localPool
        if (candidates.isEmpty()) return false

        val ranked = candidates.mapNotNull { s ->
            val tNorm = Sources.normTitle(s.title)
            val tier = when {
                tNorm == wNorm -> 0
                tNorm.startsWith(wNorm) -> 1
                tNorm.contains(wNorm) -> 2
                else -> -1
            }
            if (tier >= 0) tier to s else null
        }.sortedBy { it.first }
        if (ranked.isEmpty()) return false
        val target = ranked.first().second
        val pos = localPool.indexOfFirst { it.key() == target.key() }.coerceAtLeast(0)
        showToast(ctx, "命中本地: ${target.title} - ${target.artist}")
        playQueue(ctx, localPool, pos, enableShuffle = false)
        return true
    }

    private fun allLocalSongs(lib: Library): List<Song> {
        val merged = ArrayList<Song>()
        merged.addAll(lib.likes.songs)
        merged.addAll(lib.recent.songs)
        for (m in lib.lists) merged.addAll(m.songs)
        merged.addAll(lib.queue)
        return merged.distinctBy { it.key() }
    }

    private fun playQueue(ctx: Context, songs: List<Song>, position: Int, enableShuffle: Boolean) {
        if (songs.isEmpty()) return
        val lib = Library(ctx)
        val clean = songs.distinctBy { it.key() }
        val targetKey = songs.getOrNull(position)?.key()
        val startIdx = if (targetKey != null) clean.indexOfFirst { it.key() == targetKey }.coerceAtLeast(0) else 0
        lib.queue.clear()
        lib.queue.addAll(clean)
        lib.index = startIdx
        if (enableShuffle) lib.mode = 2
        lib.saveQueue()
        lib.settings()

        val si = Intent(ctx, PlayerService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(si) else ctx.startService(si)
        } catch (e: Exception) {
            Log.w(TAG, "拉起播放服务失败: ${e.message}")
            return
        }
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val svc = (binder as PlayerService.LocalBinder).get()
                runCatching { svc.playQueueIndex(startIdx) }
                runCatching { ctx.unbindService(this) }
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        runCatching { ctx.bindService(si, conn, Context.BIND_AUTO_CREATE) }
    }

    private fun openMainActivity(ctx: Context) {
        runCatching {
            val launch = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            ctx.startActivity(launch)
        }.onFailure {
            Log.w(TAG, "启动主界面失败: ${it.message}")
        }
    }

    private fun showToast(ctx: Context, msg: String) {
        val enabled = ctx.getSharedPreferences("appearance", Context.MODE_PRIVATE).getBoolean(PREF_VOICE_TOAST, false)
        if (!enabled) return
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() }
        }
    }

    companion object {
        private const val TAG = "CheJiVoice"
        const val PREF_VOICE_TOAST = "voice_toast"

        const val ACTION_BYD_SEARCH = "com.byd.action.AUTOVOICE_SEARCH"
        const val ACTION_BYD_SEARCH_PLUS = "com.byd.action.AUTOVOICE_SEARCH_PLUS"
        const val ACTION_BYD_PLAY_RANDOM = "com.byd.action.AUTOVOICE_PLAY_RANDOM"
        const val ACTION_BYD_PLAY_FAVORITE = "com.byd.action.AUTOVOICE_PLAY_FAVORITE"
        const val ACTION_BYD_PLAY_LATELY = "com.byd.action.AUTOVOICE_PLAY_LATELY"
        const val ACTION_BYD_PLAY_DOWNLOAD = "com.byd.action.AUTOVOICE_PLAY_DOWNLOAD"
        const val ACTION_BYD_RECOMMEND = "com.byd.action.AUTOVOICE_RECOMMEND"
        const val ACTION_BYD_JUMP_TO = "com.byd.action.AUTOVOICE_JUMP_TO"

        const val EXTRA_BYD_KEYWORDS = "EXTRA_KEYWORDS_SEARCH"
        const val EXTRA_BYD_ARTIST = "EXTRA_ARTIST_SEARCH"
        const val EXTRA_BYD_TAGS = "EXTRA_PROGRAM_TAGS"

        data class ParsedVoice(val keyword: String?, val degluedKeyword: String?, val artist: String?)

        private val CN_PREFIXES = listOf("播放一下", "给我播放", "我想听", "来一首", "放一首", "播放", "来首", "放首", "想听", "听听", "来听")
        private val EN_PREFIXES = listOf("play ", "play:", "song ", "search ")

        /** 供 MediaSession.onPlayFromSearch 与 MEDIA_PLAY_FROM_SEARCH Intent 复用。 */
        fun handleSearchQuery(ctx: Context, query: String?, extras: android.os.Bundle?) {
            val appCtx = ctx.applicationContext
            val q = query?.trim()?.takeIf { it.isNotEmpty() }
                ?: extras?.getString(EXTRA_BYD_KEYWORDS)?.trim()?.takeIf { it.isNotEmpty() }
                ?: extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
            val art = extras?.getString(android.provider.MediaStore.EXTRA_MEDIA_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
                ?: extras?.getString(EXTRA_BYD_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }
            val tags = extras?.getString(EXTRA_BYD_TAGS)?.trim()?.takeIf { it.isNotEmpty() }
            Sources.POOL.execute {
                runCatching {
                    val receiver = VoiceReceiver()
                    val lib = Library(appCtx)
                    receiver.resolveAndPlay(appCtx, lib, q, art, tags)
                }.onFailure {
                    Log.w(TAG, "处理语音搜索播放异常: ${it.message}")
                }
            }
        }

        /** 纯函数：小迪 NLU 槽位重解读（便于单元测试与真机回归断言）。 */
        fun interpretSlots(rawKeyword: String?, rawArtist: String?, rawTags: String?): ParsedVoice {
            val art = rawArtist?.trim()?.takeIf { it.isNotEmpty() }
            val primaryRaw = rawKeyword?.trim()?.takeIf { it.isNotEmpty() }
                ?: rawTags?.trim()?.takeIf { it.isNotEmpty() }
            val word = primaryRaw?.let { stripPlayPrefix(it) }?.takeIf { it.isNotEmpty() }
            val deglued = if (word != null && word.length > 1 && isStickyLead(word[0])) {
                word.substring(1).trim().takeIf { it.isNotEmpty() }
            } else null
            return ParsedVoice(word, deglued, art)
        }

        fun stripPlayPrefix(raw: String): String {
            val s = raw.trim()
            for (p in CN_PREFIXES) {
                if (s.startsWith(p)) return s.substring(p.length).trim()
            }
            val low = s.lowercase()
            for (p in EN_PREFIXES) {
                if (low.startsWith(p)) return s.substring(p.length).trim()
            }
            return s
        }

        private fun isStickyLead(c: Char): Boolean = c == '放' || c == '播' || c == '听' || c == '来'
    }
}
