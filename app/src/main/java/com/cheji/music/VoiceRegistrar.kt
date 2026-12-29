package com.cheji.music

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 向比亚迪小迪（com.byd.autovoice）注册本应用为「第三方音乐应用」。
 *
 * 移植自 ddmusic：通过广播 `com.byd.action.FUNCTION_UPDATE` 申报包名、类型与控制服务。
 * 说明：部分 DiLink 固件的 `ThirdMusicDaoManger` 仅接收白名单包名（如 `com.netease.cloudmusic.iot`），
 * 保留 `com.cheji.music` 包名时在非白名单固件上会被小迪静默忽略，不会产生任何副作用或异常。
 */
object VoiceRegistrar {
    private const val TAG = "CheJiVoiceReg"
    const val ACTION_FUNCTION_UPDATE = "com.byd.action.FUNCTION_UPDATE"
    const val PKG_AUTOVOICE = "com.byd.autovoice"

    fun register(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            val intent = Intent(ACTION_FUNCTION_UPDATE).apply {
                setPackage(PKG_AUTOVOICE)
                putExtra("EXTRA_PACKAGE_NAME", appCtx.packageName)
                putExtra("EXTRA_APPLICATION_TYPE", "MUSIC")
                putExtra("ISCONTROL", "true")
                putExtra("EXTRA_SERVICE_NAME", "${appCtx.packageName}/${PlayerService::class.java.name}")
            }
            appCtx.sendBroadcast(intent)
            Log.d(TAG, "已向小迪注册音乐应用: ${appCtx.packageName}")
        }.onFailure {
            Log.w(TAG, "向小迪注册失败: ${it.message}")
        }
    }
}
