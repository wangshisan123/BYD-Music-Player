package com.cheji.music

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Store only song metadata. A playable URL may expire and must never be persisted. */
class Library(context: Context) {
    class Mix(var name: String, val songs: MutableList<Song> = mutableListOf(), val origin: Entry?=null,var pinned:Boolean=false)
    private val prefs = context.getSharedPreferences("library_v1", Context.MODE_PRIVATE)
    private fun encode(songs: List<Song>, allowLocalPath: Boolean = false) = JSONArray().apply {
        for (s in songs) {
            val row = mutableListOf<Any>(s.source,s.id,s.title,s.artist,s.album,s.thumb,s.duration,s.mediaMid,s.pin)
            if (allowLocalPath && s.resolvedUrl.startsWith("/")) row.add(s.resolvedUrl)
            put(JSONArray(row))
        }
    }
    private fun decode(data: JSONArray?) = mutableListOf<Song>().apply {
        if (data != null) for (i in 0 until data.length()) {
            val a = data.optJSONArray(i) ?: continue
            if (a.optString(1).isBlank()) continue
            add(Song(a.optString(0),a.optString(1),a.optString(2),a.optString(3),a.optString(4),a.optString(5),a.optInt(6)).apply {
                mediaMid = a.optString(7)
                pin = a.optBoolean(8)
                val localPath = a.optString(9)
                if (localPath.startsWith("/")) resolvedUrl = localPath
            })
        }
    }
    private fun read(key: String) = runCatching { JSONArray(prefs.getString(key,"[]")) }.getOrDefault(JSONArray())
    val keywords=mutableListOf<String>()
    val favorites=mutableListOf<Entry>()
    init {
        val history=read("keywords")
        for(i in 0 until history.length())keywords.add(history.optString(i))
        val entries=read("favorites")
        for(i in 0 until entries.length())runCatching{Entry.saved(entries.getJSONArray(i))}.getOrNull()?.let(favorites::add)
    }
    fun history(term:String?=null,remove:Boolean=false){
        if(term==null)keywords.clear() else {
            keywords.removeAll{it.equals(term,true)}
            if(!remove)keywords.add(0,term)
            while(keywords.size>20)keywords.removeAt(keywords.lastIndex)
        }
        prefs.edit().putString("keywords",JSONArray(keywords).toString()).apply()
    }
    fun favorite(entry:Entry){
        if(!favorites.removeAll{it.kind==entry.kind&&it.id==entry.id})favorites.add(0,entry)
        prefs.edit().putString("favorites",JSONArray(favorites.map{it.json()}).toString()).apply()
    }
    val likes = Mix("我喜欢",decode(read("likes")))
    val recent = Mix("最近播放",decode(read("recent")))
    val lists = mutableListOf<Mix>()
    val queue = decode(read("queue"))
    var index = prefs.getInt("index",0).coerceIn(0,maxOf(queue.lastIndex,0))
    var mode = prefs.getInt("mode",0).coerceIn(0,2)
    var lyrics = prefs.getBoolean("lyrics",true)
    data class Position(val songKey:String,val ms:Int,val lyric:Int,val mode:Int)
    fun position(key:String?=null,ms:Int=0,line:Int=0,mode:Int=0,sync:Boolean=false):Position {
        if(key!=null) {
            val ed=prefs.edit().putString("resume_key",key).putInt("resume_ms",ms).putInt("resume_line",line).putInt("mode",mode)
            if(sync) ed.commit() else ed.apply()
        }
        return Position(prefs.getString("resume_key","").orEmpty(),prefs.getInt("resume_ms",0),prefs.getInt("resume_line",0),prefs.getInt("mode",0))
    }
    init {
        val data = read("lists")
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            lists.add(Mix(item.optString("name"),decode(item.optJSONArray("songs")),pinned=item.optBoolean("pinned")))
        }
    }
    fun settings() { prefs.edit().putInt("index",index).putInt("mode",mode).putBoolean("lyrics",lyrics).commit() }
    fun saveQueue() { prefs.edit().putString("queue",encode(queue, true).toString()).putInt("index",index).commit() }
    fun saveLists() {
        val data = listsJson()
        prefs.edit().putString("lists",data.toString()).putString("likes",encode(likes.songs).toString())
            .putString("favorites",JSONArray(favorites.map{it.json()}).toString()).commit()
    }
    fun remember(s: Song) {
        recent.songs.removeAll { it.key()==s.key() }
        recent.songs.add(0,s)
        while(recent.songs.size>100) recent.songs.removeAt(recent.songs.lastIndex)
        saveRecent()
    }
    fun saveRecent(){
        prefs.edit().putString("recent",encode(recent.songs).toString()).apply()
    }
    private fun listsJson()=JSONArray().apply{
        lists.forEach{mix->
            put(JSONObject().put("name",mix.name).put("pinned",mix.pinned).put("songs",encode(mix.songs)))
        }
    }
    fun backup()=JSONObject().put("format","suixing.library.v1").put("lists",listsJson())
        .put("likes",encode(likes.songs)).put("favorites",JSONArray(favorites.map{it.json()})).toString()
    data class Backup(val lists:List<Mix>,val likes:List<Song>,val saved:List<Entry>)
    fun parseBackup(text:String):Backup{
        val root=JSONObject(text)
        require(root.getString("format")=="suixing.library.v1")
        fun checked(raw:JSONArray):List<Song>{
            val songs=decode(raw)
            require(songs.size==raw.length())
            songs.forEach{require(it.title.isNotBlank()&&it.source.isNotBlank()&&it.duration>=0)}
            return songs.distinctBy{it.key()}
        }
        val groups=root.getJSONArray("lists")
        val incoming=(0 until groups.length()).map{i->
            val obj=groups.getJSONObject(i)
            val name=obj.getString("name").trim()
            require(name.isNotBlank()&&name.length<=128)
            Mix(name,checked(obj.getJSONArray("songs")).toMutableList(),pinned=obj.optBoolean("pinned"))
        }
        val saved=root.getJSONArray("favorites")
        val entries=(0 until saved.length()).map{i->
            Entry.saved(saved.getJSONArray(i)).also{e->
                require(e.title.isNotBlank()&&(e.id.matches(Regex("(tx|wy|soda|kg|kw):[0-9]+"))||e.id.startsWith("local:")))
            }
        }
        return Backup(incoming,checked(root.getJSONArray("likes")),entries)
    }
    fun merge(backup:Backup){
        fun add(target:MutableList<Song>,input:List<Song>){
            val known=target.map{it.key()}.toHashSet()
            target.addAll(input.filter{known.add(it.key())})
        }
        add(likes.songs,backup.likes)
        val byName=lists.associateBy{it.name}.toMutableMap()
        for(mix in backup.lists){
            val target=byName.getOrPut(mix.name){Mix(mix.name,pinned=mix.pinned).also{lists.add(it)}}
            add(target.songs,mix.songs)
        }
        lists.sortByDescending{it.pinned}
        val ids=favorites.map{it.kind to it.id}.toHashSet()
        favorites.addAll(backup.saved.filter{ids.add(it.kind to it.id)})
        prefs.edit().putString("favorites",JSONArray(favorites.map{it.json()}).toString())
            .putString("lists",listsJson().toString()).putString("likes",encode(likes.songs).toString()).apply()
    }
    fun liked(s: Song) = likes.songs.any { it.key()==s.key() }
    fun toggle(s: Song) {
        if (!likes.songs.removeAll { it.key()==s.key() }) likes.songs.add(0,s)
        saveLists()
    }
}
