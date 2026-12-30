package com.cheji.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.KeyEvent

/**
 * 原生播放服务：MediaPlayer + 前台服务 + MediaSession + 音频焦点 + 来电/拔耳机暂停。
 * - 通知栏/锁屏/车机媒体卡片可通过 MediaSession 控制上一首/暂停/下一首
 * - 导航语音或来电（音频焦点短暂丢失）时自动暂停，恢复后继续
 * - 自动请求唤醒锁，切到导航等界面后播放不中断
 */
class PlayerService : Service() {

    interface Events {
        fun onPlayState(playing: Boolean)
        fun onPrepared(durationMs: Int)
        fun onCompletion()
        fun onError(message: String)
        fun onSkipNext()
        fun onSkipPrev()
    }

    inner class LocalBinder : Binder() {
        fun get(): PlayerService = this@PlayerService
    }

    private val binder = LocalBinder()
    private var mp: MediaPlayer? = null
    private lateinit var session: MediaSession
    private lateinit var am: AudioManager
    private var focusRequest: AudioFocusRequest? = null   // API26+
    private var legacyFocusListener: AudioManager.OnAudioFocusChangeListener? = null
    private var noisyReceiver: BroadcastReceiver? = null
    @Volatile
    private var events: Events? = null
    @Volatile
    private var bgSeq = 0
    @Volatile
    private var bgLoading = false
    private var bgFailures = 0
    @Volatile
    private var prepareGen = 0
    private var prepareWatchdog: Runnable? = null
    internal var prepareTimeoutMs: Long = PREPARE_TIMEOUT_MS
    private var bgLastSave = 0L
    private var prepared = false
    private var userPaused = false
    private var resumeOnFocus = false
    private var foreground = false
    @Volatile
    private var current: Song? = null
    private val handler = Handler(Looper.getMainLooper())
    private val posUpdater = object : Runnable {
        override fun run() {
            try {
                val p = mp
                if (p != null && prepared && p.isPlaying) {
                    session.setPlaybackState(buildState(true))
                    InstrumentReporter.reportProgress(applicationContext, p.currentPosition / 1000, p.duration / 1000)
                    if (events == null && android.os.SystemClock.elapsedRealtime() - bgLastSave >= 5000L) {
                        bgLastSave = android.os.SystemClock.elapsedRealtime()
                        current?.let { s ->
                            val lib = Library(applicationContext)
                            lib.position(s.key(), p.currentPosition, 0, lib.mode)
                        }
                    }
                }
            } catch (ignore: Exception) {
            }
            handler.postDelayed(this, 1000)
        }
    }

    private fun buildState(playing: Boolean): PlaybackState {
        return PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
                    or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
            )
            .setState(
                if (playing) PlaybackState.STATE_PLAYING else if (prepared) PlaybackState.STATE_PAUSED else PlaybackState.STATE_BUFFERING,
                getPosition().toLong(), if (playing) 1f else 0f
            )
            .build()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun setEvents(e: Events?) {
        this.events = e
        if (e != null) {
            ++bgSeq
            bgLoading = false
        }
    }

