package com.cheji.music

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.util.Log
import java.lang.reflect.Method

/**
 * 比亚迪 DiLink 仪表盘媒体信息上报（A/B 双链路全反射，失败独立静默降级）。
 *
 * 参考公开 BYD DiLink 仪表反射接口协议独立实现：
 * - A 链路：`AudioManager.setPlayMediaInfo / setPlayState / setPlayProgress`（先设 `mediaType=8` 推导 `mediaMode=1`）
 * - B 链路：`BYDAutoInstrumentDevice` / `BYDAutoAudioDevice` 直推（仅音频焦点归本应用时发送）
 *
 * 非比亚迪设备或 VHAL ACL 拒绝访问时自动停用对应链路，绝不影响正常播放。
 */
object InstrumentReporter {
    private const val TAG = "CheJiInstrument"
    private const val MODE_MUSIC = 1
    private const val STATE_PLAY = 0
    private const val STATE_PAUSE = 1
    private const val STATE_STOP = 2
    private const val MEDIA_TYPE_LOCAL_AUDIO = 8
    private const val INSTRUMENT_SOURCE_LOCAL = 1
    private const val INSTR_STATE_PLAY = 1
    private const val INSTR_STATE_PAUSE = 2
    private const val TITLE_BYTE_LIMIT = 96

    @Volatile
    private var initAttempted = false

    // A 链路：AudioManager 隐藏扩展
    private var mediaInfoClass: Class<*>? = null
    private var setInfoMethod: Method? = null
    private var setStateMethod: Method? = null
    private var setProgressMethod: Method? = null
    private var setTypeMethod: Method? = null
    private var getTypeMethod: Method? = null
    private var getFocusPkgMethod: Method? = null
    @Volatile
    private var pathADisabled = false

    // B 链路：仪表盘 / 音频设备直推
    private var instrumentDevice: Any? = null
    private var sendMusicInfoMethod: Method? = null
    private var sendMusicStateMethod: Method? = null
    private var sendMusicProgressMethod: Method? = null
    private var sendMusicSourceMethod: Method? = null
    private var audioDevice: Any? = null
    private var sendSingerMethod: Method? = null
    private var sendTotalTimeMethod: Method? = null
    private var sendPlayingTimeMethod: Method? = null
    @Volatile
    private var pathBDisabled = false
    private var sourceSent = false

    @Volatile
    private var pendingSong: Song? = null
    @Volatile
    private var infoDelivered = false

    private fun rootCause(t: Throwable): Throwable {
        var c = t
        while (c.cause != null && c.cause !== c) c = c.cause!!
        return c
    }

