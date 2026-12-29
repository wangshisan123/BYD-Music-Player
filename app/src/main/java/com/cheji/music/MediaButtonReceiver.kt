package com.cheji.music

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.KeyEvent

/**
 * 老式 ACTION_MEDIA_BUTTON 兜底：Android 10 及部分车机媒体中心仍以广播派发媒体键。
 * Android 5+ 优先路由到活跃 MediaSession，此处仅作兼容，不读任何车机私有数据。
 */
class MediaButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Intent.ACTION_MEDIA_BUTTON != intent.action) return
        val key = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        } ?: return
        if (key.action != KeyEvent.ACTION_DOWN || key.repeatCount > 0) return
        val action = when (key.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE, PlayerService.KEYCODE_BYD_MEDIA_PLAY_PAUSE ->
                PlayerService.ACTION_TOGGLE
            KeyEvent.KEYCODE_MEDIA_NEXT -> PlayerService.ACTION_NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> PlayerService.ACTION_PREV
            else -> return
        }
        runCatching {
            context.startService(Intent(context, PlayerService::class.java).setAction(action))
        }
    }
}
