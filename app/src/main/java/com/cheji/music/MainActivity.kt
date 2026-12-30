package com.cheji.music

import android.content.*
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.*
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import com.cheji.music.R.drawable as Art

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class MainActivity : CabinUi(), PlayerService.Events {
    private enum class Page(val label: String) {
        DISCOVER("发现"), RANK("排行榜"), MINE("我的音乐"), SEARCH("搜索"), SAVED("收藏歌单")
    }
    private val lib by lazy { Library(this) }
    private val queue get()=lib.queue
    private val track get()=queue.getOrNull(lib.index)
    private var page=Page.DISCOVER
    private var detail: Library.Mix?=null
    private var previous: Pair<Page,Library.Mix?>?=null
    private var priorAnchor:Pair<Int,Int>?=null
    private var drawer=false
    private var picker: Library.Mix?=null
    private var results=Library.Mix("搜索结果")
    private var searchKind=Category.SONG
    private val catalogRows=mutableListOf<Entry>()
    private var catalogMore=false;private var catalogBusy=false;private var catalogOffset=0;private var catalogToken=0
    private var listBusy=false
    private var restoreMs=0;private var resumeKey="";private var resumeApplied=false;private var lastSave=0L

    private var query=""
    private var loading=false
    private var error=""
    private var seq=0
    private var retry: (()->Unit)?=null
    private var charts=listOf<ChartInfo>()
    private val playlists=mutableListOf<PlaylistInfo>()
    private var more=true
    private var cat=10000000
    private var plSource="tx"
    private var wyCat="全部"
    private var chipOffset=0
    private val cats=linkedMapOf(10000000 to "全部",85 to "驾驶",6 to "流行",28 to "民谣",15 to "轻音乐",
        24 to "电子",136 to "经典",14 to "DJ",146 to "抖音热曲",165 to "国语",166 to "粤语",167 to "英语",11 to "摇滚",153 to "嘻哈")

    private val ui=Handler(Looper.getMainLooper())
    private var service: PlayerService?=null
    private var bound=false
    private var pending: Pair<String,Song>?=null
    private var playSeq=0
    private var loadingSong=false
    private var playHint=""
    private var failures=0
    private var lyricsPending=false
    private var lyric: Lyrics?=null
    private var lyricViews=listOf<TextView>()
    private var lastLine=-2


    private var playingSong: Song? = null
    private var playingResolver: String = ""
    private var playingCandidates: List<Song> = emptyList()
    private var sourceScanBusy: Boolean = false
    private var sourceScanGen: Int = 0
    private var progress: ProgressBar?=null
    private var elapsed: TextView?=null
    private var duration: TextView?=null
    private var miniTime: TextView?=null
    private val audio by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    private val stream=AudioManager.STREAM_MUSIC
    private var volume: SeekBar?=null
    private var speaker: ImageView?=null
    private var lastVolume=1
    private var ignoreNextState=false
    private var nextKey: String?=null
    private var textField: EditText?=null
    private var fullLyrics=false
    private var lyricsList:ListView?=null
    private var currentLyric=-1
    private var panel: ListView?=null
    private val connection=object: ServiceConnection {
        override fun onServiceConnected(name: ComponentName,binder: IBinder){
            val svc=(binder as PlayerService.LocalBinder).get()
            service=svc
            svc.setEvents(this@MainActivity)
            val waiting=pending
            if(waiting!=null){
                pending=null
                svc.playUrl(waiting.first,waiting.second)
            } else if(!loadingSong) {
                val resumingBgLoad=svc.activeSong()!=null && !svc.isPrepared() && !svc.isUserPaused()
                svc.activeSong()?.let { song ->
                    lib.index=queue.indexOfFirst { it.key()==song.key() }.takeIf { it>=0 } ?: run {
                        queue.add(song)
                        lib.saveQueue()
                        queue.lastIndex
                    }
                    if(resumingBgLoad){
                        play(lib.index)
                        return
                    }
                    loadLyrics(song,playSeq)
                }
                draw()
            }
        }
        override fun onServiceDisconnected(name: ComponentName){service=null;loadingSong=false;draw()}
    }

    override fun onCreate(state: Bundle?){
        super.onCreate(state)
        volumeControlStream=stream
        // 不再启用 FLAG_FULLSCREEN，避免比亚迪 DiLink 顶部日期/导航悬浮栏遮挡顶部导航栏
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.statusBarColor=0xff120f1e.toInt()
        window.navigationBarColor=0xff120f1e.toInt()
        stage=FrameLayout(this)
        stage.setOnApplyWindowInsetsListener { v, insets ->
            val top=if(android.os.Build.VERSION.SDK_INT>=30){
                insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()).top
            }else{
                @Suppress("DEPRECATION") insets.systemWindowInsetTop
            }
            val bottom=if(android.os.Build.VERSION.SDK_INT>=30){
                insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()).bottom
            }else{
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            val left=if(android.os.Build.VERSION.SDK_INT>=30){
                insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()).left
            }else{
                @Suppress("DEPRECATION") insets.systemWindowInsetLeft
            }
            val right=if(android.os.Build.VERSION.SDK_INT>=30){
                insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()).right
            }else{
                @Suppress("DEPRECATION") insets.systemWindowInsetRight
            }
            if(v.paddingTop!=top || v.paddingBottom!=bottom || v.paddingLeft!=left || v.paddingRight!=right){
                v.setPadding(left,top,right,bottom)
                v.post { draw() }
            }
            insets
        }
        setContentView(stage)
        stage.addOnLayoutChangeListener { _,l,t,r,b,ol,ot,or,ob ->
            if(r-l!=or-ol || b-t!=ob-ot) stage.post { draw() }
        }
        val intentService=Intent(this,PlayerService::class.java)
        startService(intentService)
        bound=bindService(intentService,connection,BIND_AUTO_CREATE)
        val saved=lib.position()
        resumeKey=saved.songKey
        if(track?.key()==saved.songKey)restoreMs=saved.ms
        lib.mode=saved.mode.coerceIn(0,2)
        handleIntent(intent)
        Sources.prewarm()
        if(page==Page.DISCOVER)fetchLists(true)
        ui.post(ticker)
    }
    override fun onConfigurationChanged(newConfig:android.content.res.Configuration){
        super.onConfigurationChanged(newConfig)
        stage.post{draw()}
    }
    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        // 保持标准状态栏可见，防止车机系统栏直接压在「发现 / 排行榜 / 我的音乐」上
    }
    override fun onNewIntent(intent: Intent){
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }
    private fun handleIntent(input: Intent){
        if(input.action==android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH){
            val q=input.getStringExtra(android.app.SearchManager.QUERY)
            VoiceReceiver.handleSearchQuery(this,q,input.extras)
            return
        }
        input.getStringExtra("query")?.takeIf { it.isNotBlank() }?.let {
            go(Page.SEARCH);drawer=false;picker=null;searchKind=Category.SONG;search(it)
        }
    }
    override fun onStop(){
        persistPosition(sync=true)
        super.onStop()
    }
    private fun persistPosition(sync:Boolean=false){
        val song=track?:return
        val pos=if(service?.isPrepared()==true)service?.getPosition()?:0 else restoreMs
        if(pos>0 && service?.isPrepared()==true){
            restoreMs=pos
            lib.position(song.key(),pos,lastLine,lib.mode,sync=sync)
        }
    }
    override fun onDestroy(){
        ++seq; ++playSeq; ++instantToken
        ui.removeCallbacksAndMessages(null)
        service?.setEvents(null)
        if(bound) unbindService(connection)
        if(service?.activeSong()==null) stopService(Intent(this,PlayerService::class.java))
        super.onDestroy()
    }
    private var expanded=false
    private var driving=false
    private var filter=""
    private var bulk=false
    private val selected=mutableSetOf<String>()
    private val anchors=object:LinkedHashMap<String,Pair<Int,Int>>(){
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Pair<Int,Int>>?)=size>64
    }
    private var rendered=""
    private var visibleList:ListView?=null
    private var renderedCols=1
    private var listCols=1
    private var refreshRows:((Int)->Unit)?=null
    private var detailLabel=""
    private var detailLimit=500
    private var detailTotal=0
    private val options get()=appearance
    private val lyricMode get()=options.getInt("lines",if(lib.lyrics)0 else 3)
    internal val prefs get()=options
    internal val mainUi get()=ui
    internal val currentLyricMode get()=lyricMode
    internal val isDrivingMode get()=driving
    internal fun redraw()=draw()
    internal fun setFullLyrics(v:Boolean){fullLyrics=v}
    internal fun openFullLyrics()=expandedLyrics()
    internal fun toggleDrivingFromSettings(){driving=!driving;expand()}
    private val isRunning get()=service?.isPlaying()==true || loadingSong
    private fun anchorKey()=when{
        detail!=null -> "detail"
        page==Page.SEARCH -> "$query:$searchKind"
        page==Page.DISCOVER -> "cat:$cat"
        else -> page.name
    }
    private fun rememberScroll(){
        val v=visibleList?:return
        val first=v.getChildAt(0)?:return
        anchors[rendered]=(v.firstVisiblePosition*renderedCols) to first.top
    }
    private fun expand(value:Boolean=true){
        hideKeyboard()
        fullLyrics=false
        expanded=value
        if(!value)driving=false
        draw()
    }
    override fun onBackPressed(){
        when{
            drawer -> {drawer=false;draw()}
            fullLyrics -> {fullLyrics=false;draw()}
            driving -> {driving=false;draw()}
            expanded -> expand(false)
            bulk -> {bulk=false;selected.clear();draw()}
            filter.isNotEmpty() -> {filter="";draw()}
            detail!=null -> go(page)
            page==Page.SEARCH -> {
                priorAnchor?.let{anchors["detail"]=it}
                go(previous?.first?:Page.DISCOVER,previous?.second)
                previous=null
            }
            page==Page.SAVED -> go(Page.MINE)
            page!=Page.DISCOVER -> go(Page.DISCOVER)
            else -> moveTaskToBack(true)
        }
    }
    private fun hideKeyboard(){
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(stage.windowToken,0)
    }
    private fun go(target:Page,mix:Library.Mix?=null,adding:Library.Mix?=null){
        hideKeyboard()
        if(target==Page.SEARCH && adding!=null && page==Page.SEARCH){
            picker=adding
            previous=Page.MINE to adding
            priorAnchor=null
        }
        if(target==Page.SEARCH && page!=Page.SEARCH){
            rememberScroll();priorAnchor=anchors["detail"]
            previous=page to detail?.takeUnless{loading||error.isNotEmpty()}
            songBusy=false
            query="";results=Library.Mix("搜索结果");searchKind=Category.SONG
            catalogRows.clear();catalogMore=false;catalogOffset=0;catalogBusy=false
            searchProblem="";catalogToken++;picker=adding
        }else if(target!=Page.SEARCH){picker=null;catalogToken++;catalogBusy=false}
        rememberScroll();visibleList=null
        if(mix!=null&&mix!==previous?.second)anchors.remove("detail")
        detail=mix;filter="";bulk=false;selected.clear()
        expanded=false;fullLyrics=false;driving=false;page=target
        seq++;loading=false;error="";retry=null;detailLabel=""
        textField=null
        if(mix==null && target==Page.RANK && charts.isEmpty())return fetchCharts()
        if(mix==null && target==Page.DISCOVER && playlists.isEmpty() && !listBusy)return fetchLists(true)
        draw(true)
    }
    private fun draw(reset:Boolean=false){
        if(stage.width<=0||stage.height<=0||isDestroyed||isFinishing)return
        rememberScroll()
        visibleList=null;listCols=1;refreshRows=null
        val panelOffset=panel?.firstVisiblePosition
        val focus=textField?.hasFocus()==true && !reset && !expanded
        val draft=if(!reset)textField?.text?.toString() else null
        textField=null;panel=null
        stage.removeAllViews()
        val home=expanded
        if(home){
            stage.setBackgroundColor(0xff111422.toInt())
            stage.put(ImageView(this).apply{
                scaleType=ImageView.ScaleType.CENTER_CROP
                setImageResource(Art.dusk)
            })
        }else stage.setBackgroundResource(Art.ambient)
        if(day)stage.put(View(this).apply{setBackgroundColor(if(home)0xcbfff8ed.toInt() else 0xfff4f3f0.toInt())})
        else if(home)stage.put(View(this).apply{setBackgroundColor(if(square||driving||fullLyrics)0x7708101a else 0x3308101a)})
        val useDock=!home && dockMode && track!=null
        val content=col()
        if(useDock){
            val shell=row()
            shell.add(leftDock(),u(300),full)
            shell.add(content,0,full,1f)
            stage.put(shell)
        }else{
            stage.put(content)
        }
        content.add(header(useDock),full,u(if(narrow)58 else 66))
        val body=col().apply{pad(if(useDock)22 else margin);if(!home)gravity=Gravity.TOP}
        lyricsList=null;currentLyric=-1
        content.add(body,full,0,1f)
        lyricViews=emptyList();lastLine=-2
        when{
            home && fullLyrics -> lyricsPage(body)
            home -> player(body)
            detail!=null -> listing(body,detail!!)
            page==Page.SEARCH -> searchPage(body)
            page==Page.DISCOVER -> discovery(body)
            page==Page.SAVED -> saved(body)
            page==Page.MINE -> mine(body)
            loading -> empty(body,"正在加载…")
            error.isNotEmpty() -> empty(body,error)
            else -> ranks(body)
        }
        if(!home){
            rendered=anchorKey();renderedCols=listCols
            visibleList=body.getChildAt(body.childCount-1) as? ListView
            anchors[rendered]?.let{(i,top)-> visibleList?.setSelectionFromTop(i/listCols,top)}
        }
        if(useDock){
            // 播放控制已在左侧常驻坞展示，不再占用底部通栏高度
        }else if(track!=null || home){
            content.add(footer(home),full,u(if(home)if(driving)144 else 114 else 78))
        }else{progress=null;volume=null;speaker=null}
        if(choosing.isNotEmpty()){
            stage.put(row().apply{
                pad(12)
                background=box(surface,32)
                add(text("准备播放 · $choosing",15,paper,true),u(205))
                add(glyph(Art.sx_x,"取消加载",20){instantToken++;choosing="";draw()},u(44))
            },wrap,u(46),Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        }
        if(drawer)showQueue(panelOffset?:lib.index)
        updateProgress()
        textField?.let{if(draft!=null && draft!=it.text.toString()){it.setText(draft);it.setSelection(it.length())};if(focus)it.requestFocus()}
    }
    private fun sourceLabel(src:String)=when(src){
        "wy"->"网易";"tx"->"QQ";"mg"->"咪咕";"kg"->"酷狗";"kw"->"酷我"
        "qqian"->"千千";"5sing"->"5sing";"bili"->"B站";"soda"->"汽水"
        else->""
    }
    /** 宽屏车机左侧常驻播放坞（参考 BYD DiLink 左控右览人体工学布局，不影响分屏/竖屏）。 */
    private fun leftDock()=col().apply{
        val song=track!!
        val padX=u(16)
        setPadding(padX,u(14),u(6),u(14))
        val card=col().apply{
            background=box(if(day)0xe6ffffff.toInt() else 0xc41a1529.toInt(),22)
            val cp=u(16)
            setPadding(cp,cp,cp,u(14))
            gravity=Gravity.CENTER_HORIZONTAL
            // 封面尺寸按可用高度自适应，确保矮屏横屏下播放控制键完整可见
            val availH=(stage.height-stage.paddingTop-stage.paddingBottom-u(58)).coerceAtLeast(u(320))
            val artSize=(availH-u(258)).coerceIn(u(96),u(216))
            val cover=photo(song.thumb,Art.sun,16).apply{tap{expand()}}
            add(cover,artSize,artSize)
            space(10)
            // 歌名 & 歌手 · 来源
            add(text(song.title,18,paper,true).apply{
                gravity=Gravity.CENTER_HORIZONTAL
                maxLines=1
                tap{expand()}
            },full,u(26))
            val srcTag=sourceLabel(song.source)
            val subText=playHint.ifBlank{
                if(srcTag.isNotEmpty()&&song.artist.isNotBlank())"${song.artist} · $srcTag"
                else song.artist.ifBlank{srcTag}
            }
            add(text(subText,13,soft).apply{
                gravity=Gravity.CENTER_HORIZONTAL
                maxLines=1
                tap{expand()}
            },full,u(21))
            add(Space(context),0,0,1f)
            // 5 个高频快捷操作：队列 / 收藏 / 词 / 循环 / 更多
            val actions=row()
            actions.gravity=Gravity.CENTER_VERTICAL
            actions.add(glyph(Art.sx_list,"播放队列",21,paper){drawer=true;draw()},0,u(40),1f)
            actions.add(FrameLayout(context).apply{put(like(song),u(40),u(40))},0,u(40),1f)
            actions.add(text("词",16,if(lyricMode==3)soft else ink,true,true).apply{
                gravity=Gravity.CENTER
                tap{showLyricsSettings()}
            },0,u(40),1f)
            actions.add(glyph(listOf(Art.sx_loop,Art.sx_one,Art.sx_shuffle)[lib.mode],"播放模式",20,if(lib.mode==0)paper else ink){
                lib.mode=(lib.mode+1)%3;lib.settings();message(listOf("列表循环","单曲循环","随机播放")[lib.mode]);draw()
            },0,u(40),1f)
            actions.add(glyph(Art.sx_more,"更多操作",21,paper){choose(listOf(song))},0,u(40),1f)
            add(actions,full,u(40))
            space(4)
            // 进度条 + 双端时长
            val dur0=service?.getDuration()?.takeIf{it>0}?:(song.duration*1000)
            val pos0=if(service?.isPrepared()==true)(service?.getPosition()?:0) else restoreMs
            elapsed=text(timeLabel(pos0/1000),12,soft,false,true)
            duration=text(timeLabel(dur0/1000),12,soft,false,true).apply{gravity=Gravity.END}
            miniTime=null
            progress=slider("播放进度",1000,if(dur0>0)(pos0*1000L/dur0).toInt() else 0,ink){p,end->
                val dur=service?.getDuration()?.takeIf{it>0}?:((track?.duration?:0)*1000)
                val pos=(dur*p.toLong()/1000).toInt()
                if(end){
                    restoreMs=pos
                    service?.seekTo(pos)
                    track?.let{resumeKey=it.key();lib.position(it.key(),pos,lastLine,lib.mode)}
                }
                elapsed?.text=timeLabel(pos/1000)
            }
            add(progress!!,full,u(24))
            add(row().apply{
                add(elapsed!!,0,full,1f)
                add(duration!!,0,full,1f)
            },full,u(17))
            space(6)
            // 大号播放控制
            volume=null;speaker=null
            val transport=row()
            transport.gravity=Gravity.CENTER
            transport.add(glyph(Art.sx_next,"上一首",28){skip(-1)}.apply{scaleX=-1f},u(58),u(54))
            transport.space(8)
            transport.add(glyph(if(isRunning)Art.sx_pause else Art.sx_play,if(isRunning)"暂停" else "播放",28,dark){toggle()}.apply{
                background=box(paper,58)
            },u(56),u(56))
            transport.space(8)
            transport.add(glyph(Art.sx_next,"下一首",28){skip(1)},u(58),u(54))
            add(transport,full,u(58))
        }
        add(card,full,0,1f)
    }
    private fun header(useDock:Boolean=false)=row().apply{
        pad(if(useDock)22 else margin)
        if(expanded){
            add(glyph(Art.sx_back,"收起",24){expand(false)}.apply{rotation=-90f},u(45))
            add(text(if(fullLyrics)"返回播放" else if(driving)"退出驾驶" else "收起",16,paper,true).apply{tap{onBackPressed()}},0,full,1f)
            if(!driving&&!fullLyrics)add(pill("驾驶模式"){driving=true;draw()},wrap,u(40))
            add(glyph(Art.sx_list,"播放队列"){drawer=true;draw()},u(57))
            add(glyph(Art.sx_settings,"设置"){showSettingsMenu()},u(46))
        }else{
            if(!useDock){
                add(glyph(Art.sx_wave,"随行音乐",33,null){go(Page.DISCOVER)},u(33))
                if(!narrow && ratio>1.05f)add(text(" 随行音乐",19,paper,true),u(if(square)113 else 130))
                add(Space(context),0,full,1f)
            }
            listOf(Page.DISCOVER,Page.RANK,Page.MINE).forEach{p->
                val on=page==p || p==Page.MINE && page==Page.SAVED
                val tab=FrameLayout(context).apply{
                    put(text(p.label,if(narrow)16 else 18,if(on)paper else soft,on,true))
                    if(on)put(View(context).apply{background=box(ink,3)},u(23),u(3),Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                    tap{go(p)}
                }
                add(tab,u((if(narrow)32 else 40)+p.label.length*20),u(48))
            }
            add(Space(context),0,full,1f)
            add(row().apply{
                background=box(glass,30)
                add(glyph(Art.sx_search,"搜索",21),u(45))
                if(!narrow)add(text("搜索",16),u(55))
                tap{if(page!=Page.SEARCH)go(Page.SEARCH)else if(detail!=null)go(Page.SEARCH)else textField?.requestFocus()}
            },wrap,u(43))
            add(glyph(Art.sx_settings,"设置",24){showSettingsMenu()},u(56))
        }
    }
    private fun sourceComparePanel(song:Song):View{
        val activeSrc=playingSong ?: song
        val activeLabel=playingResolver.ifBlank{sourceLabel(activeSrc.source).ifBlank{"未知来源"}}
        val activeKey=activeSrc.key()
        return col().apply{
            background=box(if(day)0xd9ffffff.toInt() else 0x8f141022.toInt(),16)
            pad(14,12)
            add(row().apply{
                add(text("歌源对比",15,paper,true),0,full,1f)
                add(text("● $activeLabel",13,ink,true).apply{
                    background=box(glass,20)
                    pad(9,2)
                },wrap,u(24))
            },full,u(28))
            space(6)
            val actualDur=service?.getDuration()?.takeIf{it>0}?.div(1000)?:activeSrc.duration
            val activeLine=listOf(
                activeSrc.title,
                activeSrc.artist,
                if(actualDur>0)timeLabel(actualDur) else ""
            ).filter{it.isNotBlank()}.joinToString(" · ")
            add(text("正在播放：$activeLine",12,ink).apply{maxLines=2},full,wrap)
            space(8)
            val cands=if(playingCandidates.isNotEmpty())playingCandidates else listOf(activeSrc)
            val listCol=col()
            cands.take(6).forEach{c->
                val isCur=c.key()==activeKey
                val label=sourceLabel(c.source).ifBlank{c.source}
                val rowView=row().apply{
                    background=box(if(isCur)0x38f4a882 else glass,10)
                    pad(10,6)
                    add(text(label,12,if(isCur)ink else soft,isCur).apply{maxLines=1},u(46))
                    add(col().apply{
                        add(text(c.title,13,if(isCur)paper else paper,isCur).apply{maxLines=1},full,u(18))
                        add(text(c.artist,11,soft).apply{maxLines=1},full,u(15))
                    },0,wrap,1f)
                    if(c.duration>0)add(text(timeLabel(c.duration),11,if(isCur)ink else soft),wrap)
                    if(!isCur)tap{switchSongSource(song,c)}
                }
                listCol.add(rowView,full,u(44))
                listCol.space(5)
            }
            val scroller=ScrollView(this@MainActivity).apply{
                isVerticalScrollBarEnabled=false
                addView(listCol,full,wrap)
            }
            add(scroller,full,0,1f)
            space(6)
            add(pill(if(sourceScanBusy)"正在搜索各音源…" else if(playingCandidates.size<=1)"搜索更多音源" else "重新搜索音源",false){
                if(!sourceScanBusy)scanCandidates(song)
            },full,u(32))
        }
    }
    private fun scanCandidates(song:Song){
        val gen=++sourceScanGen
        val wantKey=song.key()
        sourceScanBusy=true;draw()
        Sources.POOL.execute{
            val list=runCatching{
                val found=Sources.searchAll("${song.title} ${song.artist}".trim(),song.artist)
                found.filter{Sources.relevanceScore(it,song.title,song.artist)>=60}.take(8)
            }.getOrDefault(emptyList())
            ui.post{
                if(isDestroyed || gen!=sourceScanGen)return@post
                sourceScanBusy=false
                if(track?.key()!=wantKey){
                    if(expanded && !driving)draw()
                    return@post
                }
                playingCandidates=list
                if(list.size<=1)message("暂未找到其他匹配音源")
                if(expanded && !driving)draw()
            }
        }
    }
    private fun switchSongSource(displaySong:Song,cand:Song){
        val token=++playSeq
        playHint="切换至 ${sourceLabel(cand.source)}…"
        service?.acquireFocusForLoading()
        loadingSong=true;draw()
        Sources.POOL.execute{
            val r=runCatching{Sources.attempt(cand)}.getOrNull()
            ui.post{
                if(token!=playSeq || isDestroyed)return@post
                if(r!=null && r.ok && r.url.isNotBlank()){
                    playingSong=r.song ?: cand
                    playingResolver=r.resolver
                    start(displaySong,r.url,token)
                }else{
                    loadingSong=false;playHint=""
                    message("${sourceLabel(cand.source)} 无法播放，请换其他音源")
                    draw()
                }
            }
        }
    }
    private fun player(body:LinearLayout){
        val song=track
        if(song==null){
            body.add(text("今天想听什么？",32,paper,true,true),full,u(72))
            body.add(pill("搜索音乐",true){go(Page.SEARCH)},wrap,u(52))
            return
        }
        val center=square||driving
        val single=driving||lyricMode==1||lyricMode==0&&square
        val size=minOf(u(if(center)210 else 125),h(if(single)320 else 235),if(center)maxOf(u(66),stage.height-u(if(single)340 else 395))else u(125))
        val info=if(center)col() else row()
        if(center)info.gravity=Gravity.CENTER
        if(!driving)info.add(photo(song.thumb,Art.road,15),size,size)
        info.space(if(center)10 else 22)
        val words=col().apply{
            add(text(song.title,if(driving)38 else if(center)28 else 36,paper,true,center),full,u(if(center&&!driving)47 else 58))
            add(text(playHint.ifBlank{listOf(song.artist,song.album).filter{it.isNotBlank()}.distinct().joinToString("  ·  ")},17,if(playHint.isBlank())paper else ink,false,center),full,u(30))
        }
        if(center)info.add(words,full,wrap)else info.add(words,0,wrap,1f)
        if(!center && !driving){
            val split=row()
            val leftCol=col().apply{
                add(info,full,wrap)
                if(lyricMode!=3){
                    space(18)
                    lyricViews=(if(single)1..1 else 0..2).map{i->
                        val v=text("",if(i==1)26 else 18,if(i==1)paper else soft,i==1,false)
                        if(!day)v.setShadowLayer(5f,1f,2f,0x88000000.toInt())
                        v.tap{expandedLyrics()}
                        add(v,full,u(if(i==1)42 else 31))
                        v
                    }
                }
            }
            split.add(leftCol,0,full,1f)
            split.space(18)
            split.add(sourceComparePanel(song),u(290),full)
            body.add(split,full,0,1f)
            return
        }
        body.add(info,full,wrap)
        if(lyricMode==3)return
        body.space(12)
        lyricViews=(if(single)1..1 else 0..2).map{i->
            val v=text("",if(i==1)23 else 18,if(i==1)paper else soft,i==1,true)
            if(!day)v.setShadowLayer(5f,1f,2f,0x88000000.toInt())
            v.tap{expandedLyrics()}
            body.add(v,full,u(if(i==1)42 else 31))
            v
        }
    }
    private fun footer(home: Boolean)=col().apply {
        pad(margin)
        if(!home)background=box(surface,0)
        val timeline=row()
        elapsed=text("00:00",14,soft,true,true)
        duration=text(timeLabel(track?.duration?:0),14,soft,true,true)
        miniTime=null
        progress=if(!home)ProgressBar(this@MainActivity,null,android.R.attr.progressBarStyleHorizontal).apply{
            max=1000
            progressTintList=android.content.res.ColorStateList.valueOf(ink)
            progressBackgroundTintList=android.content.res.ColorStateList.valueOf(glass)
        }else slider("播放进度",1000,0,ink){p,end->
            val dur=service?.getDuration()?.takeIf{it>0}?:((track?.duration?:0)*1000)
            val pos=(dur*p.toLong()/1000).toInt()
            if(end){
                restoreMs=pos
                service?.seekTo(pos)
                track?.let{resumeKey=it.key();lib.position(it.key(),pos,lastLine,lib.mode)}
            }
            elapsed?.text=timeLabel(pos/1000)
        }
        if(home)timeline.add(elapsed!!,u(48))
        timeline.add(progress!!,0,full,1f)
        if(home)timeline.add(duration!!,u(48))
        if(track==null)timeline.visibility=View.INVISIBLE
        add(timeline,full,u(if(home)34 else 5))
        val controls=row()
        val song=track
        if(home){
            controls.add(row().apply{
                if(song!=null){
                    add(like(song),u(47))
                    if(!driving&&!narrow)add(glyph(Art.sx_folder,"加入歌单"){choose(listOf(song))},u(50))
                    if(!driving)add(text("词",18,if(lyricMode==3)soft else ink,true,true).apply{tap{showLyricsSettings()}},u(44))
                }
            },0,full,1f)
        }else{
            controls.add(row().apply{
                if(song!=null){
                    add(photo(song.thumb),u(49),u(49));space(10)
                    add(col().apply{
                        add(text(song.title,17,paper,true),full,u(26))
                        val sub=row()
                        sub.add(text(playHint.ifBlank{song.artist},14,soft),0,full,1f)
                        val dur0=service?.getDuration()?.takeIf{it>0}?:(song.duration*1000)
                        val pos0=if(service?.isPrepared()==true)(service?.getPosition()?:0) else restoreMs
                        val timeStr=if(dur0>0)"${timeLabel(pos0/1000)} / ${timeLabel(dur0/1000)}" else timeLabel(pos0/1000)
                        miniTime=text(timeStr,12,soft,false,true).apply{
                            gravity=Gravity.END or Gravity.CENTER_VERTICAL
                            maxLines=1
                        }
                        sub.space(8)
                        sub.add(miniTime!!,ViewGroup.LayoutParams.WRAP_CONTENT,full)
                        add(sub,full,u(24))
                    },0,full,1f)
                    tap{expand()}
                }
            },0,full,1f)
        }
        val size=u(if(driving)86 else if(home)62 else 54)
        val skipWidth=u(if(driving)97 else if(narrow)55 else 74)
        val arrow=if(driving)46 else 31
        controls.add(glyph(Art.sx_next,"上一首",arrow){skip(-1)}.apply{scaleX=-1f},skipWidth)
        controls.add(glyph(if(isRunning)Art.sx_pause else Art.sx_play,if(isRunning)"暂停" else "播放",arrow,dark){toggle()}.apply{
            background=box(paper,65)
        },size,size)
        controls.add(glyph(Art.sx_next,"下一首",arrow){skip(1)},skipWidth)
        volume=null;speaker=null
        val right=row().apply{
            gravity=Gravity.CENTER_VERTICAL or Gravity.END
            if(!narrow || home)add(glyph(listOf(Art.sx_loop,Art.sx_one,Art.sx_shuffle)[lib.mode],"播放模式",24,if(lib.mode==0)paper else ink){
                lib.mode=(lib.mode+1)%3;lib.settings();message(listOf("列表循环","单曲循环","随机播放")[lib.mode]);draw()
            },u(54))
            if(!home)add(glyph(Art.sx_list,"播放队列",26){drawer=true;draw()},u(54))
            else if(!square&&!driving){
                val sound=glyph(Art.sx_volume,"静音或恢复音量",24){
                    val v=audio.getStreamVolume(stream)
                    if(v>0)lastVolume=v
                    setVolume(if(v>0)0 else lastVolume);syncVolume()
                }
                speaker=sound.getChildAt(0) as ImageView
                add(sound,u(48))
                volume=slider("媒体音量",audio.getStreamMaxVolume(stream),audio.getStreamVolume(stream),paper){v,_->setVolume(v)}
                add(volume!!,u(106))
            }
        }
        controls.add(right,0,full,if(narrow&&!home).44f else 1f)
        add(controls,full,0,1f)
        space(5)
    }
    private fun setVolume(v: Int){
        try { audio.setStreamVolume(stream,v,0) }catch(_: SecurityException){message("请使用车机音量键")}
    }
    private fun syncVolume(){
        val v=audio.getStreamVolume(stream)
        if(volume?.tag==null)volume?.progress=v
        if(speaker?.tag!=(v==0)){
            speaker?.setImageResource(if(v==0)Art.sx_mute else Art.sx_volume)
            speaker?.tag=v==0
        }
    }


    // One navigation generation owns the visible results. Switching page cancels stale updates.
    private fun <T> fetch(work: ()->T, onResult: (T)->Unit) {
        val token=++seq
        loading=true;error=""
        retry={fetch(work,onResult)}
        draw()
        Sources.POOL.execute {
            val data=runCatching(work)
            ui.post {
                if(token!=seq || isDestroyed)return@post
                loading=false
                data.onSuccess(onResult).onFailure {error="加载失败，请检查网络"}
                draw()
            }
        }
    }
    private fun fetchCharts()=fetch({Sources.getQqCharts().flatMap { it.items }}) {
        charts=it
        if(it.isEmpty())error="排行榜暂时无法加载"
    }
    private var listProblem=false
    private var listOffset=0
    private var listToken=0
    private var searchProblem=""
    private var songBusy=false
    private fun notice(body:LinearLayout,reason:String,again:()->Unit){
        body.add(row().apply{
            add(text(reason,15,soft),0,full,1f)
            add(pill("重试",false,again),wrap,u(36))
        },full,u(43))
    }
    private fun fetchLists(reset:Boolean){
        if(reset){playlists.clear();listOffset=0;more=true}
        val start=listOffset
        val selected=cat
        val src=plSource
        val selectedWy=wyCat
        val token=++listToken
        val wasError=listProblem
        listProblem=false;listBusy=true
        if(reset||wasError)draw()
        Sources.POOL.execute{
            val data=runCatching{PlaylistSources.list(src,selected,selectedWy,start,20)}.getOrNull()
            ui.post{
                if(token!=listToken||isDestroyed)return@post
                listBusy=false
                if(data==null||data.failed||data.items.isEmpty()&&start<data.total){
                    listProblem=true
                }else{
                    val known=playlists.map{it.id}.toHashSet()
                    val fresh=data.items.filter{known.add(it.id)}
                    playlists.addAll(fresh);listOffset+=data.consumed
                    more=data.hasMore && fresh.isNotEmpty()
                }
                if(page==Page.DISCOVER && detail==null && !expanded){
                    if(!listProblem && start>0 && refreshRows!=null)refreshRows?.invoke(playlists.size)
                    else draw()
                }
            }
        }
    }
    private fun loadChart(c:ChartInfo){
        val target=detail?:return
        fetch({Sources.getQqChartDetail(c.id,100).songs.also{check(it.isNotEmpty())}}){target.songs.addAll(it)}
    }
    @Volatile private var instantToken=0
    private var choosing=""
    private fun instant(e:Entry?,chart:ChartInfo?=null){
        if(e?.id?.startsWith("local:")==true){
            val list=lib.lists.firstOrNull{it.name==e.title}?:return message("本地歌单不存在")
            return instantSongs(list.songs,e.title)
        }
        prepareList(e?.title?:chart!!.title){
            if(e!=null)Catalog.songs(e).also{check(it.isNotEmpty())}
            else Sources.getQqChartDetail(chart!!.id,100).songs
        }
    }
    private fun instantSongs(songs:List<Song>,title:String){
        val snapshot=songs.toList()
        prepareList(title){snapshot}
    }
    private fun prepareList(title:String,source:()->List<Song>){
        if(choosing==title)return
        val token=++instantToken
        choosing=title
        draw()
        ui.postDelayed({
            if(token==instantToken&&choosing.isNotEmpty()){
                instantToken++;choosing="";draw();message("等待超时，已保留原队列")
            }
        },45000)
        Sources.POOL.execute{
            val songs=runCatching{source().distinctBy{it.key()}}.getOrDefault(emptyList())
            var ready:Resolved?=null
            var startAt=0
            val attempts=if(options.getBoolean("skip",true))3 else 1
            for((index,song) in songs.take(attempts).withIndex()){
                if(instantToken!=token)return@execute
                val result=runCatching{resolve(song)}.getOrNull()
                if(result?.ok==true&&result.url.isNotBlank()){ready=result;startAt=index;break}
            }
            val resolved=ready
            ui.post{
                if(token!=instantToken||isDestroyed)return@post
                choosing=""
                if(resolved!=null){
                    queue.clear();queue.addAll(songs);lib.index=startAt;lib.saveQueue()
                    restoreMs=0;resumeApplied=false
                    play(startAt,readyUrl=resolved.url)
                }else{
                    draw()
                    message("未能开始播放，已保留原队列")
                    if(hasWindowFocus())menu(title,listOf("重试" to {prepareList(title,source)},"取消" to {}))
                }
            }
        }
    }
    private fun resolve(s:Song):Resolved{
        AudioCache.find(this,s,touch=true)?.let{
            return Resolved().apply{ok=true;url=it.absolutePath;song=s;resolver="本地缓存"}
        }
        return if(s.resolvedUrl.startsWith("/"))Resolved().apply{ok=true;url=s.resolvedUrl;song=s;resolver="local"}
        else Sources.fastResolve(s)
    }
    private fun empty(body: LinearLayout, reason: String){
        body.add(row().apply {
            gravity=Gravity.CENTER
            add(text(reason,17,soft)); space(18)
            if(detail==null&&error.isNotEmpty()&&retry!=null)add(pill("重试"){retry?.invoke()},wrap,u(45))
        },full,0,1f)
    }
    private fun search(value:String,remember:Boolean=true){
        val term=value.trim()
        if(term.isEmpty())return message("请输入关键词")
        rememberScroll();visibleList=null;hideKeyboard()
        query=term;textField=null;error="";searchProblem=""
        if(remember)lib.history(term)
        catalogRows.clear();catalogOffset=0;catalogMore=false;catalogBusy=false
        val token=++catalogToken
        songBusy=false
        if(searchKind!=Category.SONG){
            if(searchKind==Category.LIST){
                lib.lists.filter{it.name.contains(term,true)}.forEach{
                    catalogRows.add(Entry(Category.LIST,"local:"+it.name,it.name,it.songs.firstOrNull()?.thumb.orEmpty(),"本地歌单 · ${it.songs.size} 首"))
                }
            }
            searchCatalog(true)
            return
        }
        val local=(lib.likes.songs+lib.recent.songs+lib.lists.flatMap{it.songs}).filter{
            it.title.contains(term,true)||it.artist.contains(term,true)
        }.distinctBy{it.key()}
        results=Library.Mix("搜索结果",local.toMutableList())
        songBusy=true;draw(true)
        Sources.POOL.execute{
            val found=runCatching{Sources.searchAll(term,"").filter{Sources.searchRelevant(it,term)}
                .sortedByDescending{it.artist.split("/", "、", ",").any{name->name.trim().equals(term,true)}}
                .distinctBy{Triple(it.title.trim(),it.artist.trim(),it.duration)}}.getOrNull()
            ui.post{
                if(token!=catalogToken||isDestroyed)return@post
                songBusy=false
                val keys=local.map{it.key()}.toHashSet()
                results.songs.addAll(found.orEmpty().filter{keys.add(it.key())})
                if(found.isNullOrEmpty())searchProblem=if(local.isEmpty())"未找到在线结果，请检查网络或关键词" else "仅显示本地记录，播放仍需联网"
                if(!expanded&&detail==null)draw()
            }
        }
    }
    private fun searchCatalog(reset:Boolean){
        if(catalogBusy||(!catalogMore&&!reset)||query.isBlank())return
        catalogBusy=true
        val token=++catalogToken;val kind=searchKind;val term=query;val offset=catalogOffset
        val wasError=searchProblem.isNotBlank()
        searchProblem=""
        if(reset||wasError)draw(reset)
        Sources.POOL.execute{
            val data=runCatching{Catalog.search(kind,term,offset)}
            ui.post{
                if(token!=catalogToken||isDestroyed)return@post
                catalogBusy=false
                data.onSuccess{
                    val known=catalogRows.map{e->e.id}.toHashSet()
                    val fresh=it.entries.filter{e->known.add(e.id)}
                    catalogRows.addAll(fresh);catalogOffset=it.next;catalogMore=it.more&&fresh.isNotEmpty()
                }.onFailure{searchProblem="在线结果加载失败";catalogMore=true}
                if(!expanded&&detail==null){
                    if(searchProblem.isEmpty()&&offset>0&&refreshRows!=null)refreshRows?.invoke(catalogRows.size)
                    else draw()
                }
            }
        }
    }
    private fun openEntry(e:Entry,limit:Int=500){
        if(e.id.startsWith("local:")){
            val existing=lib.lists.firstOrNull{it.name==e.title}?:return message("本地歌单不存在")
            go(page,existing)
            return
        }
        val mix=detail?.takeIf{it.origin?.id==e.id && limit>500}?:Library.Mix(e.title,origin=e).also{go(page,it)}
        detailLimit=limit
        val generation=++seq
        loading=true;retry={openEntry(e,limit)};draw()
        Sources.POOL.execute{
            var total=0
            val data=runCatching{
                Catalog.songs(e,limit){batch,expected->
                    total=expected
                    ui.post{
                        if(generation==seq&&!isDestroyed){
                            mix.songs.clear();mix.songs.addAll(batch)
                            detailTotal=expected
                            detailLabel="已载入 ${batch.size} / $expected"
                            if(!expanded)draw()
                        }
                    }
                }
            }
            ui.post{
                if(generation!=seq||isDestroyed)return@post
                loading=false
                val complete=data.getOrNull()
                if(!complete.isNullOrEmpty()){mix.songs.clear();mix.songs.addAll(complete)}
                detailTotal=maxOf(total,mix.songs.size)
                detailLabel=when{
                    detailTotal>mix.songs.size && mix.songs.size>=limit -> "已载入 ${mix.songs.size} / $detailTotal"
                    detailTotal>mix.songs.size -> "已载入 ${mix.songs.size} / $detailTotal"
                    else -> ""
                }
                if(complete.isNullOrEmpty() || (detailTotal>mix.songs.size && mix.songs.size<limit))error="部分曲目不可用或网络异常"
                if(!expanded)draw()
            }
        }
    }
    private fun searchPage(body: LinearLayout){
        val input=field("搜索歌曲、歌单、歌手、专辑",query)
        textField=input
        input.setOnEditorActionListener { _,_,event ->
            if(event==null||event.action==KeyEvent.ACTION_DOWN)search(input.text.toString())
            true
        }
        body.add(row().apply {
            add(glyph(Art.sx_back,"返回"){onBackPressed()},u(50))
            add(input,0,full,1f);space(13)
            add(pill(" 搜索 ",true){search(input.text.toString())})
        },full,u(48))
        body.add(row().apply{Category.values().forEach{kind->
            add(pill(kind.title,searchKind==kind){
                searchKind=kind;catalogRows.clear();catalogOffset=0;catalogMore=false;error=""
                if(input.text.isNotBlank())search(input.text.toString(),false) else {query="";catalogToken++;searchProblem="";draw(true)}
            },wrap,u(40));space(9)
        }},full,u(43));body.space(5)
        if(searchProblem.isNotEmpty())notice(body,searchProblem){
            if(searchKind==Category.SONG)search(query,false)else searchCatalog(false)
        }
        when{
            query.isNotBlank()&&searchKind==Category.SONG->listing(body,results)
            query.isNotBlank()->catalogList(body)
            lib.keywords.isNotEmpty()->{
                body.add(row().apply{
                    add(text("搜索历史",18,paper,true),0,full,1f)
                    add(text("清空",15,soft).apply{tap{lib.history();draw()}},u(55))
                },full,u(40))
                val history=col()
                lib.keywords.forEach{term->history.add(row().apply{
                    add(glyph(Art.sx_history,"",18,soft),u(36));add(text(term,17),0,u(39),1f)
                    add(glyph(Art.sx_x,"删除",16,soft){lib.history(term,true);draw()},u(40))
                    tap{search(term)}
                },full,u(41))}
                body.add(ScrollView(this).apply{addView(history,full,wrap)},full,0,1f)
            }
            else->{
                body.add(text("热门歌手",18,paper,true),full,u(42))
                body.add(HorizontalScrollView(this).apply{isHorizontalScrollBarEnabled=false;addView(row().apply{listOf("周杰伦","林俊杰","陈奕迅","邓紫棋","孙燕姿","许巍").forEach{
                    add(pill(it){search(it)},wrap,u(41));space(8)
                }},wrap,full)},full,u(47))
            }
        }
    }
    private fun catalogList(body:LinearLayout){
        if(catalogRows.isEmpty())return empty(body,if(catalogBusy)"正在搜索…" else if(searchProblem.isEmpty())"暂无相关${searchKind.title}" else "")
        grid(body,catalogRows.size,next={
            if(catalogMore&&!catalogBusy&&searchProblem.isEmpty())searchCatalog(false)
        }){i->entryCard(catalogRows[i])}
    }
    private fun findInside(){
        dialog("在歌单内搜索"){d->
            val input=field("输入歌曲或歌手",filter)
            fun commit(value:String){filter=value.trim();d.dismiss();visibleList=null;anchors.remove("detail");draw()}
            input.setOnEditorActionListener{_,_,_->commit(input.text.toString());true}
            add(input,full,u(50));space(15)
            add(row().apply{
                add(pill("清空"){commit("")},0,full,1f);space(12)
                add(pill("搜索",true){commit(input.text.toString())},0,full,1f)
            },full,u(47))
        }
    }
    private fun listing(body:LinearLayout,mix:Library.Mix){
        val songs=mix.songs
        val local=mix in lib.lists
        val isDetail=detail!=null
        val filtered=if(filter.isBlank())songs else songs.filter{it.title.contains(filter,true)||it.artist.contains(filter,true)}
        val bar=row()
        if(isDetail)bar.add(glyph(Art.sx_back,"返回"){onBackPressed()},u(42))
        if(bulk){
            bar.add(text("已选 ${selected.size}",17),0,full,1f)
            bar.add(pill("全选"){selected.addAll(filtered.map{it.key()});draw()},wrap,u(40));bar.space(7)
            bar.add(pill("批量操作",true){batchMenu(mix)},wrap,u(40));bar.space(7)
            bar.add(pill("取消"){onBackPressed()},wrap,u(40))
        }else{
            val title=picker?.let{"添加到「${it.name}」"}?:mix.name
            val count=if(detailLabel.isNotBlank())detailLabel else "${songs.size} 首"
            val label=if(filter.isNotEmpty())"「$filter」 · ${filtered.size} 首" else title
            bar.add(text(label,18,paper,true).apply{tap{message("$title · $count")}},0,full,1f)
            if(!narrow)bar.add(text(count,14,soft),wrap)
            if(isDetail)bar.add(glyph(Art.sx_search,"歌单内搜索",22,if(filter.isEmpty())paper else ink){findInside()},u(45))
            mix.origin?.let{e->
                val saved=lib.favorites.any{it.id==e.id&&it.kind==e.kind}
                bar.add(glyph(if(saved)Art.sx_liked else Art.sx_heart,"收藏歌单",23,if(saved)ink else paper){lib.favorite(e);draw()},u(46))
            }
            if(songs.isNotEmpty()&&picker==null&&!loading){
                val origin=mix.origin
                if(origin!=null && detailTotal>songs.size && songs.size>=detailLimit && detailLimit<2000){
                    bar.space(6)
                    bar.add(pill("继续加载",false){openEntry(origin,minOf(detailLimit+500,2000))},wrap,u(41))
                }
                bar.space(6)
                bar.add(pill(if(detailLabel.isBlank())"播放全部" else "播放已载入",true){instantSongs(songs,mix.name)},wrap,u(41))
            }
            if(local&&picker==null&&(!square||songs.isEmpty())){
                bar.space(8);bar.add(pill("＋ 添加歌曲",songs.isEmpty()){go(Page.SEARCH,adding=mix)},wrap,u(41))
            }
            if(picker==null&&!loading)bar.add(glyph(Art.sx_more,"歌单操作"){mixMenu(mix)},u(50))
        }
        body.add(bar,full,u(54))
        if(error.isNotEmpty())notice(body,error){retry?.invoke()}
        if(narrow&&detailLabel.isNotBlank())body.add(text(detailLabel,14,soft),full,u(26))
        when{
            songs.isEmpty()&&loading -> empty(body,"加载中…")
            songs.isEmpty() -> empty(body,when{
                songBusy&&page==Page.SEARCH -> "正在搜索…"
                local -> "点击「添加歌曲」，搜索并收藏第一首歌"
                else -> "暂无歌曲"
            })
            filtered.isEmpty() -> empty(body,"没有匹配歌曲，返回可清空搜索")
            else ->body.add(songList(filtered),full,0,1f)
        }
    }
    private fun grid(body:LinearLayout,count:Int,cols:Int=columns,height:Int=cardHeight(),next:(()->Unit)?=null,item:(Int)->View){
        listCols=cols
        var itemCount=count
        val rows=ListView(this).apply{
            divider=null;dividerHeight=0;isVerticalScrollBarEnabled=false
            adapter=object:BaseAdapter(){
                override fun getCount()=(itemCount+cols-1)/cols
                override fun getItem(i:Int)=i
                override fun getItemId(i:Int)=i.toLong()
                override fun getView(i:Int,old:View?,parent:ViewGroup):View{
                    val key=i to minOf(cols,itemCount-i*cols)
                    if(old?.tag==key)return old
                    return row().apply{
                        tag=key
                        layoutParams=AbsListView.LayoutParams(full,height+u(12))
                        gravity=Gravity.TOP
                        repeat(cols){j->
                            if(j>0)space(14)
                            val idx=i*cols+j
                            add(if(idx<itemCount)item(idx)else Space(context),0,height,1f)
                        }
                    }
                }
            }
            if(next!=null)setOnScrollListener(object:AbsListView.OnScrollListener{
                override fun onScrollStateChanged(v:AbsListView,state:Int){}
                override fun onScroll(v:AbsListView,first:Int,visible:Int,total:Int){
                    if(total>0&&visible>0&&first+visible>=total-1)v.post{if(v===visibleList)next()}
                }
            })
        }
        refreshRows={size->
            itemCount=size
            (rows.adapter as? BaseAdapter)?.notifyDataSetChanged()
        }
        body.add(rows,full,0,1f)
    }
    private fun cardHeight():Int{
        val width=(stage.width-u(2*margin+14*(columns-1)))/columns
        return (width*(if(square).87 else .68)).toInt()+(u(73)*fontScale).toInt()
    }
    private fun card(title:String,subtitle:String,url:String,fallback:Int,playNow:()->Unit,open:()->Unit)=col().apply{
        val cover=photo(url,fallback,14)
        cover.put(playButton(title,playNow),u(51),u(51),Gravity.BOTTOM or Gravity.END)
        add(cover,full,0,1f)
        space(5)
        add(col().apply{
            gravity=Gravity.TOP
            add(text(title,16,paper,true).apply{isSingleLine=false;maxLines=2;gravity=Gravity.TOP},full,wrap)
            add(text(subtitle,13,soft),full,u(21))
        },full,(u(66)*fontScale).toInt())
        tap(open)
    }
    private fun playButton(title:String,run:()->Unit)=FrameLayout(this).apply{
        put(glyph(Art.sx_play,"",20,android.graphics.Color.WHITE).apply{background=box(0xc0181927.toInt(),32)},u(39),u(39))
        contentDescription="播放$title";tap(run)
    }
    private fun entryCard(e:Entry):View{
        val local=e.id.startsWith("local:")
        val offline=if(local)lib.lists.firstOrNull{it.name==e.title} else null
        val subtitle=if(local&&offline==null)"本地歌单已移除" else e.subtitle
        return card(e.title,subtitle,e.image,Art.hill,{instant(e)}){openEntry(e)}.apply{
            if(page==Page.SAVED)setOnLongClickListener{
                confirm("取消收藏「${e.title}」？","取消收藏"){
                    if(e in lib.favorites)lib.favorite(e)
                    draw()
                }
                true
            }
        }
    }
    private fun shortcuts(body:LinearLayout,mine:Boolean){
        val strip=row()
        val groups=if(mine)listOf(lib.likes,lib.recent,null)else listOf(null,lib.likes,lib.recent)
        groups.forEachIndexed{i,mix->
            if(i>0)strip.space(if(narrow)7 else 14)
            val saved=mine&&mix==null
            val label=mix?.name?:when{saved->"收藏歌单";track==null->"搜索音乐";isRunning->"正在播放";else->"继续播放"}
            val sub=when{saved->"${lib.favorites.size} 个歌单";mix!=null->"${mix.songs.size} 首歌曲";else->track?.title?:"歌曲 · 歌手 · 歌单"}
            val cover=photo("",when{saved->Art.ocean;mix===lib.likes->Art.sun;mix===lib.recent->Art.night;else->Art.dusk},14)
            val open:()->Unit={
                when{saved->go(Page.SAVED);mix!=null->go(page,mix);track==null->go(Page.SEARCH);isRunning->expand();else->toggle()}
            }
            val playNow:()->Unit={
                when{mix!=null&&mix.songs.isNotEmpty()->instantSongs(mix.songs,mix.name);mix==null&&!saved&&track!=null->toggle();else->open()}
            }
            val line=row().apply{
                val tint=when{saved->0xff1d4a50.toInt();mix===lib.likes->0xff742d42.toInt();mix===lib.recent->0xff34335e.toInt();else->0xff593244.toInt()}
                background=GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,intArrayOf(tint,0x55131a30))
                pad(if(narrow)3 else 10)
                val image=when{saved->Art.sx_list;mix==null&&track==null->Art.sx_search;mix==null&&isRunning->Art.sx_pause;else->Art.sx_play}
                val sz=if(narrow)34 else 40
                add(FrameLayout(context).apply{
                    put(glyph(image,"",20,0xff222032.toInt()).apply{background=box(0xf5ffffff.toInt(),40)},u(sz),u(sz))
                    contentDescription=if(saved||mix==null)label else "播放$label";tap(playNow)
                },u(if(narrow)42 else 56))
                add(col().apply{
                    add(text(label,if(narrow)15 else if(square)17 else 20,android.graphics.Color.WHITE,true),full,u(31))
                    add(text(sub,if(narrow)12 else 14,0xeaffffff.toInt()),full,u(23))
                },0,full,1f)
                tap(open)
            }
            cover.put(line);strip.add(cover,0,full,1f)
        }
        body.add(strip,full,u(if(narrow)81 else if(square)96 else 88))
    }
    private fun discovery(body:LinearLayout){
        if(!(dockMode && track!=null))shortcuts(body,false)
        val bar=row()
        bar.add(text("精选歌单",19,paper,true),u(if(narrow)92 else 112))
        val srcChips=row()
        PlaylistSources.sources.forEach{(code,label)->
            srcChips.add(pill(label,plSource==code){
                if(plSource!=code){
                    rememberScroll();visibleList=null;plSource=code;chipOffset=0
                    anchors.remove(anchorKey());fetchLists(true)
                }
            },wrap,u(36));srcChips.space(6)
        }
        val srcStrip=HorizontalScrollView(this).apply{isHorizontalScrollBarEnabled=false}
        srcStrip.addView(srcChips,wrap,full)
        bar.add(srcStrip,0,full,1f)
        body.add(bar,full,u(48))
        if(plSource=="tx"||plSource=="wy"){
            val chips=row()
            val strip=HorizontalScrollView(this).apply{isHorizontalScrollBarEnabled=false}
            if(plSource=="tx"){
                cats.forEach{(id,name)->
                    chips.add(pill(name,id==cat){
                        chipOffset=strip.scrollX
                        if(cat!=id){rememberScroll();visibleList=null;cat=id;anchors.remove(anchorKey());fetchLists(true)}
                    },wrap,u(36));chips.space(8)
                }
            }else{
                PlaylistSources.wyCats.forEach{name->
                    chips.add(pill(name,name==wyCat){
                        chipOffset=strip.scrollX
                        if(wyCat!=name){rememberScroll();visibleList=null;wyCat=name;anchors.remove(anchorKey());fetchLists(true)}
                    },wrap,u(36));chips.space(8)
                }
            }
            strip.addView(chips,wrap,full);strip.post{strip.scrollTo(chipOffset,0)}
            strip.setOnScrollChangeListener{_,x,_,_,_->chipOffset=x}
            body.add(strip,full,u(44))
        }
        if(listProblem)notice(body,"歌单加载失败，已保留现有内容"){fetchLists(false)}
        if(playlists.isEmpty())return empty(body,if(listBusy)"正在加载歌单…" else "暂无歌单")
        val src=plSource
        grid(body,playlists.size,next={if(more&&!listProblem&&!listBusy)fetchLists(false)}){i->
            val p=playlists[i]
            entryCard(Entry(Category.LIST,"$src:${p.id}",p.title,p.cover,p.creator))
        }
    }
    private fun ranks(body:LinearLayout){
        body.add(text("排行榜",22,paper,true),full,u(48))
        grid(body,charts.size,if(narrow)1 else if(square)2 else 3,u(185)){i->
            val c=charts[i]
            val cover=photo("",listOf(Art.sun,Art.night,Art.hill,Art.ocean,Art.road)[i%5],15)
            val block=col().apply{
                background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(0x8a100e22.toInt(),0xdf1b1021.toInt()))
                pad(15,11)
                add(text(c.title,21,-1,true),full,u(42))
                c.highlights.take(3).forEachIndexed{j,s->add(text("${j+1}   $s",15,-1),full,u(32))}
            }
            cover.put(block)
            cover.put(playButton(c.title){instant(null,c)},u(54),u(54),Gravity.TOP or Gravity.END)
            cover.tap{go(Page.RANK,Library.Mix(c.title));loadChart(c)}
            cover
        }
    }
    private fun saved(body:LinearLayout){
        body.add(row().apply{
            add(glyph(Art.sx_back,"返回"){go(Page.MINE)},u(46))
            add(text("收藏歌单  ·  ${lib.favorites.size}",21,paper,true),0,full,1f)
        },full,u(56))
        if(lib.favorites.isEmpty())empty(body,"还没有收藏歌单")else grid(body,lib.favorites.size){i->entryCard(lib.favorites[i])}
    }
    private fun cachedSongs():List<Song> =
        (lib.likes.songs+lib.recent.songs+lib.lists.flatMap{it.songs}+lib.queue)
            .distinctBy{it.key()}
            .filter{AudioCache.has(this,it)}
    private fun openCached(){
        val cached=cachedSongs()
        if(cached.isEmpty())return message("暂无已缓存歌曲，播放后自动缓存")
        go(Page.MINE,Library.Mix("已缓存歌曲",cached.toMutableList()))
    }
    private fun mine(body:LinearLayout){
        val cachedCount=AudioCache.stats(this).count
        if(dockMode && track!=null){
            // 双栏全屏：「最近播放」2 列×3 行卡片（对齐 QQ 车机高效点播路径）
            if(lib.recent.songs.isNotEmpty()){
                body.add(row().apply{
                    add(text("最近播放",19,paper,true),wrap)
                    add(glyph(Art.sx_right,"查看全部最近播放",18,soft),u(26))
                    tap{go(Page.MINE,lib.recent)}
                },full,u(42))
                val recent6=lib.recent.songs.take(6)
                for(r in 0 until (recent6.size+1)/2){
                    val pair=row()
                    for(c in 0 until 2){
                        val idx=r*2+c
                        if(c==1)pair.space(12)
                        val s=recent6.getOrNull(idx)
                        if(s!=null){
                            pair.add(row().apply{
                                background=box(surface,12)
                                pad(8)
                                add(photo(s.thumb,Art.night,8),u(44),u(44))
                                space(10)
                                add(col().apply{
                                    add(text(s.title,15,paper,true),full,u(22))
                                    add(text(s.artist,13,soft),full,u(18))
                                },0,wrap,1f)
                                tap{queue.clear();queue.addAll(lib.recent.songs);lib.index=idx;lib.saveQueue();play(idx)}
                            },0,u(60),1f)
                        }else{
                            pair.add(Space(this),0,u(60),1f)
                        }
                    }
                    body.add(pair,full,u(60))
                    body.space(8)
                }
            }
            body.add(row().apply{
                add(text("本地歌单",19,paper,true),0,full,1f)
                add(row().apply{
                    background=box(glass,24)
                    pad(12,0)
                    add(text("已缓存 $cachedCount",14,soft))
                    add(glyph(Art.sx_right,"查看已缓存歌曲",16,soft),u(22))
                    tap{openCached()}
                },wrap,u(36))
                space(8)
                if(lib.favorites.isNotEmpty()){
                    add(row().apply{
                        background=box(glass,24)
                        pad(12,0)
                        add(text("收藏 ${lib.favorites.size}",14,soft))
                        add(glyph(Art.sx_right,"查看全部收藏",16,soft),u(22))
                        tap{go(Page.SAVED)}
                    },wrap,u(36))
                    space(8)
                }
                add(pill("＋ 新建歌单",true){nameDialog()},wrap,u(36))
            },full,u(50))
            val dockLists=ArrayList<Library.Mix>(lib.lists)
            if(lib.likes.songs.isNotEmpty())dockLists.add(lib.likes)
            if(dockLists.isEmpty())empty(body,"新建一个歌单，收藏喜欢的歌曲")
            else grid(body,dockLists.size){i->
                val mix=dockLists[i]
                card(mix.name,(if(mix.pinned)"置顶 · " else "")+"${mix.songs.size} 首",mix.songs.firstOrNull()?.thumb.orEmpty(),
                    if(mix===lib.likes)Art.sun else Art.ocean,
                    {if(mix.songs.isEmpty())go(Page.MINE,mix)else instantSongs(mix.songs,mix.name)}){go(Page.MINE,mix)}.apply{
                        if(mix!==lib.likes)setOnLongClickListener{manage(mix);true}
                    }
            }
            return
        }
        shortcuts(body,true)
        body.add(row().apply{
            add(text("本地歌单",20,paper,true),0,full,1f)
            add(row().apply{
                add(text("已缓存  $cachedCount",15,soft))
                add(glyph(Art.sx_right,"查看已缓存歌曲",18,soft),u(27))
                tap{openCached()}
            },wrap,u(46))
            space(if(narrow)8 else 12)
            if(lib.favorites.isNotEmpty()&&!narrow){
                add(row().apply{
                    add(text("全部收藏  ${lib.favorites.size}",15,soft))
                    add(glyph(Art.sx_right,"查看全部收藏",18,soft),u(27))
                    tap{go(Page.SAVED)}
                },wrap,u(46))
                space(14)
            }
            add(pill(if(narrow)"＋ 新建" else "＋ 新建歌单",true){nameDialog()},wrap,u(41))
        },full,u(62))
        if(lib.lists.isEmpty())empty(body,"新建一个歌单，收藏喜欢的歌曲")
        else grid(body,lib.lists.size){i->
            val mix=lib.lists[i]
            card(mix.name,(if(mix.pinned)"置顶 · " else "")+"${mix.songs.size} 首",mix.songs.firstOrNull()?.thumb.orEmpty(),Art.ocean,
                {if(mix.songs.isEmpty())go(Page.MINE,mix)else instantSongs(mix.songs,mix.name)}){go(Page.MINE,mix)}.apply{
                    setOnLongClickListener{manage(mix);true}
                }
        }
    }
    private fun like(s: Song): View {
        val liked=lib.liked(s)
        return glyph(if(liked)Art.sx_liked else Art.sx_heart,if(liked)"取消喜欢" else "我喜欢",
            if(expanded)26 else 22,if(liked)ink else paper){
            lib.toggle(s);draw()
        }
    }
    private fun songList(source: List<Song>,inQueue: Boolean=false): ListView {
        val songs=source.toList()
        val known=queue.map { it.key() }.toSet()
        return ListView(this).apply{
            dividerHeight=1
            isVerticalScrollBarEnabled=false
            adapter=object:BaseAdapter(){
                override fun getCount()=songs.size
                override fun getItem(i: Int)=songs[i]
                override fun getItemId(i: Int)=i.toLong()
                override fun getView(i: Int,v: View?,parent: ViewGroup): View{
                    if(v!=null && v.tag==i)return v
                    val s=songs[i]
                    val live=track?.key()==s.key()
                    val line=row()
                    line.tag=i
                    line.layoutParams=AbsListView.LayoutParams(full,u(69))
                    if(live)line.add(glyph(Art.sx_equal,"当前歌曲",19,ink),u(39))
                    else line.add(text("${i+1}",14,soft,false,true),u(39))
                    line.add(photo(s.thumb),u(49),u(49))
                    line.space(14)
                    line.add(col().apply {
                        val isCached=AudioCache.has(this@MainActivity,s)
                        if(isCached){
                            add(row().apply{
                                add(text(s.title,17,if(live)ink else paper,true),0,full,1f)
                                space(6)
                                add(text("已缓存",11,ink,true,true).apply{
                                    pad(6,1)
                                    background=box(glass,6)
                                },wrap,u(20))
                            },full,u(25))
                        }else{
                            add(text(s.title,17,if(live)ink else paper,true),full,u(25))
                        }
                        add(text(s.artist,14,soft),full,u(22))
                    },0,full,1f)
                    line.tap {
                        when {
                            inQueue -> {drawer=false;play(i)}
                            bulk -> {if(!selected.add(s.key()))selected.remove(s.key());draw()}
                            picker!=null -> addTo(picker!!,listOf(s))
                            loading&&detail!=null -> message("歌单仍在加载，稍后即可播放")
                            filter.isNotBlank() && detail!=null -> {
                                val original=detail!!.songs
                                replace(original,original.indexOfFirst{it.key()==s.key()})
                            }
                            else -> replace(songs,i)
                        }
                    }
                    if(inQueue){
                        line.add(glyph(Art.sx_more,"调整顺序",19){queueActions(i)},u(42))
                        line.add(glyph(Art.sx_x,"移出队列",21){remove(i)},u(44))
                    }
                    else if(bulk){
                        val checked=selected.contains(s.key())
                        line.add(glyph(if(checked)Art.sx_check else Art.sx_plus,"选择",24,if(checked)ink else soft),u(54))
                    }else{
                        if(!square)line.add(text(s.album,15,soft),u(150))
                        if(!narrow)line.add(text(if(s.duration>0)timeLabel(s.duration) else "—",14,soft,false,true),u(82))
                        val target=picker
                        if(target!=null){
                            val exists=target.songs.any{it.key()==s.key()}
                            line.add(glyph(if(exists)Art.sx_check else Art.sx_plus,"添加到歌单",23,if(exists)ink else paper){addTo(target,listOf(s))},u(58))
                        } else {
                            line.add(like(s),u(56))
                            val exists=s.key() in known
                            line.add(glyph(if(exists)Art.sx_check else Art.sx_plus,if(exists)"已在队列" else "加入队列",23){append(listOf(s))},u(56))
                            line.add(glyph(Art.sx_more,"更多操作"){actions(s)},u(56))
                        }
                    }
                    return line
                }
            }
            if(inQueue){
                setOnItemLongClickListener { _,view,position,_ ->
                    val data=android.content.ClipData.newPlainText("queue-index",position.toString())
                    @Suppress("DEPRECATION")
                    view.startDrag(data,View.DragShadowBuilder(view),null,0)
                    true
                }
                setOnDragListener{target,event->
                    when(event.action){
                        android.view.DragEvent.ACTION_DRAG_STARTED->true
                        android.view.DragEvent.ACTION_DRAG_ENTERED->{target.alpha=.82f;true}
                        android.view.DragEvent.ACTION_DRAG_EXITED->{target.alpha=1f;true}
                        android.view.DragEvent.ACTION_DROP->{
                            target.alpha=1f
                            val from=event.clipData.getItemAt(0).text.toString().toIntOrNull()?:return@setOnDragListener false
                            val to=(target as? ListView)?.pointToPosition(event.x.toInt(),event.y.toInt())?:from
                            if(from in queue.indices&&to in queue.indices&&from!=to){
                                val playingKey=track?.key()
                                val moved=queue.removeAt(from);queue.add(to.coerceIn(0,queue.size),moved)
                                lib.index=queue.indexOfFirst{it.key()==playingKey}.coerceAtLeast(0)
                                lib.saveQueue();drawer=true;draw();message("播放顺序已更新")
                            }
                            true
                        }
                        android.view.DragEvent.ACTION_DRAG_ENDED->{target.alpha=1f;true}
                        else->true
                    }
                }
            }
        }
    }
    private fun showQueue(index: Int){
        val layer=FrameLayout(this).apply{
            setBackgroundColor(0xAA090718.toInt())
            setOnClickListener { drawer=false;draw() }
        }
        val menu=col().apply {
            background=if(day)box(surface,16)else GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(0xFF342939.toInt(),0xFF1C1B2B.toInt()))
            pad(17,12)
            isClickable=true
            add(row().apply{
                add(text("播放队列  ·  ${queue.size} 首",20,paper,true),0,full,1f)
                if(queue.isNotEmpty())add(pill("清空"){ confirm("清空队列并停止播放？","清空"){clearQueue()} },wrap,u(40))
                add(glyph(Art.sx_x,"关闭队列"){drawer=false;draw()},u(50))
            },full,u(60))
            panel=songList(queue,true)
            if(queue.isEmpty())empty(this,"队列为空") else add(panel!!,full,0,1f)
        }
        layer.put(menu,minOf(stage.width,u(460)),full,Gravity.END)
        stage.put(layer)
        panel?.setSelection(index)
    }


    private fun dialog(title: String,build: LinearLayout.(android.app.Dialog)->Unit){
        val d=android.app.Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val sheet=col().apply {
            pad(24,16)
            background=if(day)box(surface,16)else GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(0xFF372A3B.toInt(),0xFF1F1D2C.toInt())).apply{cornerRadius=u(20).toFloat()}
            add(row().apply{
                add(text(title,21,paper,true),0,full,1f)
                add(glyph(Art.sx_x,"关闭"){d.dismiss()},u(44))
            },full,u(52))
            space(10)
            build(d)
        }
        d.setContentView(sheet)
        d.window?.apply{
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(.65f)
            decorView.systemUiVisibility=this@MainActivity.window.decorView.systemUiVisibility
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
        }
        d.show()
        d.window?.setLayout(minOf(stage.width-u(16),u(454)),wrap)
    }
    internal fun menu(title: String,items: List<Pair<String,()->Unit>>){
        dialog(title){d->
            val options=col()
            items.forEach { (label,action)->
                options.add(text(label,17).apply{pad(9);tap{d.dismiss();action()}},full,u(50))
            }
            add(ScrollView(this@MainActivity).apply{addView(options,full,wrap)},full,minOf(u(50*items.size),h(510)))
        }
    }
    internal fun confirm(title: String,action: String,yes: ()->Unit){
        dialog(title){d->
            add(row().apply{
                add(pill("取消"){d.dismiss()},0,full,1f);space(14)
                add(pill(action,true){d.dismiss();yes()},0,full,1f)
            },full,u(47))
        }
    }
    private fun nameDialog(mix: Library.Mix?=null,songs: List<Song> = emptyList()){
        dialog(if(mix==null)"新建本地歌单" else "重命名歌单"){d->
            val input=field("输入歌单名称",mix?.name.orEmpty())
            input.filters=arrayOf(android.text.InputFilter.LengthFilter(18))
            input.imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_DONE or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            fun commit(){
                val name=input.text.toString().trim()
                if(name.isEmpty())return message("请输入歌单名称")
                if(lib.lists.any{it!==mix && it.name==name})return message("已有同名歌单")
                d.dismiss()
                val oldName=mix?.name
                val target=mix?:Library.Mix(name).also{lib.lists.add(lib.lists.count{m->m.pinned},it)}
                target.name=name
                if(oldName!=null && oldName!=name){
                    val fIdx=lib.favorites.indexOfFirst{it.id=="local:$oldName"}
                    if(fIdx>=0)lib.favorites[fIdx]=lib.favorites[fIdx].copy(id="local:$name",title=name)
                    for(k in catalogRows.indices){
                        if(catalogRows[k].id=="local:$oldName")catalogRows[k]=catalogRows[k].copy(id="local:$name",title=name)
                    }
                }
                if(songs.isNotEmpty())addTo(target,songs)
                else {lib.saveLists();go(Page.MINE,target)}
            }
            input.setOnEditorActionListener { _,_,e->if(e==null||e.action==KeyEvent.ACTION_DOWN)commit();true }
            add(input,full,u(49))
            add(text("仅保存在本机",14,soft),full,u(41))
            add(row().apply{
                add(pill("取消"){d.dismiss()},0,full,1f);space(16)
                add(pill(if(mix==null)"创建" else "保存",true){commit()},0,full,1f)
            },full,u(47))
        }
    }
    private fun mixMenu(mix:Library.Mix){
        val items=mutableListOf<Pair<String,()->Unit>>()
        if(mix in lib.lists){
            items.add("添加歌曲" to {go(Page.SEARCH,adding=mix)})
            items.add("管理歌单 · 排序 / 重命名" to {manage(mix)})
        }
        if(mix.songs.isNotEmpty()){
            if(mix===detail)items.add("批量选择" to {bulk=true;selected.clear();draw()})
            val scope=if(detailLabel.isBlank())"全部" else "已载入曲目"
            items.add("${scope}加入队列" to {append(mix.songs)})
            items.add("${scope}加入本地歌单" to {choose(mix.songs)})
            if(mix===lib.recent)items.add("清空最近播放" to {
                confirm("清空全部播放历史？","清空"){mix.songs.clear();lib.saveRecent();draw()}
            })
        }
        if(items.isEmpty())message("暂无可用操作")else menu(mix.name,items)
    }
    private fun batchMenu(mix:Library.Mix){
        val songs=mix.songs.filter{it.key() in selected}
        if(songs.isEmpty())return message("请先选择歌曲")
        fun finishSelection(){bulk=false;selected.clear();draw()}
        val items=mutableListOf<Pair<String,()->Unit>>(
            "加入本地歌单" to {finishSelection();choose(songs)},
            "加入播放队列" to {finishSelection();append(songs)},
            "取消全选" to {selected.clear();draw()}
        )
        if(mix in lib.lists || mix===lib.likes || mix===lib.recent){
            items.add("移除所选" to {
                confirm("从「${mix.name}」移除 ${songs.size} 首？","移除"){
                    mix.songs.removeAll(songs.toSet())
                    if(mix===lib.recent)lib.saveRecent()else lib.saveLists()
                    finishSelection()
                }
            })
        }
        if(mix in lib.lists&&lib.lists.size>1){
            items.add("移动到其他歌单" to {
                menu("选择目标歌单",lib.lists.filterNot{it===mix}.map{target->
                    target.name to {
                        val known=target.songs.map{it.key()}.toHashSet()
                        target.songs.addAll(songs.filter{known.add(it.key())})
                        mix.songs.removeAll(songs.toSet())
                        lib.saveLists();finishSelection()
                    }
                })
            })
        }
        menu("已选 ${songs.size} 首",items)
    }
    private fun manage(mix:Library.Mix){
        val i=lib.lists.indexOf(mix)
        if(i<0)return
        fun move(to:Int){
            lib.lists.remove(mix);lib.lists.add(to,mix)
            lib.saveLists();draw();message("已更新歌单顺序")
        }
        val items=mutableListOf<Pair<String,()->Unit>>(
            (if(mix.pinned)"取消置顶" else "置顶歌单") to {
                mix.pinned=!mix.pinned
                move(if(mix.pinned)0 else lib.lists.count{it.pinned})
            })
        if(lib.lists.getOrNull(i-1)?.pinned==mix.pinned)items.add("上移" to {move(i-1)})
        if(lib.lists.getOrNull(i+1)?.pinned==mix.pinned)items.add("下移" to {move(i+1)})
        items.add("重命名" to {nameDialog(mix)})
        items.add("删除歌单" to {
            confirm("删除「${mix.name}」？","删除"){
                lib.lists.remove(mix);lib.saveLists();go(Page.MINE)
            }
        })
        menu(mix.name,items)
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(resultCode!=RESULT_OK||requestCode !in 61..62)return
        val uri=data?.data?:return
        val snapshot=if(requestCode==61)lib.backup() else null
        Sources.POOL.execute{
            val result=runCatching{
                if(snapshot!=null){
                    requireNotNull(contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use{it.write(snapshot)}
                    null
                }else{
                    val text=requireNotNull(contentResolver.openInputStream(uri)).bufferedReader().use{reader->
                        val buffer=CharArray(4096)
                        buildString{
                            while(true){
                                val n=reader.read(buffer)
                                if(n<0)break
                                require(length+n<=16*1024*1024)
                                append(buffer,0,n)
                            }
                        }
                    }
                    lib.parseBackup(text)
                }
            }
            ui.post{
                if(isDestroyed)return@post
                result.onSuccess{backup->
                    if(backup==null)message("歌单与收藏已导出")
                    else confirm("合并 ${backup.lists.size} 个歌单、${backup.likes.size} 首喜欢和 ${backup.saved.size} 个收藏？","合并"){
                        lib.merge(backup);go(Page.MINE);message("已合并，同名歌单按歌曲去重")
                    }
                }.onFailure{message(if(snapshot==null)"文件无效或不可读取，原数据未修改" else "导出失败，请检查存储空间")}
            }
        }
    }
    private fun actions(s: Song){
        val actions=mutableListOf<Pair<String,()->Unit>>(
            "加入本地歌单" to {choose(listOf(s))},
            "下一首播放" to {
                val active=track
                if(active==null)replace(listOf(s),0)
                else if(active.key()==s.key())message("已是当前歌曲")
                else {
                    queue.removeAll {it.key()==s.key()}
                    lib.index=queue.indexOf(active)
                    queue.add(lib.index+1,s)
                    nextKey=s.key();lib.saveQueue();draw();message("已设为下一首")
                }
            })
        val mix=detail
        if(mix===lib.recent)actions.add("从历史移除" to {
            lib.recent.songs.removeAll{it.key()==s.key()};lib.saveRecent();draw()
        })
        if(mix!=null && mix in lib.lists)actions.add("从歌单移除" to {
            mix.songs.removeAll {it.key()==s.key()};lib.saveLists();draw()
        })
        if(AudioCache.has(this,s))actions.add("从缓存删除" to {
            if(AudioCache.remove(this,s)){
                if(mix!=null && mix.name=="已缓存歌曲" && mix !in lib.lists)mix.songs.removeAll{it.key()==s.key()}
                draw();message("已删除本地缓存")
            }
        })
        menu(s.title,actions)
    }
    private fun choose(songs: List<Song>){
        val snapshot=songs.toList()
        val choices=mutableListOf<Pair<String,()->Unit>>("＋  新建歌单" to {nameDialog(songs=snapshot)})
        for(mix in lib.lists)choices.add("${mix.name}    ·    ${mix.songs.size} 首" to {addTo(mix,snapshot)})
        menu("加入本地歌单",choices)
    }
    private fun addTo(mix: Library.Mix,songs: List<Song>){
        val known=mix.songs.map {it.key()}.toHashSet()
        val fresh=songs.filter {known.add(it.key())}
        if(fresh.isEmpty())return message("歌曲已在歌单中")
        mix.songs.addAll(fresh)
        lib.saveLists();draw()
        message("已添加 ${fresh.size} 首到「${mix.name}」")
    }
    private fun replace(songs: List<Song>,index: Int){
        if(index !in songs.indices)return
        val copy=songs.distinctBy {it.key()}
        val key=songs[index].key()
        nextKey=null
        if(track?.key()!=key){restoreMs=0;resumeApplied=false}
        queue.clear();queue.addAll(copy)
        lib.index=copy.indexOfFirst {it.key()==key}
        lib.saveQueue()
        play(lib.index)
    }
    private fun append(songs: List<Song>){
        if(queue.isEmpty())return replace(songs,0)
        val known=queue.map {it.key()}.toHashSet()
        val fresh=songs.filter {known.add(it.key())}
        if(fresh.isEmpty())return message("已在播放队列中")
        queue.addAll(fresh);lib.saveQueue();draw();message("已加入 ${fresh.size} 首到队列")
    }
    private fun queueActions(index:Int){
        if(index !in queue.indices)return
        menu("调整播放顺序",listOf(
            "移到队首" to {moveQueue(index,0)},
            "上移一首" to {moveQueue(index,index-1)},
            "下移一首" to {moveQueue(index,index+1)},
            "移到队尾" to {moveQueue(index,queue.lastIndex)}
        ))
    }
    private fun moveQueue(from:Int,destination:Int){
        if(from !in queue.indices)return
        val target=destination.coerceIn(0,queue.lastIndex)
        if(from==target)return
        val currentKey=track?.key()
        val song=queue.removeAt(from)
        queue.add(target.coerceIn(0,queue.size),song)
        lib.index=queue.indexOfFirst{it.key()==currentKey}.coerceAtLeast(0)
        lib.saveQueue();drawer=true;draw();message("播放顺序已更新")
    }
    private fun remove(index: Int){
        val current=lib.index
        if(index==current){restoreMs=0;resumeApplied=false}
        queue.removeAt(index)
        if(queue.isEmpty())return clearQueue()
        if(index<current)lib.index--
        if(index==current)lib.index=index%queue.size
        lib.saveQueue()
        if(index==current)play(lib.index) else draw()
    }
    private fun resetPlayer(){
        ++playSeq
        ++sourceScanGen
        sourceScanBusy=false
        pending=null
        loadingSong=false
        lyric=null
        lyricsPending=false
        playHint=""
        ignoreNextState=true
        service?.stop()
        ignoreNextState=false
    }
    private fun clearQueue(){
        expanded=false;fullLyrics=false;driving=false;drawer=false
        instantToken++;choosing=""
        nextKey=null
        queue.clear();lib.index=0;lib.saveQueue()
        resetPlayer();draw()
    }
    private fun toggle(){
        instantToken++;choosing=""
        when{
            track==null -> go(Page.DISCOVER)
            loadingSong -> {resetPlayer();draw()}
            service?.isPrepared()==true -> service?.toggle()
            else -> play(lib.index)
        }
    }
    private fun skip(delta: Int,auto: Boolean=false,failed: Boolean=false){
        if(queue.isEmpty())return message("播放队列为空")
        val planned=queue.indexOfFirst{it.key()==nextKey}
        if(delta>0 && planned>=0 && !failed)return play(planned)
        val step=when{
            !failed && auto && lib.mode==1 -> 0
            !failed && lib.mode==2 && queue.size>1 -> (1 until queue.size).random()
            else ->delta
        }
        play((lib.index+step+queue.size)%queue.size,failed)
    }
    private fun play(index:Int,failed:Boolean=false,readyUrl:String?=null){
        instantToken++;choosing=""
        val s=queue.getOrNull(index)?:return
        nextKey=null
        if(!failed)failures=0
        if(Build.VERSION.SDK_INT>=33 && hasWindowFocus() && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !getPreferences(MODE_PRIVATE).getBoolean("asked",false)){
            getPreferences(MODE_PRIVATE).edit().putBoolean("asked",true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),1)
        }
        val oldKey=track?.key()
        if(oldKey!=s.key()){
            restoreMs=0;resumeApplied=false
            playingSong=s;playingResolver=sourceLabel(s.source);playingCandidates=emptyList();sourceScanBusy=false
        }
        lib.index=index
        lib.settings()
        resetPlayer()
        val token=playSeq
        val localUrl=readyUrl ?: AudioCache.find(this,s,touch=true)?.absolutePath ?: s.resolvedUrl.takeIf{it.startsWith("/")}
        if(localUrl!=null){start(s,localUrl,token);draw();return}
        if(!NetworkUtil.isOnline(this)){
            playHint="当前离线 · 仅可播放已缓存歌曲"
            loadingSong=false
            draw()
            message("当前无网络，请连接网络或选择已缓存歌曲")
            return
        }
        playHint="正在加载…"
        // 缓冲/取链期间立即抢占音频焦点，暂停左侧 QQ 音乐等其他音源
        service?.acquireFocusForLoading()
        loadingSong=true
        draw()
        Sources.POOL.execute {
            val r=runCatching {resolve(s)}.getOrNull()
            ui.post {
                if(token!=playSeq || isDestroyed)return@post
                if(r!=null && r.ok){
                    playingSong=r.song ?: s
                    playingResolver=r.resolver
                    if(r.candidates.isNotEmpty())playingCandidates=r.candidates.toList()
                    start(s,r.url,token)
                }
                else {
                    loadingSong=false;playHint="无法播放，点击重试";draw()
                    val choices=r?.alternatives.orEmpty().filter {it.resolvedUrl.isNotBlank()}
                    if(choices.isEmpty()&&options.getBoolean("skip",true)&&failures+1<minOf(queue.size,3))onError("无法播放")
                    else if(choices.isEmpty() || !hasWindowFocus())message("暂时无法播放，请重试或切换歌曲")
                    else menu("可改播其他版本",choices.map { alt->
                        "${alt.title} · ${alt.artist}" to {
                            if(token==playSeq){
                                queue[lib.index]=alt;lib.saveQueue()
                                start(alt,alt.resolvedUrl,token)
                            }
                        }
                    })
                }
            }
        }
    }
    private fun start(s: Song,url: String,token: Int){
        loadingSong=true
        playHint="缓冲中…"
        val svc=service
        if(svc==null)pending=url to s else svc.playUrl(url,s)
        loadLyrics(s,token)
    }
    private fun loadLyrics(s: Song,token: Int){
        lyricsPending=true;lastLine=-2
        Sources.POOL.execute {
            val disk=LyricCache.get(applicationContext,s.title,s.artist)
            if(disk!=null){
                ui.post{if(token==playSeq && !isDestroyed){lyricsPending=false;lyric=disk;lastLine=-2;if(fullLyrics)draw()else updateProgress()}}
                return@execute
            }
            if(!NetworkUtil.isOnline(applicationContext)){
                ui.post{if(token==playSeq && !isDestroyed){lyricsPending=false;lyric=null;lastLine=-2;if(fullLyrics)draw()else updateProgress()}}
                return@execute
            }
            val data=runCatching {Sources.fetchLyrics(s.title,s.artist)}.getOrNull()
            if(data!=null)LyricCache.put(applicationContext,s.title,s.artist,data)
            ui.post { if(token==playSeq && !isDestroyed){lyricsPending=false;lyric=data;lastLine=-2;if(fullLyrics)draw()else updateProgress()} }
        }
    }
    private fun expandedLyrics(){
        if(track==null)return message("请先选择歌曲")
        expanded=true;driving=false;fullLyrics=true;draw()
    }
    private fun lyricsPage(body:LinearLayout){
        body.add(text(track?.title.orEmpty(),20,paper,true,true),full,u(40))
        val ly=lyric
        if(ly==null||ly.lines.isEmpty())return empty(body,if(lyricsPending)"歌词加载中…" else "暂无歌词")
        val list=ListView(this).apply{
            divider=null;dividerHeight=0
            adapter=object:BaseAdapter(){
                override fun getCount()=ly.lines.size
                override fun getItem(i:Int)=ly.lines[i]
                override fun getItemId(i:Int)=i.toLong()
                override fun getView(i:Int,v:View?,parent:ViewGroup):View{
                    val active=ly.synced&&i==currentLyric
                    return text(ly.lines[i],if(active)23 else 18,if(active)ink else paper,active,true).apply{
                        isSingleLine=false;maxLines=3;pad(5,12);minHeight=u(58)
                    }
                }
            }
            setOnItemClickListener{_,_,i,_->if(ly.synced)service?.seekTo(ly.times[i][0].toInt())}
        }
        lyricsList=list
        body.add(list,full,0,1f)
    }
    private fun updateProgress(){
        syncVolume()
        val runningPosition=service?.getPosition()?:0
        val pos=if(service?.isPrepared()==true)runningPosition else restoreMs
        val dur=service?.getDuration()?.takeIf{it>0}?:((track?.duration?:0)*1000)
        if(progress?.tag==null){
            progress?.progress=if(dur>0)(pos*1000L/dur).toInt() else 0
            elapsed?.text=timeLabel(pos/1000)
        }
        if(dur>0)duration?.text=timeLabel(dur/1000)
        miniTime?.text=if(dur>0)"${timeLabel(pos/1000)} / ${timeLabel(dur/1000)}" else timeLabel(pos/1000)
        progress?.isEnabled=dur>0
        if(service?.isPlaying()==true && android.os.SystemClock.elapsedRealtime()-lastSave>=5000){
            lastSave=android.os.SystemClock.elapsedRealtime()
            val song=track
            if(song!=null){resumeKey=song.key();restoreMs=pos;lib.position(song.key(),pos,lastLine,lib.mode)}
        }
        if(lyricViews.isEmpty()&&lyricsList==null)return
        val ly=lyric
        val at=if(ly!=null && ly.synced)maxOf(0,ly.lineAt(pos.toLong())) else 0
        if(lastLine==at)return
        lastLine=at
        lyricsList?.let{list->
            currentLyric=at
            (list.adapter as? BaseAdapter)?.notifyDataSetChanged()
            if(ly?.synced==true)list.post{list.setSelectionFromTop(at,maxOf(0,list.height/2-u(29)))}
        }
        lyricViews.forEachIndexed { index,v->
            val i=if(lyricViews.size==1)1 else index
            v.text=when{
                ly==null || ly.lines.isEmpty() -> if(i!=1)"" else when{
                    loadingSong -> "正在准备播放…"
                    service?.isPrepared()!=true -> "轻触播放，继续上次的旅程"
                    lyricsPending -> "歌词加载中…"
                    else -> "暂无歌词"
                }
                else -> ly.lines.getOrNull(at+i-1).orEmpty()
            }
        }
    }
    private val ticker=object: Runnable{
        override fun run(){
            updateProgress()
            ui.postDelayed(this,if(service?.isPlaying()==true)350 else 850)
        }
    }
    override fun onPlayState(playing: Boolean){
        if(!ignoreNextState){if(!playing)persistPosition();draw()}
    }
    override fun onPrepared(durationMs: Int){
        loadingSong=false;playHint="";failures=0
        val song=track
        if(song!=null && song.key()==resumeKey && restoreMs>7000 && !resumeApplied){
            service?.seekTo(restoreMs.coerceAtMost((durationMs-1500).coerceAtLeast(0)))
            resumeApplied=true
        }
        song?.let {
            lib.remember(it)
            resumeKey=it.key()
            restoreMs=service?.getPosition()?:0
            persistPosition()
        }
        scheduleNextPrefetch(playSeq)
        draw()
    }
    private fun scheduleNextPrefetch(token: Int){
        ui.postDelayed({
            if(token!=playSeq || isDestroyed || service?.isPlaying()!=true || queue.size<=1)return@postDelayed
            val planned=queue.indexOfFirst{it.key()==nextKey}
            val nextIdx=if(planned>=0)planned else (lib.index+1)%queue.size
            val nextSong=queue.getOrNull(nextIdx)?:return@postDelayed
            if(!AudioCache.has(this,nextSong) && Sources.peekCachedUrl(nextSong)==null){
                Sources.POOL.execute{runCatching{Sources.fastResolve(nextSong)}}
            }
        },3500)
    }
    override fun onCompletion(){skip(1,true)}
    override fun onSkipNext(){skip(1)}
    override fun onSkipPrev(){skip(-1)}
    override fun onError(message: String){
        loadingSong=false;playHint="播放失败";draw()
        val token=playSeq
        if(options.getBoolean("skip",true)&&++failures<minOf(queue.size,3))ui.postDelayed({if(token==playSeq)skip(1,failed=true)},700)
        else message("无法播放，请换一首试试")
    }
}

