package `in`.nishantapps.vesper.data.downloads

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

internal const val MAX_QUEUE_TASKS=500
internal const val MAX_AUDIO_BYTES=250L*1024*1024
/** Range size and connection count for a parallel transfer. CDN hosts throttle one connection. */
internal const val PARALLEL_CHUNK_BYTES=1L*1024*1024
internal const val PARALLEL_CONNECTIONS=4
/** Tracks downloading at the same time. Each one already uses [PARALLEL_CONNECTIONS] ranges. */
internal const val MAX_PARALLEL_DOWNLOADS=2
internal const val MAX_COVER_BYTES=8L*1024*1024
internal val REMOTE_TRACK_ID=Regex("[A-Za-z0-9_-]{11}")

internal enum class DownloadState(val label:String) {
    QUEUED("Queued"), ACTIVE("Downloading"), PAUSED("Paused"), WAITING("Waiting for Wi-Fi"),
    FAILED("Failed"), COMPLETED("Downloaded")
}

/** Why a task exists. Used for reporting, auto-download and smart-download accounting. */
internal enum class DownloadTrigger(val label:String) {
    MANUAL("Song"), ALBUM("Album"), PLAYLIST("Playlist"), LIKED("Liked song"),
    SMART("Smart download"), LINK("Audio link"), IMPORT("On-device audio");
    companion object { fun of(raw:String?)=entries.firstOrNull{it.name==raw?.trim()?.uppercase()} ?: MANUAL }
}

/**
 * One queued or finished download. The first nine fields keep the historical positional order
 * so existing call sites and persisted queues keep working; everything else is additive.
 */
internal data class DownloadTask(
    val id:String, val title:String, val artist:String, val uri:String, val source:String?,
    val art:String?, val quality:DownloadQuality, val scope:String?, val error:String?=null,
    val trigger:DownloadTrigger=DownloadTrigger.MANUAL,
    val collection:String?=null,
    val collectionTitle:String?=null,
    val trackId:String?=null,
    val seconds:Int=0,
    val bytesTotal:Long?=null,
    val bytesDone:Long=0L,
    val validator:String?=null,
    val paused:Boolean=false,
    val wifiHold:Boolean=false,
    val attempts:Int=0,
    val madeAt:Long=0L,
    val flacQuality:String?=null
) {
    val remoteVideoId:String? get()=uri.takeIf{scope!=null}?.removePrefix("yt-track-")?.takeIf{REMOTE_TRACK_ID.matches(it)}
    val key:String get()=downloadKey(uri,scope)
    val ready:Boolean get()=error==null && !paused && !wifiHold
    fun state(activeIds:Set<String>):DownloadState=when {
        error!=null -> DownloadState.FAILED
        id in activeIds -> DownloadState.ACTIVE
        wifiHold -> DownloadState.WAITING
        paused -> DownloadState.PAUSED
        else -> DownloadState.QUEUED
    }
    /** Call sites that only know the newest transfer keep working. */
    fun state(activeId:String?):DownloadState=state(activeId?.let{setOf(it)} ?: emptySet())
    /** Stable identity of the audio behind a task: remote video, local file or direct link. */
    fun sameAudioAs(other:DownloadTask):Boolean=key==other.key
}

internal fun downloadKey(uri:String,scope:String?):String = when {
    scope!=null && uri.startsWith("yt-track-") -> "remote:"+uri.removePrefix("yt-track-")
    uri.startsWith("content://") || uri.startsWith("file://") -> "local:"+uri
    else -> "link:"+uri.trim()
}

/** A song already saved (or already queued) must never be downloaded twice. */
internal fun isDuplicateDownload(task:DownloadTask,tasks:List<DownloadTask>,downloadedSources:Set<String>,downloadedIds:Set<String>):Boolean =
    (task.source!=null && task.source in downloadedSources) || task.id in downloadedIds ||
        tasks.any{it.key==task.key}

