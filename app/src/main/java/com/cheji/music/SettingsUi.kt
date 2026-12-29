package com.cheji.music

import android.content.ActivityNotFoundException
import android.content.Intent

/** 设置页与备份弹窗（从 MainActivity 拆离，降低单文件体积与耦合）。 */
private val THEME_NAMES = listOf("夜间", "日间", "跟随系统")
private val FONT_SIZE_NAMES = listOf("标准", "大号", "特大号")
private val LYRIC_LINE_NAMES = listOf("自动", "单行", "三行", "关闭")

internal fun MainActivity.formatCacheSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "${bytes / 1024L} KB"
    else -> "0 MB"
}

internal fun MainActivity.showOptionMenu(key: String, names: List<String>, current: Int, title: String) {
    menu(title, names.mapIndexed { i, label ->
        ((if (current == i) "✓   " else "     ") + label) to {
            prefs.edit().putInt(key, i).apply()
            redraw()
        }
    })
}

internal fun MainActivity.showLyricsSettings() {
    val cur = currentLyricMode
    val items = LYRIC_LINE_NAMES.mapIndexed { i, name ->
        ((if (cur == i) "✓   " else "     ") + name) to {
            prefs.edit().putInt("lines", i).apply()
            setFullLyrics(false)
            redraw()
        }
    }.toMutableList()
    items.add("全屏歌词" to { openFullLyrics() })
    menu("歌词显示", items)
}

internal fun MainActivity.showCacheLimitSettings() {
    val cur = AudioCache.limitMb(this)
    val labels = listOf(256 to "256 MB", 512 to "512 MB（默认）", 1024 to "1 GB", 0 to "关闭缓存")
    menu("音乐自动缓存上限", labels.map { (mb, name) ->
        ((if (cur == mb) "✓   " else "     ") + name) to {
            AudioCache.setLimitMb(this, mb)
            message(if (mb == 0) "已关闭并清理音乐缓存" else "音乐缓存上限已设为 $name")
            redraw()
        }
    })
}

internal fun MainActivity.openDocumentPicker(write: Boolean) {
    val intent = Intent(if (write) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = if (write) "application/json" else "*/*"
        if (write) putExtra(Intent.EXTRA_TITLE, "随行音乐-歌单-${System.currentTimeMillis()}.json")
    }
    try {
        @Suppress("DEPRECATION")
        startActivityForResult(intent, if (write) 61 else 62)
    } catch (_: ActivityNotFoundException) {
        message("系统未提供文件选择器")
    }
}

internal fun MainActivity.showSettingsMenu() {
    val theme = prefs.getInt("theme", 0)
    val font = prefs.getInt("font", 0)
    val skip = prefs.getBoolean("skip", true)
    val voiceToast = prefs.getBoolean(VoiceReceiver.PREF_VOICE_TOAST, true)
    val st = AudioCache.stats(this)
    val lyricCount = LyricCache.count(this)
    val limitText = when (st.limitMb) {
        0 -> "已关闭"
        1024 -> "1 GB"
        else -> "${st.limitMb} MB"
    }
    menu("随行音乐  ·  3.6.0", listOf(
        "外观　${THEME_NAMES[theme]}" to { showOptionMenu("theme", THEME_NAMES, theme, "外观") },
        "字号　${FONT_SIZE_NAMES[font]}" to { showOptionMenu("font", FONT_SIZE_NAMES, font, "字号") },
        "歌词　${LYRIC_LINE_NAMES[currentLyricMode]}" to { showLyricsSettings() },
        (if (isDrivingMode) "退出驾驶模式" else "进入驾驶模式") to { toggleDrivingFromSettings() },
        "播放失败自动跳过　${if (skip) "开" else "关"}" to {
            prefs.edit().putBoolean("skip", !skip).apply()
            message(if (skip) "已关闭自动跳过" else "最多连续尝试 3 首")
        },
        "小迪语音提示　${if (voiceToast) "开" else "关"}" to {
            prefs.edit().putBoolean(VoiceReceiver.PREF_VOICE_TOAST, !voiceToast).apply()
            message(if (voiceToast) "已关闭语音提示弹窗" else "已开启语音提示弹窗")
        },
        "导出歌单与收藏" to { openDocumentPicker(true) },
        "导入歌单与收藏" to { openDocumentPicker(false) },
        "音乐缓存上限　$limitText" to { showCacheLimitSettings() },
        "清理音乐缓存　${st.count} 首 · ${formatCacheSize(st.bytes)}" to {
            if (st.count == 0 && st.bytes == 0L) message("当前暂无已缓存歌曲")
            else confirm("清理已缓存的 ${st.count} 首音乐（${formatCacheSize(st.bytes)}）？", "清理") {
                Sources.POOL.execute {
                    val done = AudioCache.clear(this)
                    mainUi.post {
                        if (!isDestroyed) {
                            redraw()
                            message(if (done) "已清理音乐缓存" else "部分缓存未清理")
                        }
                    }
                }
            }
        },
        "清理歌词与封面缓存　${lyricCount} 首词" to {
            confirm("清理封面与本地歌词缓存（$lyricCount 首）？", "清理") {
                Sources.POOL.execute {
                    val imgDone = ImageLoader.clear(this)
                    val lrcDone = LyricCache.clear(this)
                    mainUi.post {
                        if (!isDestroyed) message(if (imgDone && lrcDone) "已清理封面与歌词缓存" else "部分缓存未清理")
                    }
                }
            }
        }
    ))
}
