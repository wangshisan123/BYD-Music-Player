package com.cheji.music

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 向比亚迪小迪（com.byd.autovoice）上报当前播放状态。
 *
 * 移植自 ddmusic：沿用车机系统原字段名（注意 `EXTRA_PALY_STATE` 为 DiLink 原样拼写，切勿修正）。
 * 同一首歌同一状态去重，避免秒级进度刷新或 MediaSession 重复触发时刷屏。
 */
object VoiceStateReporter {
    private const val TAG = "CheJiVoiceState"
    const val ACTION_NOTIFY = "com.byd.action.NOTIFY_AUTOVOICE_CURRENT_STATE"
    const val PKG_AUTOVOICE = "com.byd.autovoice"

    @Volatile
    private var lastKey: String? = null

    fun report(context: Context, playing: Boolean, song: Song?) {
        if (song == null) return
        val key = "${if (playing) "play" else "pause"}|${song.title}|${song.artist}"
        if (key == lastKey) return
        lastKey = key
        val appCtx = context.applicationContext
        runCatching {
            val intent = Intent(ACTION_NOTIFY).apply {
                setPackage(PKG_AUTOVOICE)
                putExtra("EXTRA_PACKAGE_NAME", appCtx.packageName)
                putExtra("EXTRA_PALY_STATE", if (playing) 1 else 0)
                putExtra("EXTRA_PROGRAM_NAME", song.title)
                putExtra("EXTRA_PROGRAM_TAGS", song.artist)
                putExtra("EXTRA_APPLICATION_TYPE", 1)
            }
            appCtx.sendBroadcast(intent)
            Log.d(TAG, "已上报小迪状态: $key")
        }.onFailure {
            Log.w(TAG, "上报小迪状态失败: ${it.message}")
        }
    }

    internal fun resetDedupForTest() {
        lastKey = null
    }
}