internal object DownloadTaskCodec {
    fun encode(tasks:List<DownloadTask>)=JSONArray().apply { tasks.forEach { t ->
        put(JSONObject().put("id",t.id).put("title",t.title).put("artist",t.artist).put("uri",t.uri)
            .put("source",t.source).put("art",t.art).put("quality",t.quality.name).put("scope",t.scope)
            .put("error",t.error).put("trigger",t.trigger.name).put("collection",t.collection)
            .put("collectionTitle",t.collectionTitle).put("trackId",t.trackId).put("seconds",t.seconds)
            .put("bytesTotal",t.bytesTotal).put("bytesDone",t.bytesDone).put("validator",t.validator)
            .put("paused",t.paused).put("wifiHold",t.wifiHold).put("attempts",t.attempts).put("madeAt",t.madeAt).put("flacQuality",t.flacQuality))
    }}.toString()

    fun decode(raw:String?):List<DownloadTask> = runCatching {
        val a=JSONArray(raw ?: "[]")
        (0 until minOf(a.length(),MAX_QUEUE_TASKS)).mapNotNull { i -> runCatching {
            val o=a.getJSONObject(i)
            fun opt(k:String)=o.optString(k).takeIf{it.isNotBlank() && it!="null"}
            val id=o.getString("id");require(id.matches(Regex("[a-f0-9-]{36}")))
            val uri=o.getString("uri");val scope=opt("scope")
            require(if(scope!=null)uri.matches(Regex("yt-track-[A-Za-z0-9_-]{11}")) else
                uri.startsWith("content://") || uri.startsWith("file://") ||
                    directAudioUri(uri)!=null || isHlsManifestUrl(uri))
            DownloadTask(id,o.getString("title"),o.optString("artist"),uri,opt("source"),opt("art"),
                DownloadQuality.of(o.optString("quality")),scope,opt("error"),
                trigger=DownloadTrigger.of(o.optString("trigger")),
                collection=opt("collection"),collectionTitle=opt("collectionTitle"),
                trackId=opt("trackId"),seconds=o.optInt("seconds",0).coerceIn(0,86_400),
                bytesTotal=o.optLong("bytesTotal",-1).takeIf{it>=0},bytesDone=o.optLong("bytesDone",0).coerceAtLeast(0),
                validator=opt("validator"),paused=o.optBoolean("paused",false),
                wifiHold=o.optBoolean("wifiHold",false),attempts=o.optInt("attempts",0).coerceIn(0,99),
                madeAt=o.optLong("madeAt",0).coerceAtLeast(0),flacQuality=opt("flacQuality"))
        }.getOrNull() }.distinctBy{it.id}
    }.getOrDefault(emptyList())
}

/** Live progress of one transfer. [sourceKey] stays the song id so existing menus keep working. */
internal data class DownloadProgress(
    val title:String, val bytes:Long=0, val total:Long?=null, val sourceKey:String?=null,
    val taskId:String?=null, val state:DownloadState=DownloadState.ACTIVE,
    val bytesPerSecond:Long=0L, val index:Int=0, val count:Int=0, val resumedFrom:Long=0L
) {
    val fraction:Float? get()=total?.takeIf{it>0}?.let{(bytes.toDouble()/it).coerceIn(0.0,1.0).toFloat()}
    val percent:Int? get()=fraction?.let{(it*100).toInt().coerceIn(0,100)}
    val etaSeconds:Long? get(){
        val remaining=total?.minus(bytes) ?: return null
        return if(bytesPerSecond>0 && remaining>0) remaining/bytesPerSecond else null
    }
    fun speedLabel():String=when {
        bytesPerSecond<=0L -> ""
        else -> formatBytes(bytesPerSecond)+"/s"
    }
}

internal data class DownloadStorage(
    val audioBytes:Long=0, val coverBytes:Long=0, val lyricBytes:Long=0, val partialBytes:Long=0
) {
    val total:Long get()=audioBytes+coverBytes+lyricBytes+partialBytes
    val isEmpty:Boolean get()=total<=0
    fun summary():String = when {
        isEmpty -> "No downloads yet"
        else -> formatBytes(audioBytes)+" audio · "+formatBytes(coverBytes+lyricBytes)+" artwork & lyrics"+
            if(partialBytes>0) " · "+formatBytes(partialBytes)+" in progress" else ""
    }
    companion object { val EMPTY=DownloadStorage() }
}

