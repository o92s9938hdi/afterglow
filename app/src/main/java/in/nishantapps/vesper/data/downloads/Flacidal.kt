package `in`.nishantapps.vesper.data.downloads

import android.content.Context
import android.net.Uri
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.nio.file.Files

internal fun tidalTrackId(raw:String):Long? = runCatching {
    val uri=URI(raw.trim())
    require(uri.scheme.equals("https",true) && uri.rawUserInfo==null && uri.port in listOf(-1,443))
    require(uri.host?.lowercase() in setOf("tidal.com","www.tidal.com","listen.tidal.com"))
    Regex("/(?:browse/)?(?:album/[0-9]+/)?track/([0-9]+)/?")
        .matchEntire(uri.rawPath)?.groupValues?.get(1)?.toLongOrNull()?.takeIf{it>0}
}.getOrNull()

// Matches lib/core/flac_ffi.dart at v0.8.0-beta.12. All returned strings are caller-owned.
internal interface FlacBindings:Library {
    fun interface Listener:Callback { fun invoke(json:Pointer?) }
    fun FlacSetEventCallback(listener:Listener)
    fun FlacInit(directory:String):Pointer?
    fun FlacCall(request:String):Pointer?
    fun FlacFree(value:Pointer)
}

internal data class TidalHit(val id:Long,val title:String,val artist:String,val seconds:Int) {
    val url get()="https://tidal.com/browse/track/$id"
}

internal fun tidalHits(response:JSONObject):List<TidalHit> {
    val items=response.optJSONArray("result") ?: return emptyList()
    return (0 until items.length()).mapNotNull { index ->
        val row=items.optJSONObject(index) ?: return@mapNotNull null
        val id=row.optLong("id",row.optLong("ID",row.optLong("trackId")))
        val name=row.optString("title",row.optString("Title"))
        if(id<=0 || name.isBlank())return@mapNotNull null
        TidalHit(id,name,row.optString("artist",row.optString("Artist")),
            row.optInt("duration",row.optInt("Duration")))
    }.distinctBy{it.id}.take(12)
}

internal object Flacidal {
    private val lock=Mutex()
    private lateinit var api:FlacBindings
    private var ready=false
    @Volatile private var pending:Pair<Long,Channel<JSONObject>>?=null
    // Strong process-lifetime reference: Go invokes this from its worker threads.
    private val listener=FlacBindings.Listener { ptr ->
        runCatching {
            val event=read(ptr)
            val target=pending
            if(target!=null && event.optString("type")=="download-progress") {
                val payload=event.getJSONObject("payload")
                if(payload.optLong("trackId")==target.first)target.second.trySend(payload)
            }
        }
        Unit
    }

    private fun read(ptr:Pointer?):JSONObject {
        checkNotNull(ptr){"FLACidal returned no response."}
        return try { JSONObject(ptr.getString(0,"UTF-8")) } finally { api.FlacFree(ptr) }
    }

    @Synchronized private fun init(context:Context) {
        if(ready)return
        val dir=File(context.noBackupFilesDir,"flacidal")
        check(dir.isDirectory || dir.mkdirs()){"Cannot create FLACidal data directory."}
        api=Native.load("flacidal",FlacBindings::class.java,mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"))
        api.FlacSetEventCallback(listener)
        check(read(api.FlacInit(dir.absolutePath)).isNull("error")){"FLACidal initialization failed."}
        ready=true
    }

    private fun rpc(method:String,params:JSONObject):JSONObject {
        val request=JSONObject().put("method",method).put("params",params)
        val response=read(api.FlacCall(request.toString()))
        check(response.isNull("error")){"FLACidal: $method failed. Check provider availability."}
        return response
    }

    private val searchLock=Mutex()
    suspend fun search(context:Context,query:String):List<TidalHit> = searchLock.withLock {
        require(query.isNotBlank())
        init(context)
        tidalHits(rpc("searchTidal",JSONObject().put("query",query.trim()).put("limit",12)))
    }

    // Single native queue consumer; Vesper still schedules ordinary downloads independently.
    suspend fun save(context:Context,store:AudioDownloads,id:Long,quality:String,savedId:String,
                     report:(Long,Long?)->Unit):SavedTransfer = transfer(context,id,quality,report,null) { file,title,artist ->
        val result=store.copy(Uri.fromFile(file),title,savedId){_,_->}
        result.copy(saved=result.saved.copy(artist=artist.ifBlank{result.saved.artist}.take(160)))
    }

    suspend fun listen(context:Context,id:Long,buffer:GrowingFlac) {
        transfer(context,id,"HI_RES",{_,_->},buffer) { file,_,_ -> buffer.finish(file) }
    }

    private suspend fun <T> transfer(context:Context,id:Long,quality:String,report:(Long,Long?)->Unit,
                                     buffer:GrowingFlac?,consume:suspend (File,String,String)->T):T = lock.withLock {
        require(quality=="HI_RES" || quality=="LOSSLESS")
        try {
            init(context)
            val url="https://tidal.com/browse/track/$id"
            val content=rpc("fetchContent",JSONObject().put("url",url)).getJSONObject("result")
            val track=content.optJSONArray("tracks")?.optJSONObject(0) ?: content
            check(track.optLong("id",track.optLong("ID"))==id){"No matching Tidal track found."}
            val title=track.optString("title",track.optString("Title","Tidal $id"))
            val artist=track.optString("artist",track.optString("Artist"))
            currentCoroutineContext().ensureActive()
            val dir=Files.createTempDirectory(context.cacheDir.toPath(),"flacidal-").toFile()
            val events=Channel<JSONObject>(Channel.CONFLATED)
            val key=JSONObject().put("trackId",id)
            var finished=false
            try {
                pending=id to events
                rpc("queueSingleWithQuality",JSONObject().put("trackId",id).put("outputDir",dir.absolutePath)
                    .put("title",title).put("artist",artist).put("isrc",track.optString("isrc",track.optString("ISRC")))
                    .put("quality",quality))
                while(!finished) {
                    val event=withTimeoutOrNull(180_000L){events.receive()} ?: error("FLACidal stopped responding.")
                    val bytes=event.optLong("bytesDownloaded")
                    val total=event.optLong("bytesTotal").takeIf{it>0}
                    check(bytes<=MAX_AUDIO_BYTES && (total ?: 0L)<=MAX_AUDIO_BYTES){"Audio exceeds the 250 MB limit."}
                    report(bytes,total)
                    if(event.optString("status")=="downloading")buffer?.probe(dir)
                    when(event.optString("status")) {
                        "completed" -> finished=true
                        "failed","error","cancelled","canceled" -> error("FLACidal could not download this track.")
                    }
                }
                val file=dir.walkTopDown().onEnter{!Files.isSymbolicLink(it.toPath())}
                    .filter{it.isFile && !Files.isSymbolicLink(it.toPath()) && it.extension.equals("flac",true)}
                    .singleOrNull() ?: error("Provider did not return a single FLAC file.")
                check(file.inputStream().buffered().use{input->"fLaC".all{input.read()==it.code}}){"Invalid FLAC header."}
                consume(file,title,artist)
            } finally {
                pending=null
                events.close()
                if(!finished)runCatching{rpc("cancelDownload",key)}
                runCatching{Files.walk(dir.toPath()).use{paths->paths.sorted(Comparator.reverseOrder()).forEach{Files.deleteIfExists(it)}}}
            }
        } catch(e:LinkageError) {
            throw IllegalStateException("FLACidal native library unavailable. Check installation and CPU ABI.",e)
        }
    }
}
