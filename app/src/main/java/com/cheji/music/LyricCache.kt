package com.cheji.music

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * 歌词本地磁盘缓存：与 AudioCache 配套，断网/地库重播已缓存歌曲时仍可显示同步滚动歌词。
 * 单首仅 1~4 KB，默认上限 20 MB，按规范化 (歌名 + 歌手) 索引。
 */
object LyricCache {
    private const val DIR_NAME = "music-lyrics-v1"
    private const val MAX_BYTES = 20L * 1024L * 1024L

    private fun dir(context: Context): File = File(context.cacheDir, DIR_NAME).apply { mkdirs() }

    private fun keyHash(title: String?, artist: String?): String {
        val raw = Sources.normTitle(title) + "\u0001" + Sources.normTitle(artist)
        if (raw == "\u0001") return ""
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun get(context: Context, title: String?, artist: String?): Lyrics? {
        val h = keyHash(title, artist)
        if (h.isEmpty()) return null
        val f = File(dir(context), "$h.lrc")
        if (!f.isFile || f.length() == 0L) return null
        return runCatching {
            val content = f.readText(Charsets.UTF_8)
            val nl = content.indexOf('\n')
            if (nl <= 0) return null
            val header = content.substring(0, nl)
            val body = content.substring(nl + 1).trim()
            if (body.isEmpty()) return null
            val sep = header.indexOf('|')
            val synced = header.substring(0, if (sep >= 0) sep else header.length) == "1"
            val source = if (sep >= 0) header.substring(sep + 1) else "本地歌词缓存"
            f.setLastModified(System.currentTimeMillis())
            Lyrics().apply {
                this.synced = synced
                this.source = source
                this.lrc = body
                parse()
            }
        }.getOrNull()
    }

    fun put(context: Context, title: String?, artist: String?, lyrics: Lyrics?) {
        val body = lyrics?.lrc?.trim().orEmpty()
        if (body.isEmpty()) return
        val h = keyHash(title, artist)
        if (h.isEmpty()) return
        runCatching {
            val d = dir(context)
            val f = File(d, "$h.lrc")
            val header = "${if (lyrics?.synced == true) "1" else "0"}|${lyrics?.source.orEmpty()}"
            f.writeText("$header\n$body", Charsets.UTF_8)
            trim(d)
        }
    }

    fun count(context: Context): Int =
        dir(context).listFiles()?.count { it.isFile && it.extension == "lrc" } ?: 0

    fun clear(context: Context): Boolean =
        dir(context).listFiles()?.map { it.delete() }?.all { it } ?: true

    private fun trim(d: File) {
        val files = d.listFiles()?.filter { it.isFile && it.extension == "lrc" }
            ?.sortedBy { it.lastModified() }.orEmpty()
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_BYTES) break
            total -= f.length()
            f.delete()
        }
    }
}