internal fun formatBytes(bytes:Long):String {
    if(bytes<1024L)return "$bytes B"
    val units=arrayOf("KB","MB","GB","TB")
    var value=bytes.toDouble()/1024.0
    var unit=0
    while(value>=1024.0 && unit<units.lastIndex) { value/=1024.0;unit++ }
    return if(value>=100)String.format(Locale.ROOT,"%.0f %s",value,units[unit])
        else String.format(Locale.ROOT,"%.1f %s",value,units[unit])
}

// ---- Byte-exact resume -----------------------------------------------------

internal data class ResumePlan(val offset:Long=0L, val range:String?=null, val ifRange:String?=null) {
    val resuming:Boolean get()=offset>0L
}

/** Request only the bytes that are still missing. A stale validator restarts the file. */
internal fun resumePlan(partialBytes:Long,totalBytes:Long?,validator:String?):ResumePlan {
    val offset=partialBytes.coerceAtLeast(0L)
    if(offset<=0L)return ResumePlan()
    if(totalBytes!=null && offset>=totalBytes)return ResumePlan()
    return ResumePlan(offset,"bytes=$offset-",validator?.takeIf{it.isNotBlank()})
}

internal data class ContentRange(val start:Long, val end:Long, val total:Long)

/** Full `bytes a-b/total` parser; the start-only variant cannot validate a chunk. */
internal fun parseContentRange(value:String?):ContentRange? {
    val raw=value?.trim().orEmpty()
    if(!raw.startsWith("bytes",true))return null
    val match=Regex("""(?i)bytes\s+(\d+)-(\d+)/(\d+)""").matchEntire(raw) ?: return null
    val start=match.groupValues[1].toLongOrNull() ?: return null
    val end=match.groupValues[2].toLongOrNull() ?: return null
    val total=match.groupValues[3].toLongOrNull() ?: return null
    if(start<0L || end<start || total<=end)return null
    return ContentRange(start,end,total)
}

/** Byte ranges whose union is exactly `0..total-1`, so no byte is fetched twice or skipped. */
internal fun rangeChunks(total:Long,chunkBytes:Long=PARALLEL_CHUNK_BYTES):List<LongRange> {
    if(total<=0L)return emptyList()
    val size=chunkBytes.coerceAtLeast(64L*1024L)
    val chunks=ArrayList<LongRange>()
    var start=0L
    while(start<total) {
        val end=(start+size-1L).coerceAtMost(total-1L)
        chunks+=start..end
        start=end+1L
    }
    return chunks
}

/** Both resume validators are optional response headers, so either may be absent. */
internal fun resumeValidator(etag:String?,lastModified:String?):String? =
    etag?.takeIf{it.isNotBlank()} ?: lastModified?.takeIf{it.isNotBlank()}

internal enum class ResumeDecision { APPEND, RESTART, FAIL }

internal fun parseContentRangeStart(value:String?):Long? {
    val raw=value?.trim().orEmpty()
    if(!raw.startsWith("bytes",true))return null
    val range=raw.substringAfter(' ',"").substringBefore('/')
    val start=range.substringBefore('-').trim().toLongOrNull() ?: return null
    return start.takeIf{it>=0}
}

/** Decide whether the response continues the partial file, restarts it or cannot be used. */
internal fun resumeDecision(requestedOffset:Long,statusCode:Int,contentRangeStart:Long?,contentLength:Long?):ResumeDecision {
    if(requestedOffset<=0L)return if(statusCode in 200..299)ResumeDecision.APPEND else ResumeDecision.FAIL
    return when {
        statusCode==206 && contentRangeStart==requestedOffset -> ResumeDecision.APPEND
        statusCode==200 -> ResumeDecision.RESTART
        statusCode==416 -> ResumeDecision.RESTART
        statusCode in 300..399 -> ResumeDecision.FAIL
        else -> ResumeDecision.FAIL
    }
}

// ---- Integrity -------------------------------------------------------------

internal data class DownloadIntegrity(
    val id:String, val sha256:String, val bytes:Long, val seconds:Int, val bitrateKbps:Int,
    val mimeType:String?=null, val quality:DownloadQuality=DownloadQuality.HIGH, val verifiedAt:Long=0L
)