    @SuppressLint("PrivateApi")
    private fun ensure(ctx: Context): Boolean {
        val appCtx = ctx.applicationContext
        if (!initAttempted) {
            synchronized(this) {
                if (!initAttempted) {
                    initAttempted = true
                    // 初始化 A 链路
                    runCatching {
                        val cls = Class.forName("android.hardware.bydauto.multimedia.MediaInfo")
                        setInfoMethod = AudioManager::class.java.getMethod("setPlayMediaInfo", Int::class.javaPrimitiveType, cls)
                        setStateMethod = AudioManager::class.java.getMethod("setPlayState", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                        setProgressMethod = AudioManager::class.java.getMethod("setPlayProgress", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                        setTypeMethod = AudioManager::class.java.getMethod("setMediaType", Int::class.javaPrimitiveType)
                        getTypeMethod = AudioManager::class.java.getMethod("getMediaType")
                        mediaInfoClass = cls
                        Log.i(TAG, "BYD MultiMediaControl API (path A) available")
                    }.onFailure {
                        pathADisabled = true
                        Log.d(TAG, "BYD path A unavailable: ${rootCause(it).javaClass.simpleName}")
                    }
                    // 初始化 B 链路
                    runCatching {
                        val instCls = Class.forName("android.hardware.bydauto.instrument.BYDAutoInstrumentDevice")
                        instrumentDevice = instCls.getMethod("getInstance", Context::class.java).invoke(null, appCtx)
                        sendMusicInfoMethod = instCls.getMethod("sendMusicInfo", ByteArray::class.java)
                        sendMusicStateMethod = instCls.getMethod("sendMusicState", Int::class.javaPrimitiveType)
                        sendMusicProgressMethod = instCls.getMethod("sendMusicPlaybackProgress", Int::class.javaPrimitiveType)
                        sendMusicSourceMethod = instCls.getMethod("sendMusicSource", Int::class.javaPrimitiveType)

                        val audioCls = Class.forName("android.hardware.bydauto.audio.BYDAutoAudioDevice")
                        audioDevice = audioCls.getMethod("getInstance", Context::class.java).invoke(null, appCtx)
                        sendSingerMethod = audioCls.getMethod("sendSingerName", String::class.java)
                        sendTotalTimeMethod = audioCls.getMethod("sendAudioTotalTime", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                        sendPlayingTimeMethod = audioCls.getMethod("sendAudioPlayingTime", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                        Log.i(TAG, "BYD instrument API (path B) available")
                    }.onFailure {
                        pathBDisabled = true
                        Log.d(TAG, "BYD path B unavailable: ${rootCause(it).javaClass.simpleName}")
                    }
                }
            }
        }
        return !pathADisabled || !pathBDisabled
    }

    private fun audioManager(ctx: Context): AudioManager =
        ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun focusIsOurs(ctx: Context): Boolean {
        if (pathBDisabled) return false
        return runCatching {
            val m = getFocusPkgMethod ?: AudioManager::class.java.getMethod("getCurrentAudioFocusPackage").also {
                getFocusPkgMethod = it
            }
            val pkg = m.invoke(audioManager(ctx))
            ctx.applicationContext.packageName == pkg
        }.getOrDefault(false)
    }

    private fun ensureMediaType(ctx: Context) {
        if (pathADisabled) return
        val getM = getTypeMethod ?: return
        val setM = setTypeMethod ?: return
        runCatching {
            val am = audioManager(ctx)
            val cur = getM.invoke(am)
            if (cur !is Int || cur != MEDIA_TYPE_LOCAL_AUDIO) {
                setM.invoke(am, MEDIA_TYPE_LOCAL_AUDIO)
            }
        }.onFailure {
            Log.w(TAG, "ensureMediaType failed: ${rootCause(it).message}")
        }
    }

    private fun titleBytes(title: String?): ByteArray {
        val raw = (title ?: "").toByteArray(Charsets.UTF_16LE)
        return if (raw.size > TITLE_BYTE_LIMIT) raw.copyOf(TITLE_BYTE_LIMIT) else raw
    }

    fun reportSong(ctx: Context, song: Song?) {
        if (song == null || !ensure(ctx)) return
        if (!pathADisabled) {
            ensureMediaType(ctx)
            runCatching {
                val cls = mediaInfoClass ?: return@runCatching
                val info = cls.getDeclaredConstructor().newInstance()
                cls.getField("fileName").set(info, song.title)
                cls.getField("artistName").set(info, song.artist)
                cls.getField("albumName").set(info, song.album)
                cls.getField("duration").set(info, song.duration * 1000)
                setInfoMethod?.invoke(audioManager(ctx), MODE_MUSIC, info)
            }.onFailure {
                val cause = rootCause(it)
                Log.w(TAG, "path A setPlayMediaInfo failed: $cause")
                if (cause is SecurityException) pathADisabled = true
            }
        }
        pendingSong = song
        infoDelivered = false
        sendDirectInfoIfFocused(ctx)
    }

    private fun sendDirectInfoIfFocused(ctx: Context) {
        if (pathBDisabled || infoDelivered) return
        val song = pendingSong ?: return
        if (!focusIsOurs(ctx)) return
        runCatching {
            val inst = instrumentDevice ?: return@runCatching
            val audio = audioDevice ?: return@runCatching
            if (!sourceSent) {
                sendMusicSourceMethod?.invoke(inst, INSTRUMENT_SOURCE_LOCAL)
                sourceSent = true
            }
            sendMusicInfoMethod?.invoke(inst, titleBytes(song.title))
            sendSingerMethod?.invoke(audio, song.artist)
            val durSec = song.duration.coerceAtLeast(0)
            sendTotalTimeMethod?.invoke(audio, durSec / 3600, (durSec % 3600) / 60, durSec % 60)
            infoDelivered = true
            Log.i(TAG, "instrument info delivered: ${song.title}")
        }.onFailure {
            val cause = rootCause(it)
            Log.w(TAG, "path B direct report failed: $cause")
            if (cause is SecurityException) pathBDisabled = true
        }
    }

    fun reportState(ctx: Context, playing: Boolean) {
        if (!ensure(ctx)) return
        if (!pathADisabled) {
            ensureMediaType(ctx)
            runCatching {
                setStateMethod?.invoke(audioManager(ctx), MODE_MUSIC, if (playing) STATE_PLAY else STATE_PAUSE)
            }.onFailure {
                if (rootCause(it) is SecurityException) pathADisabled = true
            }
        }
        if (!pathBDisabled && focusIsOurs(ctx)) {
            runCatching {
                sendMusicStateMethod?.invoke(instrumentDevice, if (playing) INSTR_STATE_PLAY else INSTR_STATE_PAUSE)
            }.onFailure {
                if (rootCause(it) is SecurityException) pathBDisabled = true
            }
        }
    }

    fun reportStop(ctx: Context) {
        if (!ensure(ctx)) return
        if (!pathADisabled) {
            runCatching { setStateMethod?.invoke(audioManager(ctx), MODE_MUSIC, STATE_STOP) }
        }
        if (!pathBDisabled) {
            runCatching { sendMusicStateMethod?.invoke(instrumentDevice, INSTR_STATE_PAUSE) }
        }
    }

    fun reportProgress(ctx: Context, positionSec: Int, durationSec: Int) {
        if (!ensure(ctx)) return
        if (!pathADisabled) {
            runCatching { setProgressMethod?.invoke(audioManager(ctx), MODE_MUSIC, positionSec) }
                .onFailure { if (rootCause(it) is SecurityException) pathADisabled = true }
        }
        sendDirectInfoIfFocused(ctx)
        if (!pathBDisabled && focusIsOurs(ctx)) {
            runCatching {
                val pct = if (durationSec > 0) Math.round(positionSec * 100f / durationSec).coerceIn(0, 100) else 0
                sendMusicProgressMethod?.invoke(instrumentDevice, pct)
                sendPlayingTimeMethod?.invoke(audioDevice, positionSec / 3600, (positionSec % 3600) / 60, positionSec % 60)
            }.onFailure {
                if (rootCause(it) is SecurityException) pathBDisabled = true
            }
        }
    }

    internal fun isAvailable(): Boolean = !pathADisabled || !pathBDisabled
}
