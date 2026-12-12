package `in`.nishantapps.vesper.playback

import `in`.nishantapps.vesper.core.model.*
import `in`.nishantapps.vesper.data.account.*
import `in`.nishantapps.vesper.data.catalog.*
import `in`.nishantapps.vesper.ui.theme.*

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject

internal data class LastPlayback(val record: Record, val index: Int, val position: Long,
    val shuffled: Boolean, val repeatMode: Int, val scope: String)

internal fun playbackScope(context: Context): String {
    val session = YouTubeSession(context)
    return "${session.enabled}:${session.revision}"
}

/** Persist catalog identity and position, not resolved media URLs or authorization. */
internal class LastPlaybackStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("last_playback", Context.MODE_PRIVATE)

    fun read(): LastPlayback? = runCatching {
        val raw = prefs.getString("queue", null) ?: return null
        if (raw.length > 512 * 1024) return null
        LastPlaybackCodec.decode(JSONObject(raw), playbackScope(context))
    }.getOrNull()

    fun clear() {
        prefs.edit().remove("queue").remove("pigment").apply()
    }

    fun save(player: Player) {
        val index = player.currentMediaItemIndex
        if (player.mediaItemCount == 0) { clear();return }
        if (index !in 0 until player.mediaItemCount) return
        val active = player.currentMediaItem ?: return
        val scope = playbackScope(context)
        val snapshot = playbackFromItems(
            (maxOf(0, index - 60) until minOf(player.mediaItemCount, index + 90)).map(player::getMediaItemAt),
            active.mediaId, player.currentPosition, player.shuffleModeEnabled, player.repeatMode, scope, minOf(index,60)
        ) ?: return
        val duration = player.duration
        val enriched = if (duration > 0 && duration / 1000L <= Int.MAX_VALUE) {
            val tracks = snapshot.record.tracks.toMutableList()
            tracks[snapshot.index] = tracks[snapshot.index].copy(seconds = (duration / 1000L).toInt())
            snapshot.copy(record = snapshot.record.copy(tracks = tracks))
        } else snapshot
        val encoded = LastPlaybackCodec.encode(enriched).toString()
        if (encoded.length <= 512 * 1024 && prefs.getString("queue", null) != encoded)
            prefs.edit().putString("queue", encoded).apply()
    }

    fun clearRemote() {
        val kind = runCatching {
            val doc=JSONObject(prefs.getString("queue", "{}") ?: "{}")
            doc.optBoolean("remote") || (doc.optJSONArray("tracks")?.let { a ->
                (0 until a.length()).any { a.optJSONObject(it)?.optString("id")?.startsWith("yt-track-")==true }
            } ?: false)
        }.getOrDefault(true)
        val edit = prefs.edit().remove("pigment")
        if (kind) edit.remove("queue")
        edit.apply()
    }

    fun readPigment(key: String): FluidPigment? = runCatching {
        val obj = JSONObject(prefs.getString("pigment", null) ?: return null)
        if (obj.optString("key") != key) return null
        val colors = obj.getJSONArray("colors")
        val map = obj.getJSONArray("map")
        if (colors.length() !in 1..18 || map.length() != 144) return null
        FluidPigment(IntArray(colors.length()) { colors.getInt(it) }, IntArray(144) { map.getInt(it) })
    }.getOrNull()

    fun savePigment(key: String, pigment: FluidPigment) {
        prefs.edit().putString("pigment", JSONObject().put("key", key)
            .put("colors", JSONArray(pigment.colors.toList()))
            .put("map", JSONArray(pigment.map.toList())).toString()).apply()
    }
}

