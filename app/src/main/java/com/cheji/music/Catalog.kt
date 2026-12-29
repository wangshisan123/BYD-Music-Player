package com.cheji.music

import org.json.JSONArray

enum class Category(val title:String,val type:Int,val field:String) {
 SONG("单曲",1,"song"), LIST("歌单",1000,"playlist"), ARTIST("歌手",100,"artist"), ALBUM("专辑",10,"album")
}
data class Entry(val kind:Category,val id:String,val title:String,val image:String,val subtitle:String) {
 fun json()=JSONArray(listOf(kind.name,id,title,image,subtitle))
 companion object { fun saved(a:JSONArray)=if(a.length()>=5)Entry(Category.valueOf(a.getString(0)),a.getString(1),a.getString(2),a.getString(3),a.getString(4)) else Entry(Category.LIST,a.getString(0),a.getString(1),a.getString(2),a.getString(3)) }
}
object Catalog {
 private const val ROOT="https://music.163.com/"
 data class Batch(val entries:List<Entry>,val next:Int,val more:Boolean)
 private fun get(path:String):org.json.JSONObject { val data=Sources.parseJsonObject(Http.getText(ROOT+"api/"+path,ROOT,7500)) ?: error("empty response");check(data.optInt("code")==200);return data }
 fun search(kind:Category,term:String,offset:Int):Batch {
  val size=20
  val result=get("cloudsearch/pc?s="+Http.enc(term)+"&type="+kind.type+"&limit="+size+"&offset="+offset).optJSONObject("result")?:return Batch(emptyList(),offset,false)
  val raw=result.optJSONArray(kind.field+"s")?:JSONArray()
  val rows=(0 until raw.length()).mapNotNull { i ->
   val x=raw.optJSONObject(i)?:return@mapNotNull null
   val id=x.optString("id").toLongOrNull()?:return@mapNotNull null
   val name=Sources.cleanText(x.optString("name")).takeIf{it.isNotBlank()}?:return@mapNotNull null
   val image=x.optString("coverImgUrl",x.optString("picUrl",x.optString("blurPicUrl"))).replace("http://","https://")
   val subtitle=when(kind){Category.LIST->x.optInt("trackCount").toString()+" 首 · "+x.optJSONObject("creator")?.optString("nickname").orEmpty();Category.ARTIST->x.optInt("albumSize").toString()+" 张专辑";else->x.optJSONObject("artist")?.optString("name").orEmpty()}
   Entry(kind,"wy:$id",name,image,subtitle)
  }
  val next=offset+raw.length()
  val total=result.optInt(kind.field+"Count",-1)
  return Batch(rows,next,raw.length()>0&&(if(total<0)raw.length()==size else next<total))
 }
 private fun songs(raw:JSONArray?):List<Song> {
  if(raw==null)return emptyList()
  return (0 until raw.length()).mapNotNull { i->
   val x=raw.optJSONObject(i)?:return@mapNotNull null
   val id=x.optString("id");val name=Sources.cleanText(x.optString("name"))
   if(id.isEmpty()||name.isEmpty())return@mapNotNull null
   val album=x.optJSONObject("al")?:x.optJSONObject("album")
   val artists=x.optJSONArray("ar")?:x.optJSONArray("artists")?:JSONArray()
   val singer=(0 until artists.length()).mapNotNull{artists.optJSONObject(it)?.optString("name")}.joinToString(" / ")
   Song("wy",id,name,singer,album?.optString("name"),album?.optString("picUrl")?.replace("http://","https://"),x.optInt("dt",x.optInt("duration"))/1000)
  }
 }
 fun songs(entry:Entry,limit:Int=500,progress:((List<Song>,Int)->Unit)?=null):List<Song>{
  val id=entry.id.substringAfter(':')
  val cap=limit.coerceIn(100,2000)
  if(entry.id.startsWith("tx:")){
   val out=mutableListOf<Song>()
   val known=hashSetOf<String>()
   var offset=0
   do{
    val page=Sources.getQqPlaylistDetail(id,offset,100,false)
    val fresh=page.songs.filter{known.add(it.key())}
    if(fresh.isEmpty()){
     check(!page.failed)
     break
    }
    out.addAll(fresh)
    offset+=page.consumed
    if(page.hasMore || page.total>out.size)progress?.invoke(out.toList(),maxOf(page.total,out.size))
    if(!page.hasMore || page.consumed==0)break
   }while(offset<cap)
   return out
  }
  val prefix=entry.id.substringBefore(':',"")
  if(prefix=="soda"||prefix=="kg"||prefix=="kw"){
   return PlaylistSources.detail(prefix,id,cap,progress)
  }
  return when(entry.kind){
   Category.ARTIST->songs(get("v1/artist/$id").optJSONArray("hotSongs"))
   Category.ALBUM->songs(get("v1/album/$id").optJSONArray("songs"))
   Category.LIST->{
    val data=get("v6/playlist/detail?id=$id&n=$cap").optJSONObject("playlist")?:return emptyList()
    val found=songs(data.optJSONArray("tracks")).associateBy{it.id}.toMutableMap()
    val ids=data.optJSONArray("trackIds")?:return found.values.toList()
    val order=(0 until minOf(cap,ids.length())).mapNotNull{ids.optJSONObject(it)?.optString("id")}
    val expected=maxOf(ids.length(),data.optInt("trackCount"))
    val missing=order.filterNot(found::containsKey)
    fun publish(){
     val ordered=order.mapNotNull(found::get)
     if(ordered.isNotEmpty()&&ordered.size<expected)progress?.invoke(ordered,expected)
    }
    publish()
    missing.chunked(100).forEach { group ->
     val query=Http.enc(group.joinToString(",","[","]"))
     runCatching{songs(get("song/detail?ids=$query").optJSONArray("songs"))}.getOrNull()?.forEach{found[it.id]=it}
     publish()
    }
    order.mapNotNull(found::get)
   }
   else->emptyList()
  }
 }
}

