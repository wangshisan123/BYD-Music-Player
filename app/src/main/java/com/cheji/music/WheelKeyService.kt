package com.cheji.music

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * 比亚迪方向盘按键直通服务。
 *
 * 背景：DiLink 的窗口管理器会在普通应用之前接管方向盘键，且播放/暂停使用私有键码 353
 * （标准媒体键为 85，上一首/下一首为标准 88/87）。无障碍服务在 Android 输入过滤阶段
 * 先于窗口管理器拿到按键，因此可把这三个键交给本应用的播放服务。
 *
 * 只筛选按键事件，不读取窗口内容、不读车机蓝牙/内存/传感器、不调用 BYD SDK。
 * 默认不启用；安装后通过系统无障碍开关或 ADB 命令开启：
 *   adb shell settings put secure enabled_accessibility_services com.cheji.music/.WheelKeyService
 *   adb shell settings put secure accessibility_enabled 1
 */
class WheelKeyService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 过滤按键的配置在 res/xml/wheel_key_service.xml 中声明（canRequestFilterKeyEvents=true）
        Log.i(TAG, "wheel key service connected")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return false
        val action = when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE, PlayerService.KEYCODE_BYD_MEDIA_PLAY_PAUSE ->
                PlayerService.ACTION_TOGGLE
            KeyEvent.KEYCODE_MEDIA_NEXT -> PlayerService.ACTION_NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> PlayerService.ACTION_PREV
            else -> return false
        }
        return runCatching {
            startService(Intent(this, PlayerService::class.java).setAction(action))
            true
        }.getOrDefault(false)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "CheJiWheelKey"
    }
}