internal fun playbackItem(context: Context, record: Record, track: Track): MediaItem? {
    val remote=track.isRemoteTrack
    val uri=if(remote) track.remoteMediaUri() ?: return null
        else Uri.parse(track.uri).takeIf { it.scheme=="content" || it.scheme=="file" || it.scheme=="vesper-flac" } ?: return null
    val origin=track.queueOrigin(record)
    val artwork=track.artUri ?: origin.artUri
    val extras=Bundle().apply {
        putString("vesper.record",origin.id)
        if(record.isCuratedQueue) {
            putString("vesper.playlistId",record.id)
            putString("vesper.playlistTitle",record.title)
            putString("vesper.playlistArt",record.artUri)
        }
        putString("vesper.kind",origin.kind?.name)
        putString("vesper.remoteId",origin.remoteId)
        putString("vesper.remoteParams",origin.params)
        putString("vesper.scope",playbackScope(context))
        putInt("vesper.seconds",track.seconds)
        putString("vesper.destinations",track.destinationsIn(record).encode().toString())
        putString("vesper.albumArt",origin.artUri)
        putString("vesper.albumArtist",origin.artist)
    }
    return MediaItem.Builder().setMediaId(track.id).setUri(uri).setMediaMetadata(
        MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist ?: origin.artist)
            .setAlbumTitle(origin.title).setArtworkUri(artwork?.let(Uri::parse)
                ?: record.artworkUri(context).takeIf { origin.id==record.id && record.art!=0 })
            .setExtras(extras).build()
    ).build()
}

internal fun playbackFromItems(items:List<MediaItem>,activeId:String,position:Long,
    shuffled:Boolean,repeatMode:Int,scope:String,activeIndex:Int?=null):LastPlayback? {
    val active=activeIndex?.let(items::getOrNull)?.takeIf { it.mediaId==activeId }
        ?: items.firstOrNull { it.mediaId==activeId } ?: return null
    // Never rebind an old remote entry to the current account, even with local audio active.
    if(items.any { it.mediaId.startsWith("yt-track-") && it.mediaMetadata.extras?.getString("vesper.scope")!=scope }) return null
    val tracks=items.map { item ->
        val id=item.mediaId
        val md=item.mediaMetadata
        val extra=md.extras
        val remote=id.startsWith("yt-track-")
        val video=id.removePrefix("yt-track-")
        val uri=if(remote) {
            if(!video.matches(Regex("[A-Za-z0-9_-]{11}"))) return null
            "https://music.youtube.com/watch?v=$video"
        } else item.localConfiguration?.uri?.takeIf { it.scheme=="content" || it.scheme=="file" || it.scheme=="vesper-flac" }?.toString() ?: return null
        val kind=if(remote) runCatching { YouTubeKind.valueOf(extra?.getString("vesper.kind").orEmpty()) }
            .getOrDefault(YouTubeKind.SONG) else null
        val title=md.title?.toString() ?: "Track"
        val origin=QueueTrackOrigin(extra?.getString("vesper.record") ?: id,
            md.albumTitle?.toString() ?: title,extra?.getString("vesper.albumArtist") ?: md.artist?.toString().orEmpty(),
            extra?.getString("vesper.albumArt"),kind,
            if(remote)extra?.getString("vesper.remoteId") ?: video else null,
            if(remote)extra?.getString("vesper.remoteParams") else null)
        Track(title,extra?.getInt("vesper.seconds") ?: 0,uri,id,md.artworkUri?.toString(),md.artist?.toString(),origin,SongDestinations.decode(runCatching{JSONObject(extra?.getString("vesper.destinations").orEmpty())}.getOrNull()))
    }
    val index=activeIndex?.takeIf { tracks.getOrNull(it)?.id==activeId } ?: items.indexOf(active)
    if(index !in tracks.indices)return null
    val track=tracks[index]
    val o=track.origin ?: return null
    val playlist=items.firstNotNullOfOrNull { item -> item.mediaMetadata.extras?.takeIf {
        it.getString("vesper.playlistId")?.let { id -> id.startsWith("vesper-playlist-") || id.startsWith("vesper-mix-") }==true
    } }
    val record=if(playlist!=null) Record(playlist.getString("vesper.playlistId")!!,
        playlist.getString("vesper.playlistTitle").orEmpty(),"Vesper playlist",Source.LOCAL,"Playlist",
        artUri=playlist.getString("vesper.playlistArt"),tracks=tracks)
    else Record(o.id,o.title,o.artist,if(track.isRemoteTrack)Source.YOUTUBE else Source.LOCAL,"Last played",
        artUri=o.artUri ?: track.artUri,tracks=tracks,remoteKind=o.kind,remoteId=o.remoteId,remoteParams=o.params)
    return LastPlayback(record,index,position.coerceAtLeast(0),shuffled,repeatMode,scope)
}