    override fun onCreate() {
        super.onCreate()
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        session = MediaSession(this, "CheJiMusic")
        if (Build.VERSION.SDK_INT < 26) {
            @Suppress("DEPRECATION")
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        }
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = resume()
            override fun onPause() = pause()
            override fun onSkipToNext() = dispatchSkip(1)
            override fun onSkipToPrevious() = dispatchSkip(-1)
            override fun onSeekTo(pos: Long) = seekTo(pos.toInt())
            override fun onStop() = pause()
            override fun onPlayFromSearch(query: String?, extras: android.os.Bundle?) {
                VoiceReceiver.handleSearchQuery(applicationContext, query, extras)
            }
            override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                val key = if (Build.VERSION.SDK_INT >= 33) {
                    mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                } ?: return false
                if (key.action != KeyEvent.ACTION_DOWN || key.repeatCount > 0) return true
                return when (key.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
                    KeyEvent.KEYCODE_MEDIA_PAUSE, KEYCODE_BYD_MEDIA_PLAY_PAUSE -> {
                        toggle()
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_NEXT -> { dispatchSkip(1); true }
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { dispatchSkip(-1); true }
                    else -> false
                }
            }
        })
        session.isActive = true

        val nr = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (AudioManager.ACTION_AUDIO_BECOMING_NOISY == intent?.action) pause()
            }
        }
        noisyReceiver = nr
        registerReceiver(nr, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        createChannel()
        VoiceRegistrar.register(this)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "播放控制", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            nm.createNotificationChannel(ch)
        }
    }

    // ------------------------------------------------------------ playback control
    @Synchronized
    fun playUrl(url: String, song: Song?) {
        ++bgSeq
        bgLoading = false
        bgFailures = 0
        playUrlInternal(url, song)
    }

    @Synchronized
    private fun playUrlInternal(url: String, song: Song?) {
        releasePlayer()
        current = song
        prepared = false
        userPaused = false
        resumeOnFocus = false
        try {
            val player = MediaPlayer()
            mp = player
            val gen = ++prepareGen
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            player.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            val dataSource = if (url.startsWith("http")) AudioCache.wrapPlayableUrl(applicationContext, song, url) else url
            player.setDataSource(dataSource)
            player.setOnPreparedListener { p ->
                if (p !== mp) return@setOnPreparedListener
                cancelPrepareWatchdog()
                val realDurMs = p.duration
                val expectedSec = current?.duration ?: 0
                // 终极试听兜底（仅针对远端在线流）：预期整曲 >= 90s 但实际音频 <= 68s 或不足预期 65%，判定为试听残片直接拦截跳过
                if (url.startsWith("http") && expectedSec >= 90 && realDurMs in 1..minOf(68_000, expectedSec * 650)) {
                    Log.w(TAG, "检测到试听片段 real=${realDurMs}ms expected=${expectedSec}s song=${current?.title}")
                    Sources.invalidateUrlCache(current)
                    releasePlayer()
                    bgLoading = false
                    updateSession(false)
                    val ev = events
                    if (ev != null) ev.onError("试听片段（${realDurMs / 1000}s），已自动跳过")
                    else handleBackgroundError()
                    return@setOnPreparedListener
                }
                prepared = true
                bgLoading = false
                bgFailures = 0
                val focus = requestFocus()
                if (focus == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    p.start()
                } else {
                    p.start() // 某些车机焦点被占用(如导航）也尽量播放
                }
                updateSession(true)
                val ev = events
                if (ev != null) {
                    ev.onPrepared(p.duration)
                } else {
                    current?.let { s ->
                        val lib = Library(applicationContext)
                        lib.remember(s)
                        lib.position(s.key(), 0, 0, lib.mode)
                    }
                    scheduleBackgroundPrefetch()
                }
            }
            player.setOnCompletionListener { p ->
                if (p !== mp) return@setOnCompletionListener
                updateSession(false)
                Notifier.update(this, current, false)
                val ev = events
                if (ev != null) ev.onCompletion()
                else skipBackground(1, auto = true, failed = false)
            }
            player.setOnErrorListener { p, what, extra ->
                if (p !== mp) return@setOnErrorListener true
                cancelPrepareWatchdog()
                Log.w(TAG, "MediaPlayer error what=$what extra=$extra")
                Sources.invalidateUrlCache(current)
                prepared = false
                bgLoading = false
                updateSession(false)
                val ev = events
                if (ev != null) ev.onError("播放失败 (code $what/$extra)")
                else handleBackgroundError()
                true
            }
            player.prepareAsync()
            schedulePrepareWatchdog(gen, player)
            updateSession(false)
        } catch (ex: Exception) {
            cancelPrepareWatchdog()
            Log.w(TAG, "playUrl failed", ex)
            bgLoading = false
            val ev = events
            if (ev != null) ev.onError("无法播放：" + ex.message)
            else handleBackgroundError()
        }
    }

    @Synchronized
    fun toggle() {
        if (bgLoading) {
            ++bgSeq
            bgLoading = false
            pause()
            return
        }
        val p = mp
        if (p == null) {
            if (events == null && current != null) skipBackground(0, auto = false, failed = false)
            return
        }
        try {
            if (p.isPlaying) pause() else resume()
        } catch (ignore: Exception) {
        }
    }

    /** 开始联网解析/缓冲前立即申请音频焦点，避免缓冲期间其他音乐应用（如 QQ 音乐）继续出声。 */
    @Synchronized
    fun acquireFocusForLoading() {
        userPaused = false
        resumeOnFocus = false
        requestFocus()
        val p = mp
        if (p != null && prepared) {
            try {
                if (p.isPlaying) p.pause()
            } catch (ignore: Exception) {
            }
        }
    }

    @Synchronized
    fun resume() {
        val p = mp
        if (p == null || !prepared) return
        userPaused = false
        resumeOnFocus = false
        requestFocus()
        try {
            p.start()
            updateSession(true)
            Notifier.update(this, current, true)
        } catch (ignore: Exception) {
        }
    }

    @Synchronized
    fun pause() {
        userPaused = true
        resumeOnFocus = false
        val p = mp
        if (p != null && prepared) {
            try {
                if (p.isPlaying) p.pause()
            } catch (ignore: Exception) {
            }
        }
        updateSession(false)
        Notifier.update(this, current, false)
        events?.onPlayState(false)
    }

    /** 清空播放列表时彻底停止播放并清掉通知/会话元数据 */
    @Synchronized
    fun stop() {
        ++bgSeq
        bgLoading = false
        bgFailures = 0
        AudioCache.cancelUnfinishedExcept("")
        releasePlayer()
        current = null
        abandonFocus()
        prepared = false
        userPaused = false
        resumeOnFocus = false
        updateSession(false)
    }

    @Synchronized
    fun seekTo(ms: Int) {
        val p = mp
        if (p != null && prepared) {
            try {
                p.seekTo(Math.max(0, ms))
            } catch (ignore: Exception) {
            }
        }
    }

    fun getPosition(): Int {
        try {
            val p = mp
            if (p != null && prepared) return p.currentPosition
        } catch (ignore: Exception) {
        }
        return 0
    }

    fun getDuration(): Int {
        try {
            val p = mp
            if (p != null && prepared) return p.duration
        } catch (ignore: Exception) {
        }
        return 0
    }

    fun isPlaying(): Boolean {
        return try {
            val p = mp
            p != null && prepared && p.isPlaying
        } catch (ignore: Exception) {
            false
        }
    }

    fun activeSong(): Song? = current
    fun isPrepared(): Boolean = prepared
    fun isUserPaused(): Boolean = userPaused
    fun isBackgroundLoading(): Boolean = bgLoading

    private fun schedulePrepareWatchdog(gen: Int, player: MediaPlayer) {
        cancelPrepareWatchdog()
        val timeout = prepareTimeoutMs
        val task = Runnable {
            synchronized(this@PlayerService) {
                if (gen != prepareGen || player !== mp || prepared) return@Runnable
                prepareWatchdog = null
                Log.w(TAG, "MediaPlayer prepareAsync timeout after ${timeout}ms: ${current?.title}")
                val stalledSong = current
                Sources.invalidateUrlCache(stalledSong)
                AudioCache.cancelUnfinishedExcept("")
                releasePlayer()
                bgLoading = false
                updateSession(false)
                val ev = events
                if (ev != null) ev.onError("加载超时 (${timeout / 1000}s)")
                else handleBackgroundError()
            }
        }
        prepareWatchdog = task
        handler.postDelayed(task, timeout)
    }

    private fun cancelPrepareWatchdog() {
        prepareWatchdog?.let { handler.removeCallbacks(it) }
        prepareWatchdog = null
    }

    private fun releasePlayer() {
        ++prepareGen
        cancelPrepareWatchdog()
        val p = mp
        if (p != null) {
            try {
                p.release()
            } catch (ignore: Exception) {
            }
            mp = null
        }
        prepared = false
    }

    // ------------------------------------------------------------ audio focus
    private fun requestFocus(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) {
                    val l = AudioManager.OnAudioFocusChangeListener { change -> handleFocus(change) }
                    focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
                        )
                        .setWillPauseWhenDucked(true)
                        .setOnAudioFocusChangeListener(l)
                        .build()
                }
                am.requestAudioFocus(focusRequest!!)
            } else {
                if (legacyFocusListener == null) {
                    legacyFocusListener = AudioManager.OnAudioFocusChangeListener { change -> handleFocus(change) }
                }
                @Suppress("DEPRECATION")
                am.requestAudioFocus(legacyFocusListener!!, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        } catch (e: Exception) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun handleFocus(change: Int) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnFocus = false
            if (isPlaying()) pauseInternal(true)
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            // 导航播报 / 来电：暂停并在焦点恢复后继续
            if (isPlaying()) {
                resumeOnFocus = true
                pauseInternal(false)
            }
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (resumeOnFocus && !userPaused) {
                resumeOnFocus = false
                resume()
            }
        }
    }

    /** 系统原因暂停：不改 userPaused，稍后自动恢复 */
    private fun pauseInternal(fromLoss: Boolean) {
        val p = mp
        if (p != null && prepared) {
            try {
                if (p.isPlaying) p.pause()
            } catch (ignore: Exception) {
            }
        }
        updateSession(false)
        Notifier.update(this, current, false)
        events?.onPlayState(false)
    }

    // ------------------------------------------------------------ session / notification
    @Volatile private var artKey: String = ""
    @Volatile private var artBitmap: Bitmap? = null
    @Volatile private var artLoadingKey: String = ""

    private fun scaleArt(src: Bitmap, maxPx: Int = 320): Bitmap {
        val w = src.width
        val h = src.height
        val longest = maxOf(w, h)
        if (longest <= maxPx || w <= 0 || h <= 0) return src
        val ratio = maxPx.toFloat() / longest.toFloat()
        val tw = maxOf(1, (w * ratio).toInt())
        val th = maxOf(1, (h * ratio).toInt())
        return runCatching { Bitmap.createScaledBitmap(src, tw, th, true) }.getOrDefault(src)
    }

    private fun buildMetadata(cur: Song, art: Bitmap?): MediaMetadata {
        val mb = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, cur.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, cur.artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, cur.album)
        val dur = getDuration()
        if (dur > 0) mb.putLong(MediaMetadata.METADATA_KEY_DURATION, dur.toLong())
        val url = cur.thumb.trim()
        if (url.startsWith("http://") || url.startsWith("https://")) {
            mb.putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, url)
            mb.putString(MediaMetadata.METADATA_KEY_ART_URI, url)
        }
        if (art != null && !art.isRecycled) {
            mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
            mb.putBitmap(MediaMetadata.METADATA_KEY_ART, art)
            mb.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, art)
        }
        return mb.build()
    }

    private fun currentArtFor(cur: Song): Bitmap? {
        val key = cur.key()
        if (key == artKey) {
            val b = artBitmap
            if (b != null && !b.isRecycled) return b
        }
        val cached = ImageLoader.getCached(cur.thumb)
        if (cached != null && !cached.isRecycled) {
            val scaled = scaleArt(cached)
            artKey = key
            artBitmap = scaled
            return scaled
        }
        return null
    }

    private fun ensureArt(cur: Song) {
        val key = cur.key()
        val url = cur.thumb.trim()
        if (key == artKey && artBitmap != null) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            artKey = ""
            artBitmap = null
            return
        }
        if (artLoadingKey == key) return
        artLoadingKey = key
        ImageLoader.loadBitmap(applicationContext, url) { bmp ->
            handler.post {
                if (artLoadingKey == key) artLoadingKey = ""
                val active = current ?: return@post
                if (active.key() != key) return@post
                if (bmp == null || bmp.isRecycled) return@post
                val scaled = scaleArt(bmp)
                artKey = key
                artBitmap = scaled
                runCatching { session.setMetadata(buildMetadata(active, scaled)) }
                val activePlaying = isPlaying()
                Notifier.update(this, active, activePlaying && prepared, scaled)
            }
        }
    }

    private fun updateSession(playing: Boolean) {
        try {
            session.setPlaybackState(buildState(playing))
            handler.removeCallbacks(posUpdater)
            if (playing) handler.postDelayed(posUpdater, 1000)
            val cur = current
            if (cur != null) {
                val art = currentArtFor(cur)
                session.setMetadata(buildMetadata(cur, art))
                if (art == null) ensureArt(cur)
                VoiceStateReporter.report(applicationContext, playing, cur)
                InstrumentReporter.reportSong(applicationContext, cur)
                InstrumentReporter.reportState(applicationContext, playing)
            }
            if (cur == null) {
                artKey = ""
                artBitmap = null
                session.setMetadata(null)
                InstrumentReporter.reportStop(applicationContext)
                stopForeground(STOP_FOREGROUND_REMOVE)
                foreground = false
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID)
            } else if (!playing && !prepared) {
                // 解析中：先让通知显示“缓冲中”
                Notifier.update(this, current, false, currentArtFor(cur))
            } else {
                Notifier.update(this, current, playing, currentArtFor(cur))
            }
        } catch (e: Exception) {
            Log.w(TAG, "updateSession", e)
        }
        events?.onPlayState(playing)
    }

    internal fun enterForeground(n: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(NOTIF_ID, n)
            foreground = true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
        }
    }

    internal fun leaveForegroundKeepNotification(n: Notification) {
        try {
            if (foreground) {
                stopForeground(STOP_FOREGROUND_DETACH)
                foreground = false
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "leaveForeground", e)
        }
    }

    internal fun getSession(): MediaSession = session

    // ------------------------------------------------------------ service lifecycle
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 8+/10+ 通过 startForegroundService 从后台广播冷启动时，5 秒内必须挂前台通知防崩溃
        if (!foreground) {
            Notifier.update(this, current, true)
        }
        val a = intent?.action
        if (a != null) {
            if (ACTION_TOGGLE == a) toggle()
            else if (ACTION_PREV == a) dispatchSkip(-1)
            else if (ACTION_NEXT == a) dispatchSkip(1)
        }
        return START_STICKY
    }

    /** 供小迪语音广播在冷启动或后台直接从持久化队列起播指定索引。 */
    fun playQueueIndex(index: Int) {
        handler.post {
            val lib = Library(applicationContext)
            if (lib.queue.isEmpty()) return@post
            val safeIdx = index.coerceIn(0, lib.queue.lastIndex)
            lib.index = safeIdx
            lib.settings()
            current = lib.queue[safeIdx]
            skipBackground(0, auto = false, failed = false)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(posUpdater)
        InstrumentReporter.reportStop(applicationContext)
        try {
            session.isActive = false
            session.release()
        } catch (ignore: Exception) {
        }
        try {
            val nr = noisyReceiver
            if (nr != null) unregisterReceiver(nr)
        } catch (ignore: Exception) {
        }
        abandonFocus()
        releasePlayer()
        super.onDestroy()
    }

    private fun abandonFocus() {
        try {
            val fr = focusRequest
            if (Build.VERSION.SDK_INT >= 26 && fr != null) am.abandonAudioFocusRequest(fr)
            else legacyFocusListener?.let {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(it)
            }
        } catch (ignore: Exception) {
        }
    }

    // ------------------------------------------------------------ notification builder
    object Notifier {
        fun update(svc: PlayerService, song: Song?, playing: Boolean, art: Bitmap? = null) {
            try {
                val open = Intent(svc, MainActivity::class.java)
                open.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                val content = PendingIntent.getActivity(svc, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

                val prev = PendingIntent.getService(svc, 1, Intent(svc, PlayerService::class.java).setAction(ACTION_PREV), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                val tog = PendingIntent.getService(svc, 2, Intent(svc, PlayerService::class.java).setAction(ACTION_TOGGLE), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                val next = PendingIntent.getService(svc, 3, Intent(svc, PlayerService::class.java).setAction(ACTION_NEXT), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

                @Suppress("DEPRECATION")
                val b: Notification.Builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(svc, CHANNEL_ID) else Notification.Builder(svc)
                b.setSmallIcon(R.drawable.ic_stat_music)
                    .setContentTitle(if (song == null) "随行音乐" else song.title)
                    .setContentText(song?.artist ?: "")
                    .setContentIntent(content)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                if (art != null && !art.isRecycled) b.setLargeIcon(art)
                b.addAction(Notification.Action.Builder(Icon.createWithResource(svc, R.drawable.ic_prev), "上一首", prev).build())
                    .addAction(Notification.Action.Builder(Icon.createWithResource(svc, if (playing) R.drawable.ic_pause else R.drawable.ic_play), if (playing) "暂停" else "播放", tog).build())
                    .addAction(Notification.Action.Builder(Icon.createWithResource(svc, R.drawable.ic_next), "下一首", next).build())
                    .setStyle(Notification.MediaStyle().setMediaSession(svc.getSession().sessionToken).setShowActionsInCompactView(0, 1, 2))
                val n = b.build()
                if (playing) svc.enterForeground(n)
                else svc.leaveForegroundKeepNotification(n)
            } catch (e: Exception) {
                Log.w(TAG, "notify failed", e)
            }
        }
    }

    companion object {
        private const val TAG = "CheJiPlayer"
        const val CHANNEL_ID = "playback"
        const val NOTIF_ID = 1001
        const val ACTION_TOGGLE = "com.cheji.music.TOGGLE"
        const val ACTION_PREV = "com.cheji.music.PREV"
        const val ACTION_NEXT = "com.cheji.music.NEXT"
        const val PREPARE_TIMEOUT_MS = 12_000L
        /** 比亚迪方向盘播放/暂停私有键码（非 Android 标准 85） */
        const val KEYCODE_BYD_MEDIA_PLAY_PAUSE = 353
    }

    /** Activity 被车机切导航回收后，前台服务独立读取持久队列完成自动连播与方向盘切歌 */
    internal fun dispatchSkip(delta: Int) {
        val ev = events
        if (ev != null) {
            handler.post { if (delta >= 0) ev.onSkipNext() else ev.onSkipPrev() }
        } else {
            handler.post { skipBackground(if (delta >= 0) 1 else -1, auto = false, failed = false) }
        }
    }

    @Synchronized
    private fun skipBackground(delta: Int, auto: Boolean, failed: Boolean) {
        val lib = Library(applicationContext)
        val q = lib.queue
        if (q.isEmpty()) return
        val curKey = current?.key()
        val curIdx = if (curKey != null) q.indexOfFirst { it.key() == curKey }.takeIf { it >= 0 } ?: lib.index else lib.index
        val step = when {
            !failed && auto && lib.mode == 1 -> 0
            !failed && lib.mode == 2 && q.size > 1 -> (1 until q.size).random()
            else -> delta
        }
        val nextIdx = ((curIdx + step) % q.size + q.size) % q.size
        val nextSong = q[nextIdx]
        if (!failed) bgFailures = 0
        lib.index = nextIdx
        lib.settings()
        val token = ++bgSeq
        releasePlayer()
        current = nextSong
        bgLoading = true
        userPaused = false
        resumeOnFocus = false
        updateSession(false)
        val localCached = AudioCache.find(applicationContext, nextSong, touch = true)
        if (localCached != null) {
            bgLoading = false
            playUrlInternal(localCached.absolutePath, nextSong)
            return
        }
        if (nextSong.resolvedUrl.startsWith("/")) {
            bgLoading = false
            playUrlInternal(nextSong.resolvedUrl, nextSong)
            return
        }
        Sources.POOL.execute {
            val r = runCatching { Sources.fastResolve(nextSong) }.getOrNull()
            handler.post {
                if (token != bgSeq || events != null) return@post
                if (r != null && r.ok && r.url.isNotBlank()) {
                    playUrlInternal(r.url, nextSong)
                } else {
                    bgLoading = false
                    handleBackgroundError()
                }
            }
        }
    }

    private fun handleBackgroundError() {
        val autoSkip = getSharedPreferences("appearance", Context.MODE_PRIVATE).getBoolean("skip", true)
        val qSize = Library(applicationContext).queue.size
        val token = bgSeq
        if (autoSkip && ++bgFailures < Math.min(qSize, 3)) {
            handler.postDelayed({
                if (token == bgSeq && events == null) skipBackground(1, auto = false, failed = true)
            }, 700)
        }
    }

    private fun scheduleBackgroundPrefetch() {
        val token = bgSeq
        handler.postDelayed({
            if (token != bgSeq || events != null || !isPlaying()) return@postDelayed
            val lib = Library(applicationContext)
            if (lib.queue.size <= 1) return@postDelayed
            val curKey = current?.key()
            val curIdx = if (curKey != null) lib.queue.indexOfFirst { it.key() == curKey }.takeIf { it >= 0 } ?: lib.index else lib.index
            val nextSong = lib.queue[(curIdx + 1) % lib.queue.size]
            if (!AudioCache.has(applicationContext, nextSong) && Sources.peekCachedUrl(nextSong) == null) {
                Sources.POOL.execute { runCatching { Sources.fastResolve(nextSong) } }
            }
        }, 3500)
    }
}
