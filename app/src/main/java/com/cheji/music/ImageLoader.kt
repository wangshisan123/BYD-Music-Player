package com.cheji.music

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/** Bounded memory and disk caches keep repeated car-catalog covers offline-friendly. */
object ImageLoader {
    private val workers=Executors.newFixedThreadPool(4)
    private val active=mutableMapOf<String,MutableList<WeakReference<ImageView>>>()
    private val cache=object:LruCache<String,Bitmap>(12*1024*1024){
        override fun sizeOf(key:String,value:Bitmap)=value.allocationByteCount
    }
    private fun file(context:android.content.Context,url:String):File{
        val hash=MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString(""){"%02x".format(it)}
        return File(File(context.cacheDir,"music-covers-v1").apply{mkdirs()},hash+".jpg")
    }
    fun getCached(url:String?):Bitmap?{
        val key=url?.trim().orEmpty()
        if(key.isEmpty())return null
        return cache.get(key)
    }
    /** 供 MediaSession / 通知栏异步获取专辑封面（复用同一内存+磁盘缓存）。 */
    fun loadBitmap(context:android.content.Context,url:String?,onLoaded:(Bitmap?)->Unit){
        val key=url?.trim().orEmpty()
        if(key.isEmpty()){onLoaded(null);return}
        cache.get(key)?.let{onLoaded(it);return}
        val appCtx=context.applicationContext
        workers.execute{
            val bitmap=runCatching{
                val target=file(appCtx,key)
                cache.get(key)?:decode(target)?:download(key,target)
            }.getOrNull()
            if(bitmap!=null)cache.put(key,bitmap)
            onLoaded(bitmap)
        }
    }
    fun load(view:ImageView,url:String?){
        val key=url?.trim().orEmpty();view.tag=key
        if(key.isEmpty()){view.setImageDrawable(null);return}
        cache.get(key)?.let{view.setImageBitmap(it);return}
        view.setImageDrawable(null)
        synchronized(active){
            val waiting=active.getOrPut(key){mutableListOf()}
            waiting.add(WeakReference(view))
            if(waiting.size>1)return
        }
        val appCtx=view.context.applicationContext
        workers.execute{
            val bitmap=runCatching{
                val target=file(appCtx,key)
                cache.get(key)?:decode(target)?:download(key,target)
            }.getOrNull()
            if(bitmap!=null)cache.put(key,bitmap)
            val waiting=synchronized(active){active.remove(key)}
            if(bitmap!=null)waiting?.forEach{ref->
                ref.get()?.let{target->target.post{if(target.tag==key)target.setImageBitmap(bitmap)}}
            }
        }
    }
    private fun decode(file:File):Bitmap?{
        if(!file.isFile)return null
        val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        BitmapFactory.decodeFile(file.path,bounds)
        if(bounds.outWidth<=0||bounds.outHeight<=0){file.delete();return null}
        val options=BitmapFactory.Options().apply{inSampleSize=1}
        while(maxOf(bounds.outWidth,bounds.outHeight)/options.inSampleSize>680)options.inSampleSize*=2
        return BitmapFactory.decodeFile(file.path,options)
    }
    private fun refererFor(url:String):String{
        val low=url.lowercase()
        return when{
            low.contains("hdslb.com")||low.contains("bilibili.com")->"https://www.bilibili.com/"
            low.contains("126.net")||low.contains("163.com")->"https://music.163.com/"
            low.contains("kugou.com")->"https://www.kugou.com/"
            low.contains("kuwo.cn")->"https://www.kuwo.cn/"
            low.contains("migu.cn")||low.contains("12530.com")->"https://music.migu.cn/"
            low.contains("douyinpic.com")||low.contains("qishui.com")->"https://www.qishui.com/"
            else->"https://y.qq.com/"
        }
    }
    private fun download(url:String,target:File):Bitmap?{
        val temp=File(target.parentFile,target.name+".tmp")
        var connection:HttpURLConnection?=null
        return try{
            connection=URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout=5000;connection.readTimeout=8000
            connection.setRequestProperty("User-Agent",Http.UA)
            connection.setRequestProperty("Referer",refererFor(url))
            val bytes=connection.inputStream.use{it.readBytes(4*1024*1024+1)}
            if(bytes.size>4*1024*1024)return null
            temp.writeBytes(bytes)
            val bitmap=decode(temp)?:return null
            if(!temp.renameTo(target)){temp.copyTo(target,true);temp.delete()}
            trim(target.parentFile?:return bitmap)
            bitmap
        }catch(_:Exception){null}finally{connection?.disconnect();temp.delete()}
    }
    private fun java.io.InputStream.readBytes(limit:Int):ByteArray{
        val out=java.io.ByteArrayOutputStream()
        val block=ByteArray(8192)
        while(true){
            val count=read(block)
            if(count<0)break
            out.write(block,0,count)
            if(out.size()>limit)break
        }
        return out.toByteArray()
    }
    fun clear(context:android.content.Context):Boolean{
        cache.evictAll()
        val dir=File(context.cacheDir,"music-covers-v1")
        return dir.listFiles()?.filter{it.extension in setOf("jpg","tmp")}?.map{it.delete()}?.all{it}?:true
    }
    private fun trim(dir:File){
        runCatching{
            val files=dir.listFiles()?.filter{it.isFile&&it.extension=="jpg"}?.sortedBy{it.lastModified()}.orEmpty()
            var total=files.sumOf{it.length()}
            for(f in files){
                if(total<=32L*1024*1024)break
                total-=f.length();f.delete()
            }
        }
    }
}
