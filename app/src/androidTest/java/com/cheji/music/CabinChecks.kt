package com.cheji.music

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.*
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.File

/** Runs on the isolated .dev package. Only seeds an empty library. */
class CabinChecks: Instrumentation(){
    override fun onCreate(arguments:Bundle?){super.onCreate(arguments);start()}
    private lateinit var activity:MainActivity
    private fun step(action:()->Unit){
        var problem:Throwable?=null
        runOnMainSync{try{action()}catch(e:Throwable){problem=e}}
        problem?.let{throw it}
        waitForIdleSync()
        Thread.sleep(170)
    }
    private fun views(v:View):Sequence<View> = sequence{
        yield(v)
        if(v is ViewGroup)for(i in 0 until v.childCount)yieldAll(views(v.getChildAt(i)))
    }
    private fun match(label:String)=views(activity.stage).firstOrNull{it.contentDescription==label || it is TextView && it.text.toString()==label}
    private fun click(label:String)=step{
        var v=checkNotNull(match(label)){"missing: $label"}
        while(!v.isClickable)v=v.parent as View
        check(v.performClick())
    }
    private fun frame(w:Int,h:Int)=step{
        val stage=activity.stage
        stage.layoutParams=stage.layoutParams.apply{width=w;height=h}
    }
    private fun capture(name:String)=step{
        val stage=activity.stage
        val img=Bitmap.createBitmap(stage.width,stage.height,Bitmap.Config.ARGB_8888)
        stage.draw(Canvas(img))
        File(activity.filesDir,"$name.png").outputStream().use{img.compress(Bitmap.CompressFormat.PNG,100,it)}
        img.recycle()
    }
    override fun onStart(){
        try{
            val ctx=targetContext
            check(ctx.packageName.endsWith(".dev"))
            val lib=Library(ctx)
            val titles=listOf("一路向晚","蓝色潮汐","山野来信","清晨六点","穿过山谷","海岸线","城市夜行")
            val songs=titles.mapIndexed{i,t->Song("wy","test$i",t,if(i%2==0)"林川" else "夏禾","远方来信","",252)}
            if(lib.lists.isEmpty() && lib.likes.songs.isEmpty() && lib.queue.isEmpty()){
                lib.lists.add(Library.Mix("周末自驾",songs.toMutableList(),pinned=true))
                lib.lists.add(Library.Mix("下班路上",songs.take(3).toMutableList()))
                lib.likes.songs.addAll(songs.take(4));lib.saveLists()
                lib.queue.addAll(songs);lib.saveQueue();lib.position(songs.first().key(),86000)
                songs.take(3).forEach{lib.remember(it)}
                repeat(8){lib.favorite(Entry(Category.LIST,"wy:${1000+it}","测试歌单 ${it+1}","","收藏"))}
                repeat(20){lib.history("搜索 ${it+1}")}
            }
            check(lib.lists.any{it.name=="周末自驾"})
            check(!Sources.audioLooksFull("https://cdn.example.com/jd-musicrep-ts/clip.mp3"))
            check(!Sources.audioLooksFull("https://cdn.example.com/RS02123456.mp3"))
            check(!Sources.audioLooksFull(""))
            // Verify BYD DiLink / XiaoDi voice slot parsing & graceful degradation on non-BYD hardware
            val v1 = VoiceReceiver.interpretSlots("播放晴天", "周杰伦", null)
            check(v1.keyword == "晴天" && v1.artist == "周杰伦"){"v1 failed: $v1"}
            val v2 = VoiceReceiver.interpretSlots(null, "梁静茹", "情歌")
            check(v2.keyword == "情歌" && v2.artist == "梁静茹"){"v2 tags fallback failed: $v2"}
            val v3 = VoiceReceiver.interpretSlots("放爱", null, null)
            check(v3.keyword == "放爱" && v3.degluedKeyword == "爱"){"v3 sticky lead failed: $v3"}
            val v4 = VoiceReceiver.interpretSlots("  ", "周杰伦", null)
            check(v4.keyword == null && v4.artist == "周杰伦"){"v4 artist-only failed: $v4"}
            val v5 = VoiceReceiver.interpretSlots("我想听一路向晚", "", "")
            check(v5.keyword == "一路向晚"){"v5 oral prefix failed: $v5"}
            VoiceRegistrar.register(ctx)
            VoiceStateReporter.resetDedupForTest()
            VoiceStateReporter.report(ctx, true, songs.first())
            VoiceStateReporter.report(ctx, true, songs.first()) // dedup no-op
            InstrumentReporter.reportSong(ctx, songs.first())
            InstrumentReporter.reportState(ctx, true)
            InstrumentReporter.reportProgress(ctx, 10, 252)
            InstrumentReporter.reportStop(ctx)
            // Verify LyricCache disk persistence & NetworkUtil probe
            LyricCache.clear(ctx)
            val testLrc = Lyrics().apply { synced = true; source = "test"; lrc = "[00:01.00]第一行\n[00:05.00]第二行"; parse() }
            LyricCache.put(ctx, "歌词缓存曲", "测试歌手", testLrc)
            val loadedLrc = LyricCache.get(ctx, "歌词缓存曲", "测试歌手")
            check(loadedLrc != null && loadedLrc.synced && loadedLrc.lines.size == 2){"LyricCache roundtrip failed"}
            LyricCache.clear(ctx)
            NetworkUtil.isOnline(ctx) // must never throw
            // Verify ExtraSources MD5 signer sanity
            check(ExtraSources.signQianqian(mapOf("appid" to "16073360", "word" to "晴天")).length == 32)
            val before=lib.backup()
            check(!before.contains("resolvedUrl"))
            check(runCatching{lib.parseBackup("{}")}.isFailure)
            val exported=File(ctx.cacheDir,"library-test.json")
            exported.writeText(before)
            val clone=lib.parseBackup(exported.readText())
            exported.delete()
            check(clone.saved.size==8 && clone.lists.first().pinned)
            lib.merge(clone);lib.merge(clone)
            check(before==Library(ctx).backup())
            check(Library(ctx).position().ms==86000)
            activity=startActivitySync(Intent(ctx,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            Thread.sleep(2700)
            capture("home")
            val firstRows=views(activity.stage).filterIsInstance<ListView>().firstOrNull()
            var longList="not available"
            var pagination="network unavailable"
            if(firstRows!=null){
                val initial=firstRows.count
                val sample=runCatching{Catalog.search(Category.LIST,"自驾",0).entries}.getOrDefault(emptyList())
                for(item in sample.filter{(it.subtitle.substringBefore(" ").toIntOrNull()?:0)>100}.take(3)){
                    var partial=0
                    val detailed=runCatching{Catalog.songs(item){songs,_->partial=songs.size}}.getOrNull()?:continue
                    if(detailed.size>100){
                        check(detailed.distinctBy{it.key()}.size==detailed.size)
                        longList="last partial $partial, ${detailed.size} unique tracks"
                        break
                    }
                }
                repeat(2){
                    step{firstRows.setSelection(firstRows.count-1)}
                    Thread.sleep(1800)
                }
                check(firstRows.count>initial*2){"Pagination: $initial -> ${firstRows.count}"}
                pagination="rows $initial -> ${firstRows.count}"
                val anchor=firstRows.firstVisiblePosition
                capture("paged")
                click("我的音乐");click("发现")
                step{check(views(activity.stage).filterIsInstance<ListView>().first().firstVisiblePosition==anchor)}
            }
            val prefs=ctx.getSharedPreferences("appearance",0)
            val old=prefs.all
            prefs.edit().putInt("theme",1).putInt("font",2).apply()
            frame(1280,700);capture("day")
            prefs.edit().apply{
                for(key in listOf("theme","font"))if(old[key]!=null)putInt(key,old[key] as Int)else remove(key)
            }.apply()
            frame(1500,700)
            click("我的音乐");capture("mine")
            step{check(views(activity.stage).filterIsInstance<TextView>().any{it.text.toString().startsWith("已缓存")}) {"missing cached entry in mine()"}}
            step{
                val fav=views(activity.stage).filterIsInstance<TextView>().first{
                    val t=it.text.toString(); t=="收藏歌单" || t.startsWith("收藏 ")
                }
                var target:View=fav
                while(!target.isClickable)target=target.parent as View
                check(target.performClick())
            }
            capture("saved")
            step{check(match("测试歌单 8")!=null);activity.onBackPressed()}
            click("周末自驾");capture("detail")
            click("播放队列")
            step{activity.onBackPressed()}
            step{
                val mini=views(activity.stage).filterIsInstance<TextView>().first{it.text.toString()=="一路向晚"}
                var target:View=mini
                while(!target.isClickable)target=target.parent as View
                check(target.performClick())
            }
            capture("player");click("驾驶模式");capture("drive")
            step{activity.onBackPressed()}
            frame(840,700);capture("square-player")
            click("收起");step{check(match("周末自驾")!=null)}
            click("发现")
            val visible=views(activity.stage).filterIsInstance<ListView>().firstOrNull()
            if(visible!=null)step{visible.setSelection(0)}
            Thread.sleep(1100);capture("square-home")
            frame(460,700);capture("small")
            frame(1440,700)
            click("搜索");capture("history")
            step{check(match("搜索 1")!=null)}
            step{views(activity.stage).filterIsInstance<EditText>().first().setText("自驾")}
            click("歌单");click("周末自驾")
            step{activity.onBackPressed()}
            step{check(match("周末自驾")!=null);check(views(activity.stage).filterIsInstance<EditText>().first().text.toString()=="自驾")}
            Thread.sleep(1100);capture("search")
            click("我的音乐");click("最近播放")
            step{check(match("山野来信")!=null)}
            val engine=activity.javaClass.getDeclaredField("service").apply{isAccessible=true}.get(activity) as PlayerService
            // Exercise the actual player with a generated silent PCM file, never a remote track.
            val silent=File(ctx.cacheDir,"silent-test.wav")
            val payload=8000*2*4
            val bytes=java.nio.ByteBuffer.allocate(44+payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bytes.put("RIFF".toByteArray()).putInt(36+payload).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000)
                .putShort(2).putShort(16).put("data".toByteArray()).putInt(payload)
            silent.writeBytes(bytes.array())
            step{engine.playUrl(silent.absolutePath,songs.first())}
            Thread.sleep(420)
            step{check(engine.isPrepared()&&engine.isPlaying()){"silent media did not start"};engine.pause()}
            step{check(!engine.isPlaying());engine.seekTo(1100)}
            step{check(engine.getPosition() in 850..1450);engine.resume()}
            step{check(engine.isPlaying());engine.stop()}
            // Verify AudioCache streaming tee-proxy + cross-source offline cache hit
            AudioCache.clear(ctx)
            val wavBytes=silent.readBytes()
            val testServer=java.net.ServerSocket(0,4,java.net.InetAddress.getByName("127.0.0.1"))
            val upstreamHits=java.util.concurrent.atomic.AtomicInteger(0)
            Thread({
                while(!testServer.isClosed){
                    val client=try{testServer.accept()}catch(_:Exception){break}
                    Thread{
                        client.use{sock->
                            val reader=sock.getInputStream().bufferedReader()
                            var rangeLine:String?=null
                            while(true){
                                val ln=reader.readLine()?:break
                                if(ln.isEmpty())break
                                if(ln.startsWith("Range:",true))rangeLine=ln
                            }
                            upstreamHits.incrementAndGet()
                            val out=sock.getOutputStream()
                            var start=0
                            if(rangeLine!=null && rangeLine.contains("bytes=")){
                                start=rangeLine.substringAfter("bytes=").substringBefore("-").trim().toIntOrNull()?:0
                            }
                            val len=(wavBytes.size-start).coerceAtLeast(0)
                            val hdr=if(rangeLine!=null)"HTTP/1.1 206 Partial Content\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\nContent-Range: bytes $start-${wavBytes.size-1}/${wavBytes.size}\r\nContent-Length: $len\r\nConnection: close\r\n\r\n"
                                else "HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nAccept-Ranges: bytes\r\nContent-Length: ${wavBytes.size}\r\nConnection: close\r\n\r\n"
                            out.write(hdr.toByteArray())
                            if(len>0)out.write(wavBytes,start,len)
                            out.flush()
                        }
                    }.start()
                }
            }).apply{isDaemon=true;start()}
            val cacheSong=Song("tx","cache_verify_1","缓存验证曲","测试歌手","测试专辑","",4)
            step{engine.playUrl("http://127.0.0.1:${testServer.localPort}/test.wav",cacheSong)}
            Thread.sleep(750)
            step{check(engine.isPrepared()&&engine.isPlaying()){"proxy stream did not start"}}
            check(AudioCache.has(ctx,cacheSong)){"played song was not cached to disk"}
            val crossSourceSong=Song("wy","other_id_99","缓存验证曲","测试歌手","", "",4)
            check(AudioCache.find(ctx,crossSourceSong)!=null){"cross-source title/artist cache index missed"}
            testServer.close()
            step{engine.stop()}
            // Upstream HTTP server is now CLOSED (100% offline): replay must still succeed from local disk cache!
            step{engine.playUrl("http://127.0.0.1:1/offline.wav",crossSourceSong)}
            Thread.sleep(350)
            step{check(engine.isPrepared()&&engine.isPlaying()){"offline cached replay failed"};engine.stop()}
            check(AudioCache.remove(ctx,crossSourceSong)){"single-song AudioCache.remove failed"}
            check(!AudioCache.has(ctx,cacheSong)){"removed song still present in cache"}
            AudioCache.clear(ctx)
            // Verify MediaPlayer.prepareAsync() watchdog timeout fires on a hanging upstream stream
            val hangServer=java.net.ServerSocket(0,2,java.net.InetAddress.getByName("127.0.0.1"))
            val hangClients=java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
            Thread({
                while(!hangServer.isClosed){
                    val s=try{hangServer.accept()}catch(_:Exception){break}
                    hangClients.add(s) // accept TCP and intentionally never send HTTP headers
                }
            }).apply{isDaemon=true;start()}
            val watchdogFired=java.util.concurrent.atomic.AtomicBoolean(false)
            val prevEvents=engine.javaClass.getDeclaredField("events").apply{isAccessible=true}.get(engine) as? PlayerService.Events
            val origTimeout=engine.prepareTimeoutMs
            engine.prepareTimeoutMs=900L
            runOnMainSync{
                engine.setEvents(object:PlayerService.Events{
                    override fun onPlayState(playing:Boolean){}
                    override fun onPrepared(durationMs:Int){}
                    override fun onCompletion(){}
                    override fun onError(message:String){if(message.contains("超时"))watchdogFired.set(true)}
                    override fun onSkipNext(){}
                    override fun onSkipPrev(){}
                })
                engine.playUrl("http://127.0.0.1:${hangServer.localPort}/hang.mp3",Song("tx","hang_1","超时测试曲","测试","", "",180))
            }
            Thread.sleep(1500)
            check(watchdogFired.get()){"prepareAsync watchdog did not fire on stalled stream"}
            check(!engine.isPrepared() && !engine.isPlaying()){"stalled player was not released after timeout"}
            engine.prepareTimeoutMs=origTimeout
            runOnMainSync{engine.setEvents(prevEvents);engine.stop()}
            hangClients.forEach{runCatching{it.close()}}
            hangServer.close()
            // Verify autonomous background skip & auto-completion after MainActivity is destroyed
            val bgQueue=listOf(
                Song("wy","bg1","后台测试曲一","林川","远方来信","",1).apply{resolvedUrl=silent.absolutePath},
                Song("wy","bg2","后台测试曲二","夏禾","远方来信","",4).apply{resolvedUrl=silent.absolutePath}
            )
            val liveLib=Library(ctx)
            val savedQueue=liveLib.queue.toList()
            val savedIdx=liveLib.index
            liveLib.queue.clear();liveLib.queue.addAll(bgQueue);liveLib.index=0;liveLib.saveQueue()
            step{engine.playUrl(silent.absolutePath,bgQueue[0])}
            Thread.sleep(260)
            step{activity.finish()}
            Thread.sleep(450)
            runOnMainSync{engine.setEvents(null)}
            ctx.startService(Intent(ctx,PlayerService::class.java).setAction(PlayerService.ACTION_NEXT))
            Thread.sleep(550)
            check(engine.activeSong()?.id=="bg2" && engine.isPlaying()){"background skip failed: ${engine.activeSong()?.id}"}
            ctx.startService(Intent(ctx,PlayerService::class.java).setAction(PlayerService.ACTION_PREV))
            Thread.sleep(550)
            check(engine.activeSong()?.id=="bg1" && engine.isPlaying()){"background prev failed: ${engine.activeSong()?.id}"}
            runOnMainSync{engine.seekTo(3700)}
            Thread.sleep(900)
            check(engine.activeSong()?.id=="bg2" && engine.isPlaying()){"background auto-completion advance failed: ${engine.activeSong()?.id}"}
            runOnMainSync{engine.stop()}
            silent.delete()
            val restoreLib=Library(ctx)
            restoreLib.queue.clear();restoreLib.queue.addAll(savedQueue);restoreLib.index=savedIdx;restoreLib.saveQueue()
            restoreLib.position(songs.first().key(),86000)
            finish(-1,Bundle().apply{putString("result","PASS library, merge, history, favorites, player, driving, return, resize, silent WAV, audio-cache, offline-replay, lyric-cache, extra-sources, prepare-watchdog, bg-skip, bg-completion, trial-filter, byd-voice, byd-instrument, $pagination, $longList")})
        }catch(e:Throwable){
            finish(0,Bundle().apply{putString("failure",e.stackTraceToString())})
        }
    }
}
