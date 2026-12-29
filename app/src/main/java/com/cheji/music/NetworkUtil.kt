package com.cheji.music

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * 轻量网络状态检测：用于地库/隧道/飞行模式下快速判定离线，
 * 直接命中本地音频与歌词缓存，避免无谓等待 3~12 秒超时。
 */
object NetworkUtil {
    fun isOnline(context: Context): Boolean = runCatching {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true) // 部分车机固件无 VALIDATED 标记，异常时放行以免误判离线
}