internal object LastPlaybackCodec {
    fun encode(value: LastPlayback): JSONObject {
        val r = value.record
        return JSONObject().put("scope", value.scope).put("remote", r.hasRemoteTracks).put("rootRemote",r.remoteKind!=null)
            .put("id", r.id).put("title", r.title).put("artist", r.artist).put("art", r.artUri)
            .put("kind", r.remoteKind?.name).put("remoteId", r.remoteId).put("params",r.remoteParams)
            .put("index", value.index).put("position", value.position).put("shuffle", value.shuffled)
            .put("repeat", value.repeatMode).put("tracks", JSONArray().apply {
                r.tracks.forEach { t ->
                    put(JSONObject().put("id", t.id).put("title", t.title).put("seconds", t.seconds)
                        .put("uri", if (!t.isRemoteTrack) t.uri else null).put("art", t.artUri).put("artist", t.artist)
                        .put("destinations",t.destinationsIn(r).encode())
                        .put("origin",t.queueOrigin(r).let { o -> JSONObject().put("id",o.id).put("title",o.title)
                            .put("artist",o.artist).put("art",o.artUri).put("kind",o.kind?.name)
                            .put("remoteId",o.remoteId).put("params",o.params) }))
                }
            })
    }

    fun decode(obj: JSONObject, scope: String): LastPlayback? {
        val array = obj.optJSONArray("tracks") ?: return null
        if (array.length() !in 1..150) return null
        val hasRemote=(0 until array.length()).any { array.optJSONObject(it)?.optString("id")?.startsWith("yt-track-")==true }
        if((hasRemote || obj.optBoolean("remote")) && obj.optString("scope")!=scope)return null
        val remote=obj.optBoolean("rootRemote",obj.optBoolean("remote"))
        fun JSONObject.optional(key: String) = optString(key).takeIf { it.isNotBlank() && it != "null" }
        val tracks = (0 until array.length()).map { i ->
            val t = array.getJSONObject(i)
            val id = t.getString("id")
            val trackRemote=id.startsWith("yt-track-")
            val uri = if (trackRemote) {
                val video = id.removePrefix("yt-track-")
                if (!id.startsWith("yt-track-") || !video.matches(Regex("[A-Za-z0-9_-]{11}"))) return null
                "https://music.youtube.com/watch?v=$video"
            } else t.optString("uri").takeIf { it.startsWith("content://") || it.startsWith("file://") } ?: return null
            val origin=t.optJSONObject("origin")?.let { o ->
                val kind=if(trackRemote)runCatching { YouTubeKind.valueOf(o.optString("kind")) }.getOrDefault(YouTubeKind.SONG) else null
                QueueTrackOrigin(o.getString("id"),o.getString("title"),o.getString("artist"),o.optional("art"),
                    kind,if(trackRemote)o.optional("remoteId") else null,if(trackRemote)o.optional("params") else null)
            }
            Track(t.getString("title"), t.optInt("seconds").coerceAtLeast(0), uri, id, t.optional("art"), t.optional("artist"),origin,SongDestinations.decode(t.optJSONObject("destinations")))
        }
        val index = obj.optInt("index", -1)
        if (index !in tracks.indices) return null
        val kind = if (remote) runCatching { YouTubeKind.valueOf(obj.optString("kind")) }.getOrDefault(YouTubeKind.SONG) else null
        return LastPlayback(Record(obj.getString("id"), obj.getString("title"), obj.getString("artist"),
            if (remote) Source.YOUTUBE else Source.LOCAL, "Last played", artUri = obj.optional("art"),
            tracks = tracks, remoteKind = kind, remoteId = obj.optional("remoteId"),remoteParams=obj.optional("params")), index,
            obj.optLong("position").coerceAtLeast(0), obj.optBoolean("shuffle"), obj.optInt("repeat").coerceIn(0,2), scope)
    }
}