internal object DownloadIntegrityCodec {
    fun encode(value:DownloadIntegrity):String=JSONObject().put("id",value.id).put("sha256",value.sha256)
        .put("bytes",value.bytes).put("seconds",value.seconds).put("bitrate",value.bitrateKbps)
        .put("mime",value.mimeType).put("quality",value.quality.name).put("at",value.verifiedAt).toString()

    fun decode(raw:String?):DownloadIntegrity? = runCatching {
        if(raw==null || raw.length>2048)return null
        val o=JSONObject(raw)
        val id=o.getString("id")
        if(!validSavedAudioId(id))return null
        val sha=o.optString("sha256")
        if(sha.isNotEmpty() && !sha.matches(Regex("[a-f0-9]{64}")))return null
        DownloadIntegrity(id,sha,o.optLong("bytes",0).coerceAtLeast(0),
            o.optInt("seconds",0).coerceIn(0,86_400),o.optInt("bitrate",0).coerceAtLeast(0),
            o.optString("mime").takeIf{it.isNotBlank()},DownloadQuality.of(o.optString("quality")),
            o.optLong("at",0).coerceAtLeast(0))
    }.getOrNull()
}

internal enum class IntegrityVerdict(val label:String) {
    VERIFIED("Verified"), UNVERIFIED("Not verified"), MISSING("File missing"),
    SIZE_MISMATCH("Incomplete file"), CHECKSUM_MISMATCH("Damaged file"), UNREADABLE("Unreadable file");
    val healthy:Boolean get()=this==VERIFIED || this==UNVERIFIED
}

/** Cheap decision used on startup (size only) and after a full SHA-256 re-read. */
internal fun integrityVerdict(meta:DownloadIntegrity?,fileBytes:Long?,fileSha256:String?=null):IntegrityVerdict {
    if(fileBytes==null || fileBytes<=0L)return IntegrityVerdict.MISSING
    if(meta==null)return IntegrityVerdict.UNVERIFIED
    if(meta.bytes>0L && fileBytes!=meta.bytes)return IntegrityVerdict.SIZE_MISMATCH
    if(!fileSha256.isNullOrBlank() && meta.sha256.isNotBlank() && !meta.sha256.equals(fileSha256,true))
        return IntegrityVerdict.CHECKSUM_MISMATCH
    return IntegrityVerdict.VERIFIED
}

// ---- Smart downloads -------------------------------------------------------

internal data class PlayStat(val videoId:String,val title:String,val artist:String,val seconds:Int,
    val plays:Int,val lastPlayed:Long)

internal data class SmartDownloadPick(val videoId:String,val title:String,val artist:String,
    val seconds:Int,val score:Double)

/**
 * Rank the songs this listener actually returns to and that are not saved yet.
 * Repeats matter most, recent listening matters next, one-off plays are ignored.
 */
internal fun smartDownloadPicks(stats:List<PlayStat>,downloaded:Set<String>,limit:Int,now:Long):List<SmartDownloadPick> {
    if(limit<=0)return emptyList()
    val day=24L*60*60*1000
    return stats.asSequence()
        .filter{it.videoId.matches(REMOTE_TRACK_ID) && it.videoId !in downloaded && it.plays>=2}
        .map { stat ->
            val ageDays=((now-stat.lastPlayed).coerceAtLeast(0L))/day
            val recency=when { ageDays<=7 -> 1.0; ageDays<=30 -> .6; ageDays<=90 -> .35; else -> .15 }
            SmartDownloadPick(stat.videoId,stat.title,stat.artist,stat.seconds,stat.plays*recency)
        }
        .sortedWith(compareByDescending<SmartDownloadPick>{it.score}.thenBy{it.title.lowercase(Locale.ROOT)})
        .distinctBy{it.videoId}
        .take(limit)
        .toList()
}

// ---- Helpers ---------------------------------------------------------------

/** Names used in human-readable progress strings, e.g. an album download of 12 songs. */
internal fun DownloadTask.progressTitle():String =
    if(collectionTitle.isNullOrBlank()) title else title+" · "+collectionTitle

internal fun DownloadTask.sizeLabel():String=bytesDone.takeIf{it>0}?.let{formatBytes(it)} ?: ""

internal fun File.lengthOrNull():Long?=runCatching { length() }.getOrNull()
