package `in`.nishantapps.vesper.core.state

import `in`.nishantapps.vesper.core.diagnostics.*
import `in`.nishantapps.vesper.core.model.*
import `in`.nishantapps.vesper.data.account.*
import `in`.nishantapps.vesper.data.artwork.*
import `in`.nishantapps.vesper.data.catalog.*
import `in`.nishantapps.vesper.data.home.*
import `in`.nishantapps.vesper.data.downloads.*
import `in`.nishantapps.vesper.data.playlists.*
import `in`.nishantapps.vesper.playback.*
import `in`.nishantapps.vesper.playback.audio.*
import `in`.nishantapps.vesper.playback.history.*
import `in`.nishantapps.vesper.playback.insights.*
import java.time.LocalDate
import `in`.nishantapps.vesper.playback.lyrics.*
import `in`.nishantapps.vesper.ui.home.*
import `in`.nishantapps.vesper.ui.library.*
import `in`.nishantapps.vesper.ui.player.*
import `in`.nishantapps.vesper.ui.navigation.MiniPlayerStyle
import `in`.nishantapps.vesper.ui.search.*
import `in`.nishantapps.vesper.ui.theme.*

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.palette.graphics.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.max

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class RoomModel(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("record_room",0)
    private val youtube = InnerTubeClient(app)
    private val youtubeSession = YouTubeSession(app)
    var youtubeAccountName by mutableStateOf<String?>(null); private set
    var youtubeAccountInfo by mutableStateOf<YouTubeAccountInfo?>(null); private set
    var youtubeAccountConnected by mutableStateOf(false); private set
    var youtubeAccountSaved by mutableStateOf(youtubeSession.enabled); private set
    var youtubeAccountRevision by mutableLongStateOf(youtubeSession.revision); private set
    var youtubeAccountBusy by mutableStateOf(false); private set
    var youtubeAccountError by mutableStateOf<String?>(null); private set
    private var accountJob: Job? = null

    internal fun reportYoutubeSessionMissing() {
        youtubeAccountError = "Music has not provided a signed-in session yet. Reload the Music page and try again."
    }

    internal fun verifyYoutubeAccount(candidate: MusicPageSession? = null) {
        if (youtubeAccountBusy) return
        youtubeAccountBusy = true
        youtubeAccountError = null
        accountJob = viewModelScope.launch {
            try {
                val account = if (candidate != null) {
                    val verified = youtube.verifyAccount(candidate)
                    withContext(Dispatchers.IO) { youtubeSession.confirm(candidate) }
                    verified
                } else {
                    if (youtubeSession.pageSession() == null)
                        throw java.io.IOException("Reconnect your YouTube Music account to refresh session information.")
                    youtube.accountInfo()
                }
                youtubeAccountName = account.name
                youtubeAccountInfo = account
                youtubeAccountConnected = true
                youtubeAccountSaved = true
                // Restoring the same saved account must not discard its cached Home.
                if (candidate != null || youtubeAccountRevision != youtubeSession.revision) {
                    lastPlayback.clearRemote()
                    if (currentRecord?.hasRemoteTracks == true) {
                        controller?.stop()
                        controller?.clearMediaItems()
                        if (screen == Screen.PLAYER) back()
                        currentRecord = null
                        playing = false; buffering = false; position = 0L; duration = 0L
                    }
                    invalidateRemoteCatalog()
                    message = "YouTube Music account connected."
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                ErrorReporter.report("account", "verify_account", error)
                youtubeAccountConnected = false
                youtubeAccountName = null
                youtubeAccountError = error.message ?: "Could not verify the account."
            } finally { youtubeAccountBusy = false }
        }
    }

    fun disconnectYoutubeAccount() {
        accountJob?.cancel()
        youtubeSession.disable()
        lastPlayback.clearRemote()
        invalidateRemoteCatalog()
        youtubeAccountSaved = false
        youtubeAccountConnected = false
        youtubeAccountName = null
                youtubeAccountInfo = null
        youtubeAccountInfo = null
        youtubeAccountError = null
        youtubeAccountBusy = true
        // Clear the app's private sign-in WebView, not the device's Google account.
        android.webkit.WebStorage.getInstance().deleteAllData()
        android.webkit.CookieManager.getInstance().removeAllCookies {
            viewModelScope.launch {
                withContext(Dispatchers.IO) { android.webkit.CookieManager.getInstance().flush() }
                youtubeAccountBusy = false
                message = "YouTube Music disconnected."
            }
        }
        if (currentRecord?.hasRemoteTracks == true) {
            remotePlaybackError=null
            pendingPlay?.cancel()
            controller?.stop()
            controller?.clearMediaItems()
            if (screen == Screen.PLAYER) back()
            currentRecord = null
            playing = false; buffering = false; position = 0L; duration = 0L
        }
    }
    fun cancelYoutubeLogin() {
        if (youtubeAccountSaved) return
        accountJob?.cancel()
        youtubeAccountBusy = false
        youtubeAccountError = null
        youtubeSession.disable()
        android.webkit.CookieManager.getInstance().removeAllCookies {
            android.webkit.CookieManager.getInstance().flush()
        }
        android.webkit.WebStorage.getInstance().deleteAllData()
    }

    var remoteHome by mutableStateOf(emptyList<Record>()); private set
    var remoteHomeSections by mutableStateOf(emptyList<YouTubeSection>()); private set
    var remoteHomeLoading by mutableStateOf(false); private set
    var remoteHomeError by mutableStateOf<String?>(null); private set
    var homeContinuation by mutableStateOf<String?>(null); private set
    var homeMoreLoading by mutableStateOf(false); private set
    var remoteExplore by mutableStateOf<YouTubeExplorePage?>(null); private set
    var remoteExploreLoading by mutableStateOf(false); private set
    var remoteExploreError by mutableStateOf<String?>(null); private set
    var remoteLikedPlaylists by mutableStateOf(emptyList<Record>()); private set
    var remoteLikedPlaylistsLoading by mutableStateOf(false); private set
    var remoteLikedPlaylistsFailed by mutableStateOf(false); private set
    private var likedPlaylistsGeneration=0
    internal var libraryFilter by mutableStateOf(LibraryFilter.ALL)
    internal var libraryViews by mutableStateOf(LibraryViewPreferences.decode(
        prefs.getString("library_views",null),prefs.getBoolean("library_grid",false))); private set
    internal fun updateLibraryLayout(target:LibraryLayoutTarget,layout:HomeLayout) {
        libraryViews=libraryViews.choose(target,layout)
        prefs.edit().putString("library_views",libraryViews.encode()).apply()
    }
    var remoteBrowse by mutableStateOf<YouTubePage?>(null); private set
    var remoteBrowseTitle by mutableStateOf(""); private set
    var remoteBrowseLoading by mutableStateOf(false); private set
    var remoteBrowseError by mutableStateOf<String?>(null); private set
    internal var songMenu by mutableStateOf<SongMenuTarget?>(null); private set
    internal var qualityDetails by mutableStateOf<Pair<Track,TrackQualityProfile>?>(null);private set
    internal var qualityDetailsLoading by mutableStateOf(false);private set
    internal var qualityDetailsError by mutableStateOf<String?>(null);private set
    private var qualityDetailsJob:Job?=null
    private var qualityRevision by mutableLongStateOf(0L)
    // Shared by the detail sheet and album prefetch. Keep one metadata request in flight.
    private val qualityLookupMutex=Mutex()
    private val qualityRetryAfter=LinkedHashMap<String,Long>()
    private data class QualityLookup(val key:String,val localUri:Uri?,val videoId:String?)
    private fun qualityLookupFor(track:Track):QualityLookup? {
        val saved=savedCopyIdFor(track)
        if(saved!=null) {
            val file=savedAudioFile(downloadsDirectory(),saved) ?: return null
            return QualityLookup("local:"+saved,Uri.fromFile(file),null)
        }
        if(track.isRemoteTrack) {
            val key=qualityKeyFor(track) ?: return null
            return QualityLookup(key,null,track.id.removePrefix("yt-track-"))
        }
        val uri=Uri.parse(track.uri)
        if(uri.scheme !in setOf("content","file"))return null
        return QualityLookup("local:"+track.id,uri,null)
    }
    private suspend fun lookupTrackQuality(track:Track,revision:Long,force:Boolean=false):TrackQualityProfile? =
        qualityLookupMutex.withLock {
            currentCoroutineContext().ensureActive()
            if(revision!=youtubeAccountRevision)return@withLock null
            val target=qualityLookupFor(track) ?: return@withLock null
            val cached=QualityCatalog.profile(target.key)
            val now=System.currentTimeMillis()
            if(!force && qualityCacheFresh(cached,target.videoId!=null,now))return@withLock cached
            val retryKey=revision.toString()+":"+target.key
            if(!force && (qualityRetryAfter[retryKey] ?: 0)>now)return@withLock null
            val actual=try {
                if(target.localUri!=null)withContext(Dispatchers.IO){readLocalQuality(target.localUri,track.seconds)}
                else target.videoId?.let{youtube.audioQualityMetadata(it)}
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){null}
            currentCoroutineContext().ensureActive()
            if(revision!=youtubeAccountRevision)return@withLock null
            if(actual!=null) {
                if(target.localUri!=null)withContext(Dispatchers.IO){QualityCatalog.recordProfile(target.key,actual)}
                qualityRetryAfter.remove(retryKey)
            } else {
                qualityRetryAfter[retryKey]=System.currentTimeMillis()+QUALITY_RETRY_COOLDOWN_MS
                while(qualityRetryAfter.size>800)qualityRetryAfter.remove(qualityRetryAfter.keys.first())
            }
            actual
        }

    /** Called from the album composition, so leaving the page cancels remaining lookups.
     * Fetch in track order, pause between tracks, and never block album navigation. */
    internal suspend fun prefetchAlbumQualities(record:Record) {
        if(record.isDemo || record.remoteKind==YouTubeKind.ARTIST)return
        val revision=youtubeAccountRevision
        val seen=mutableSetOf<String>()
        for(track in record.tracks) {
            currentCoroutineContext().ensureActive()
            if(screen!=Screen.ALBUM || selected?.id!=record.id || revision!=youtubeAccountRevision)return
            val target=qualityLookupFor(track) ?: continue
            if(!seen.add(target.key))continue
            if(qualityCacheFresh(QualityCatalog.profile(target.key),target.videoId!=null,System.currentTimeMillis()))continue
            lookupTrackQuality(track,revision)
            // Leave time for interactive requests and avoid bursts of player metadata calls.
            delay(200)
        }
    }
    internal fun openQualityDetails(track:Track,profile:TrackQualityProfile,force:Boolean=false) {
        qualityDetailsJob?.cancel()
        qualityDetails=track to profile
        qualityDetailsError=null
        val revision=youtubeAccountRevision
        qualityDetailsLoading=true
        qualityDetailsJob=viewModelScope.launch {
            try {
                val actual=lookupTrackQuality(track,revision,force)
                if(qualityDetails?.first!=track || revision!=youtubeAccountRevision)return@launch
                if(actual!=null)qualityDetails=track to actual
                else qualityDetailsError="No confirmed format details were returned."
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){if(qualityDetails?.first==track)qualityDetailsError="Couldn't check audio quality."}
            finally{if(qualityDetails?.first==track && currentCoroutineContext().isActive)qualityDetailsLoading=false}
        }
    }
    internal fun refreshQualityDetails(){qualityDetails?.let{(track,profile)->openQualityDetails(track,profile,true)}}
    internal fun closeQualityDetails(){qualityDetailsJob?.cancel();qualityDetails=null;qualityDetailsLoading=false;qualityDetailsError=null}

    internal fun openSongMenu(record:Record, track:Track? = record.tracks.firstOrNull()) {
        if(track!=null && !record.isDemo && record.source in setOf(Source.YOUTUBE,Source.LOCAL))
            songMenu=SongMenuTarget(record,track)
    }
    internal suspend fun resolveSongDestinations(target:SongMenuTarget):SongDestinations {
        val track=target.track
        var links=track.destinationsIn(target.record)
        if(!track.isRemoteTrack)return links
        val known=(remoteKnown+remoteHome+remoteRelatedRecords).flatMap { r ->
            r.tracks.filter{it.id==track.id}.map{it.destinationsIn(r)}
        }
        known.forEach { links=links.merge(it) }
        if(links.album!=null && links.artists.isNotEmpty())return links
        val id=track.id.removePrefix("yt-track-")
        if(!id.matches(Regex("[A-Za-z0-9_-]{11}")))return links
        val revision=youtubeAccountRevision
        val fetched=try { youtube.queueTracks(listOf(id)).firstOrNull{it.id==track.id}?.destinations }
            catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){null}
        return if(revision==youtubeAccountRevision && fetched!=null)links.merge(fetched) else links
    }

    internal fun closeSongMenu() { songMenu=null }
    private val removedQueueIds=mutableSetOf<String>()
    private var queueGeneration=0L
    // Lyrics are automatic. Old customization preferences are deliberately ignored.
    private val lyricsAggregator=LyricsAggregator()
    private val offlineLyrics=OfflineLyrics(File(app.noBackupFilesDir,"offline_lyrics"))
    private val lyricProviderOrder=listOf(LyricsSource.BETTER,LyricsSource.PAXSENIX,LyricsSource.LYRICSPLUS,
        LyricsSource.UNISON,LyricsSource.SIMPMUSIC,LyricsSource.QQ,LyricsSource.KUGOU)
    private var richLyricsGeneration=0L
    private var richLyrics by mutableStateOf<RichLyrics?>(null)
    private var richLyricsTrackId by mutableStateOf<String?>(null)
    private var richLyricsLoading by mutableStateOf(false)
    private var richLyricsJob:Job?=null
    private fun shareTimedLyrics(trackId:String,cues:List<YouTubeTranscriptCue>,source:String,priority:Int) {
        val track=currentRecord?.tracks?.getOrNull(trackIndex)?.takeIf{it.id==trackId} ?: return
        val seconds=lyricDurationSeconds(duration,track.seconds)
        if(seconds !in 1..3600 || cues.isEmpty())return
        SharedLyricLines.put(LyricLineKey(playbackScope(app),trackId,seconds),LyricLines(cues,source,priority))
        `in`.nishantapps.vesper.widget.WidgetUpdates.lyricsChanged(app)
    }
    internal fun keepLyricsOffline(trackId:String) {
        val track=currentRecord?.tracks?.getOrNull(trackIndex)?.takeIf{it.id==trackId} ?: return
        val result=wordLyricsFor(trackId) ?: return
        val seconds=lyricDurationSeconds(duration,track.seconds)
        if(seconds !in 1..3600)return
        val key=LyricLineKey(playbackScope(app),trackId,seconds)
        viewModelScope.launch {
            val saved=withContext(Dispatchers.IO){offlineLyrics.save(key,result)}
            message=if(saved)"Lyrics saved offline" else "Could not save lyrics"
        }
    }
    internal fun removeOfflineLyrics(trackId:String) {
        val track=currentRecord?.tracks?.getOrNull(trackIndex)?.takeIf{it.id==trackId} ?: return
        val key=LyricLineKey(playbackScope(app),trackId,lyricDurationSeconds(duration,track.seconds))
        viewModelScope.launch {withContext(Dispatchers.IO){offlineLyrics.remove(key)};message="Offline lyrics removed"}
    }
    internal fun wordLyricsFor(trackId:String)=richLyrics.takeIf { richLyricsTrackId==trackId }
    internal fun wordLyricsLoadingFor(trackId:String)=richLyricsTrackId==trackId && richLyricsLoading
    internal fun lyricClock(trackId:String):Long {
        val c=controller
        return if(c?.currentMediaItem?.mediaId==trackId)c.currentPosition.coerceAtLeast(0L) else position
    }
    internal fun loadWordLyrics(force:Boolean=false) {
        val record=currentRecord ?: return
        val track=record.tracks.getOrNull(trackIndex) ?: return
        if(richLyricsTrackId==track.id && (!force || richLyricsLoading))return
        val seconds=if(duration in 1000L..3600000L)((duration+500)/1000).toInt() else track.seconds
        if(seconds !in 1..3600)return
        richLyricsJob?.cancel()
        val generation=++richLyricsGeneration
        val previous=richLyricsTrackId==track.id
        richLyricsTrackId=track.id
        if(!previous)richLyrics=null
        richLyricsLoading=true
        val revision=youtubeAccountRevision
        fun stillCurrent()=generation==richLyricsGeneration && revision==youtubeAccountRevision &&
            richLyricsTrackId==track.id && currentRecord?.tracks?.getOrNull(trackIndex)?.id==track.id
        val origin=track.queueOrigin(record)
        val query=LyricQuery(track.id.removePrefix("yt-track-").takeIf { track.isRemoteTrack },
            track.title,track.artist ?: origin.artist,origin.title.takeUnless { it==track.title }.orEmpty(),seconds)
        richLyricsJob=viewModelScope.launch {
            val results=mutableMapOf<LyricsSource,RichLyrics>()
            fun receive(source:LyricsSource,result:RichLyrics?) {
                if(!stillCurrent())return
                if(result!=null)results[source]=result
                else results.remove(source)
                richLyrics=bestLyrics(results.values.toList(),lyricProviderOrder) ?: richLyrics
                richLyrics?.let {
                    val shared=richLyricLines(it)
                    shareTimedLyrics(track.id,shared.cues,shared.source,shared.priority)
                }
            }
            try {
                if(!force) {
                    val key=LyricLineKey(playbackScope(app),track.id,seconds)
                    val saved=withContext(Dispatchers.IO){offlineLyrics.read(key)}
                    if(saved!=null && stillCurrent())receive(saved.provider,saved)
                    if(saved?.hasWordTiming==true && stillCurrent())return@launch
                }
                lyricsAggregator.lookup(query,LyricsSource.defaults,force,::receive)
                // Legacy mirrors are only queried automatically if modern sources
                // fail to find word timing. No user-facing provider selection.
                if(stillCurrent() && richLyrics?.hasWordTiming!=true)
                    lyricsAggregator.lookup(query,setOf(LyricsSource.LYRICSPLUS),force,::receive)
            } catch(cancel:kotlinx.coroutines.CancellationException) { throw cancel }
            catch(error:Exception) { ErrorReporter.report("playback","word_lyrics",error) }
            finally { if(stillCurrent())richLyricsLoading=false }
        }
    }
    internal fun cancelWordLyricsLookup() {
        if(richLyricsLoading) {
            richLyricsGeneration++
            richLyricsJob?.cancel()
            richLyricsTrackId=null
            richLyricsLoading=false
        }
    }
    var remoteQueueTracks by mutableStateOf(emptyList<Track>()); private set
    var remoteQueueContinuation by mutableStateOf<String?>(null); private set
    var remoteQueueLoading by mutableStateOf(false); private set
    internal var remoteQueueError by mutableStateOf<String?>(null); private set
    internal val activeTrackIsRemote get()=currentRecord?.tracks?.getOrNull(trackIndex)?.isRemoteTrack==true
    internal val canLoadRecommendations get()=currentRecord?.takeUnless { it.isCuratedQueue }?.let { r ->
        r.tracks.getOrNull(trackIndex)?.let { it.isRemoteTrack && it.queueOrigin(r).kind==YouTubeKind.SONG }
    }==true
    private var queueEndpoint:YouTubeWatchEndpoint?=null
    internal fun retryQueueRecommendations() {
        if(!canLoadRecommendations || remoteQueueLoading) return
        suppressAutomaticQueue=false
        loadRemotePlaybackContext(force=true)
    }
    var remoteLyrics by mutableStateOf<String?>(null); private set
    private var nativeTimedLyrics by mutableStateOf<List<YouTubeTranscriptCue>>(emptyList())
    private var syncedLyrics by mutableStateOf<List<YouTubeTranscriptCue>>(emptyList())
    private var syncedTrackId by mutableStateOf<String?>(null)
    private var syncedJob: Job? = null
    private var syncedLoading by mutableStateOf(false)
    var remoteLyricsLoading by mutableStateOf(false); private set
    var remoteTranscriptLoading by mutableStateOf(false); private set
    private var transcriptTrackId by mutableStateOf<String?>(null)
    private var transcriptJob: Job? = null
    var remoteTranscript by mutableStateOf<List<YouTubeTranscriptCue>>(emptyList()); private set
    var remoteRelatedRecords by mutableStateOf(emptyList<Record>()); private set
    var remoteSearch by mutableStateOf(emptyList<Record>()); private set
    var remoteSearchLoading by mutableStateOf(false); private set
    var remoteSearchError by mutableStateOf<String?>(null); private set
    var searchContinuation by mutableStateOf<String?>(null); private set
    private data class SearchKey(val query: String, val kind: YouTubeKind?, val filter: String? = null)
    private val suggestionCache = CatalogCache<String, YouTubeSuggestions>(viewModelScope, 32, 3 * 60_000L)
    var searchSuggestions by mutableStateOf(YouTubeSuggestions(emptyList(), emptyList())); private set
    var suggestionQuery by mutableStateOf(""); private set
    private var suggestionGeneration = 0
    private data class DetailKey(val id: String, val params: String?)
    private fun homeScope() = "${youtubeSession.enabled}:${youtubeSession.revision}"
    private val homeSnapshots = HomeSnapshotStore(app.noBackupFilesDir, ::homeScope)
    private var restoredHomeScope: String? = null
    var homeSnapshotReady by mutableStateOf(false); private set
    private var exploreNeedsRefresh = false
    private var exploreGeneration = 0
    private val homeCache = CatalogCache<Unit, YouTubePage>(viewModelScope, 1, 5 * 60_000L)
    private val searchCache = CatalogCache<SearchKey, YouTubePage>(viewModelScope, 40, 3 * 60_000L)
    private val detailCache = CatalogCache<DetailKey, Record>(viewModelScope, 60, 15 * 60_000L)
    private val paletteCache = android.util.LruCache<String, List<Color>>(100)
    private var prefetchJob: Job? = null
    private var detailJob: Job? = null
    var recentSearches by mutableStateOf<List<String>>(emptyList()); private set
    fun rememberSearch(input:String) {
        recentSearches=updatedSearchHistory(recentSearches,input)
    }
    fun removeRecentSearch(value:String) { recentSearches=recentSearches.filterNot { it.equals(value,true) } }
    fun clearRecentSearches() { recentSearches=emptyList() }
    var searchInput by mutableStateOf("")
    var searchTab by mutableIntStateOf(5)
    var playlistSearchFilter by mutableIntStateOf(0); private set
    var displayedSearchQuery by mutableStateOf(""); private set
    var displayedSearchKind by mutableStateOf<YouTubeKind?>(null); private set
    var displayedSearchFilter by mutableStateOf<String?>(null); private set
    private var homeGeneration = 0
    private var browseGeneration = 0
    private var browseOrigin = Screen.HOME
    private var playbackExtrasTrackId by mutableStateOf<String?>(null)
    private var playbackExtrasJob: Job? = null
    private var playbackExtrasGeneration = 0L
    private var queueVideoId: String? = null
    private var searchGeneration = 0
    private var searchQuery = ""
    private var searchKind: YouTubeKind? = null
    private var activeSearchFilter: YouTubeSearchFilter? = null
    private var remoteKnown by mutableStateOf(readRemoteFavorites())
    val includesYouTube get() = true

    fun selectPlaylistSearchFilter(index: Int) {
        playlistSearchFilter = index.coerceIn(0, 1)
    }

    private fun invalidateRemoteCatalog() {
        // Continuations and personalized feeds belong to the old account context.
        homeGeneration++
        exploreGeneration++
        restoredHomeScope = null
        homeSnapshotReady = false
        exploreNeedsRefresh = false
        homeSnapshots.clear()
        searchGeneration++
        recentSearches=emptyList()
        prefetchJob?.cancel()
        detailJob?.cancel()
        pendingPlay?.cancel()
        homeCache.clear()
        searchCache.clear()
        suggestionCache.clear()
        suggestionGeneration++
        suggestionQuery = ""
        searchSuggestions = YouTubeSuggestions(emptyList(),emptyList())
        detailCache.clear()
        remoteHome = emptyList()
        remoteHomeSections = emptyList()
        remoteHomeLoading = false
        remoteHomeError = null
        homeContinuation = null
        homeMoreLoading = false
        remoteExplore = null
        remoteExploreLoading = false
        remoteExploreError = null
        likedPlaylistsGeneration++
        remoteLikedPlaylists = emptyList()
        remoteLikedPlaylistsLoading = false
        remoteLikedPlaylistsFailed = false
        remoteBrowse = null
        remoteBrowseTitle = ""
        remoteBrowseLoading = false
        remoteBrowseError = null
        browseGeneration++
        playbackExtrasJob?.cancel()
        closeSongMenu()
        queueGeneration++
        removedQueueIds.clear()
        playbackExtrasTrackId = null
        remoteQueueTracks = emptyList()
        remoteQueueContinuation = null
        remoteQueueLoading = false
        remoteQueueError = null
        queueEndpoint = null
        queueVideoId = null
        remoteLyrics = null
        nativeTimedLyrics = emptyList()
        richLyricsJob?.cancel()
        richLyricsTrackId=null
        richLyrics=null
        richLyricsGeneration++
        richLyricsLoading=false
        syncedJob?.cancel()
        syncedTrackId = null
        syncedLyrics = emptyList()
        syncedLoading = false
        remoteLyricsLoading = false
        transcriptJob?.cancel()
        transcriptTrackId = null
        remoteTranscriptLoading = false
        remoteTranscript = emptyList()
        remoteRelatedRecords = emptyList()
        remoteSearch = emptyList()
        remoteSearchLoading = false
        remoteSearchError = null
        searchContinuation = null
        remoteKnown = remoteKnown.filter { it.id in liked }
        closeQualityDetails()
        qualityRetryAfter.clear()
        youtubeAccountRevision = youtubeSession.revision
        resetSmartShuffle()
        speedDialPins=SpeedDialCodec.decode(homePrefs.getString(speedDialPreferenceKey(),null))
        moodTags=MoodTagsCodec.decode(homePrefs.getString(moodPreferenceKey(),null))
        dailyMixGeneration++;dailyMixSignature=null;dailyMixRecords=emptyList();dailyMixLoading=false;dailyMixDate=null
        clearListeningHistory()
    }

    private fun rememberRemote(items: List<Record>) {
        val known = remoteKnown.associateBy { it.id }.toMutableMap()
        items.forEach { item ->
            val old = known[item.id]
            known[item.id] = if (item.tracks.isEmpty() && old?.tracks?.isNotEmpty() == true) old else item
        }
        val pinned = known.values.filter { it.id in liked || it.id == currentRecord?.id || it.id == selected?.id }
        remoteKnown = (pinned + known.values.toList().takeLast(400)).distinctBy { it.id }
    }
    private fun detailKey(record: Record) = DetailKey(record.remoteId ?: record.id, record.remoteParams)

    private suspend fun fetchDetail(record: Record, force: Boolean = false): Record =
        detailCache.get(detailKey(record), force) { youtube.details(record) }

    private fun prefetchHome(records: List<Record>) {
        prefetchJob?.cancel()
        val revision = youtubeAccountRevision
        prefetchJob = viewModelScope.launch {
            // Limit speculative work. Existing requests are shared with actual navigation.
            val likely = records.filter { it.remoteKind == YouTubeKind.ALBUM || it.remoteKind == YouTubeKind.PLAYLIST }.take(2)
            for (record in likely) {
                if (revision != youtubeAccountRevision) break
                try { fetchDetail(record) }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { /* Actual navigation can retry; API errors are reported centrally. */ }
            }
        }
        viewModelScope.launch {
            for (record in records.take(5)) {
                if (revision != youtubeAccountRevision) break
                CoverMemory.load(app, record.artUri)
            }
        }
    }

    suspend fun loadRemoteHome(force: Boolean = false) {
        if (!includesYouTube) return
        val generation = ++homeGeneration
        val scope = homeScope()
        if (restoredHomeScope != scope) {
            remoteHomeLoading = remoteHome.isEmpty() && remoteHomeSections.isEmpty()
            val saved = withContext(Dispatchers.IO) {
                homeSnapshots.readHome(scope) to homeSnapshots.readExplore(scope)
            }
            if (generation != homeGeneration || scope != homeScope()) return
            restoredHomeScope = scope
            if (remoteHome.isEmpty() && (saved.first.records.isNotEmpty() || saved.first.sections.isNotEmpty())) {
                remoteHome = saved.first.records
                remoteHomeSections = saved.first.sections
                rememberRemote(saved.first.records)
            }
            if (remoteExplore == null && saved.second != null) {
                remoteExplore = saved.second
                exploreNeedsRefresh = true
            }
            homeSnapshotReady = true
        }
        val cached = homeCache.peek(Unit)
        if (cached != null && (cached.value.records.isNotEmpty() || cached.value.sections.isNotEmpty() || (remoteHome.isEmpty() && remoteHomeSections.isEmpty()))) {
            val retained=refreshLoadedHome(YouTubePage(remoteHome,homeContinuation,remoteHomeSections),cached.value)
            remoteHome = retained.records
            remoteHomeSections = retained.sections
            homeContinuation = retained.continuation
            rememberRemote(cached.value.records)
            if (cached.fresh && !force) {
                remoteHomeLoading = false
                remoteHomeError = null
                return
            }
        }
        remoteHomeLoading = remoteHome.isEmpty() && remoteHomeSections.isEmpty()
        remoteHomeError = null
        // Cached disk records have no reusable pagination token.
        homeContinuation = null
        homeMoreLoading = false
        try {
            val result = homeCache.get(Unit, force || (cached?.value?.records?.isEmpty() == true && remoteHome.isNotEmpty())) { youtube.home() }
            if (generation == homeGeneration && scope == homeScope()) {
                if (result.records.isNotEmpty() || result.sections.isNotEmpty() || (remoteHome.isEmpty() && remoteHomeSections.isEmpty())) {
                    val retained=if(force) result else refreshLoadedHome(
                        YouTubePage(remoteHome,homeContinuation,remoteHomeSections),result)
                    remoteHome = retained.records
                    remoteHomeSections = retained.sections
                    homeContinuation = retained.continuation
                    homeCache.put(Unit,retained)
                    rememberRemote(retained.records)
                    prefetchHome(result.records)
                    withContext(Dispatchers.IO) { homeSnapshots.saveHome(scope, retained) }
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (error: Exception) {
            ErrorReporter.report("catalog", "home", error)
            if (generation == homeGeneration && remoteHome.isEmpty()) remoteHomeError = error.message ?: "YouTube Music is unavailable."
        } finally { if (generation == homeGeneration) remoteHomeLoading = false }
    }

    fun loadMoreHome() {
        val token = homeContinuation ?: return
        if (homeMoreLoading || remoteHomeLoading || !includesYouTube) return
        val generation = homeGeneration
        val revision = youtubeAccountRevision
        val scope = homeScope()
        homeMoreLoading = true
        remoteHomeError = null
        viewModelScope.launch {
            try {
                val page = youtube.homeContinuation(token)
                if (generation == homeGeneration && revision == youtubeAccountRevision) {
                    val merged = (remoteHome + page.records).distinctBy { it.id }
                    remoteHome = merged
                    homeContinuation = page.continuation?.takeUnless { it == token }
                    remoteHomeSections = mergeHomeSections(remoteHomeSections, page.sections)
                    val combined = YouTubePage(merged, homeContinuation, remoteHomeSections)
                    homeCache.put(Unit, combined)
                    rememberRemote(page.records)
                    withContext(Dispatchers.IO) { homeSnapshots.saveHome(scope, combined) }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                ErrorReporter.report("catalog", "home_pagination", error)
                if (generation == homeGeneration) remoteHomeError = error.message ?: "Could not load more from YouTube Music."
            } finally { if (generation == homeGeneration) homeMoreLoading = false }
        }
    }

    suspend fun loadRemoteExplore(force: Boolean = false) {
        if (!includesYouTube || (!force && remoteExplore != null && !exploreNeedsRefresh)) return
        val generation = ++exploreGeneration
        val scope = homeScope()
        remoteExploreLoading = true
        remoteExploreError = null
        try {
            val page = youtube.explorePage()
            if (generation == exploreGeneration && scope == homeScope()) {
                if (page.newReleaseAlbums.isNotEmpty() || page.moodsAndGenres.isNotEmpty() || remoteExplore == null) {
                    remoteExplore = page
                    withContext(Dispatchers.IO) { homeSnapshots.saveExplore(scope, page) }
                }
                exploreNeedsRefresh = false
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (error: Exception) {
            ErrorReporter.report("catalog", "explore", error)
            if (generation == exploreGeneration && remoteExplore == null)
                remoteExploreError = error.message ?: "Explore is unavailable."
        } finally { if (generation == exploreGeneration) remoteExploreLoading = false }
    }

    fun openBrowse(endpoint: YouTubeEndpoint, title: String) {
        browseOrigin = screen
        remoteBrowseTitle = title
        remoteBrowse = null
        remoteBrowseError = null
        screen = Screen.BROWSE
        val generation = ++browseGeneration
        remoteBrowseLoading = true
        viewModelScope.launch {
            try {
                val page = youtube.artistItems(endpoint)
                if (generation == browseGeneration) {
                    remoteBrowse = page
                    rememberRemote(page.records)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                ErrorReporter.report("catalog", "browse_category", error)
                if (generation == browseGeneration) remoteBrowseError = error.message ?: "Could not load this category."
            } finally { if (generation == browseGeneration) remoteBrowseLoading = false }
        }
    }

    fun loadMoreBrowse() {
        val token = remoteBrowse?.continuation ?: return
        if (remoteBrowseLoading) return
        val generation = browseGeneration
        remoteBrowseLoading = true
        viewModelScope.launch {
            try {
                val page = youtube.artistItemsContinuation(token)
                if (generation == browseGeneration) {
                    val records = (remoteBrowse?.records.orEmpty() + page.records).distinctBy { it.id }
                    remoteBrowse = YouTubePage(records, page.continuation?.takeUnless { it == token })
                    rememberRemote(page.records)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                ErrorReporter.report("catalog", "browse_pagination", error)
                if (generation == browseGeneration) remoteBrowseError = error.message ?: "Could not load more records."
            } finally { if (generation == browseGeneration) remoteBrowseLoading = false }
        }
    }

    suspend fun loadLikedPlaylists() {
        if (!youtubeAccountConnected || remoteLikedPlaylistsLoading) return
        val generation=++likedPlaylistsGeneration
        val revision=youtubeAccountRevision
        fun current()=generation==likedPlaylistsGeneration && revision==youtubeAccountRevision && youtubeAccountConnected
        remoteLikedPlaylistsLoading = true
        remoteLikedPlaylistsFailed = false
        try {
            val playlists=youtube.likedPlaylists()
            if(current()) {
                remoteLikedPlaylists=playlists.distinctBy { it.id }
                rememberRemote(remoteLikedPlaylists)
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (error: Exception) {
            ErrorReporter.report("catalog", "liked_playlists", error)
            if(current())remoteLikedPlaylistsFailed=true
        }
        finally { if(generation==likedPlaylistsGeneration)remoteLikedPlaylistsLoading=false }
    }

    fun lyricsFor(trackId: String): String? = remoteLyrics.takeIf { playbackExtrasTrackId == trackId }
    fun captionsFor(trackId: String): List<YouTubeTranscriptCue> =
        nativeTimedLyrics.takeIf { playbackExtrasTrackId == trackId && it.isNotEmpty() }
            ?: syncedLyrics.takeIf { syncedTrackId == trackId && it.isNotEmpty() }
            ?: remoteTranscript.takeIf { transcriptTrackId == trackId }.orEmpty()
    fun timingSource(trackId:String): String = when {
        playbackExtrasTrackId==trackId && nativeTimedLyrics.isNotEmpty() -> "YouTube Music"
        syncedTrackId==trackId && syncedLyrics.isNotEmpty() -> "LRCLIB"
        else -> "YouTube captions"
    }
    fun syncedLoadingFor(trackId:String)=syncedTrackId==trackId && syncedLoading

    /**
     * Timed lyrics for share clips, fetched automatically from the same public
     * lyrics APIs used by the player. The user never uploads an LRC file.
     * Works for local and YouTube Music tracks, whether or not the track is
     * currently playing. Results are cached in [SharedLyricLines] for 15
     * minutes, scoped to the current account revision.
     *
     * Priority: already-loaded player lyrics (word-timed RichLyrics, then
     * native/synced/captions), shared cache, LyricsAggregator (Better Lyrics,
     * Paxsenix, Unison, SimpMusic, QQ, KuGou, then LyricsPlus mirrors),
     * LRCLIB synced lyrics, YouTube captions transcript, native YouTube Music
     * timed lyrics. Returns the cues and a short source label, or an empty
     * list with a null label when no timed lyrics are available.
     */
    suspend fun fetchClipLyrics(record: Record, track: Track): Pair<List<YouTubeTranscriptCue>, String?> {
        val seconds = when {
            track.id == currentRecord?.tracks?.getOrNull(trackIndex)?.id && duration in 1000L..3600000L ->
                ((duration + 500) / 1000).toInt()
            track.seconds in 1..3600 -> track.seconds
            else -> 0
        }
        if (seconds !in 1..3600) return Pair<List<YouTubeTranscriptCue>, String?>(emptyList(), null)
        val scope = playbackScope(app)
        // 1) Lyrics already loaded for the player (no extra network call).
        wordLyricsFor(track.id)?.let { rich ->
            val shared = richLyricLines(rich)
            if (shared.cues.isNotEmpty()) return shared.cues to shared.source
        }
        captionsFor(track.id).takeIf { it.isNotEmpty() }?.let { return it to timingSource(track.id) }
        // 2) Shared cache (populated by the player or a previous clip fetch).
        SharedLyricLines.get(LyricLineKey(scope, track.id, seconds))?.let { return it.cues to it.source }
        val origin = track.queueOrigin(record)
        val artist = track.artist ?: origin.artist
        // 3) LyricsAggregator: the same providers as the in-player word lyrics.
        val results = mutableMapOf<LyricsSource, RichLyrics>()
        try {
            lyricsAggregator.lookup(
                LyricQuery(track.id.removePrefix("yt-track-").takeIf { track.isRemoteTrack },
                    track.title, artist, origin.title.takeUnless { it == track.title }.orEmpty(), seconds),
                LyricsSource.defaults, false
            ) { source, result -> if (result != null) results[source] = result }
            if (bestLyrics(results.values.toList(), lyricProviderOrder)?.hasWordTiming != true) {
                lyricsAggregator.lookup(
                    LyricQuery(track.id.removePrefix("yt-track-").takeIf { track.isRemoteTrack },
                        track.title, artist, origin.title.takeUnless { it == track.title }.orEmpty(), seconds),
                    setOf(LyricsSource.LYRICSPLUS), false
                ) { source, result -> if (result != null) results[source] = result }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (error: Exception) { ErrorReporter.report("share_clip", "word_lyrics", error) }
        bestLyrics(results.values.toList(), lyricProviderOrder)?.let { rich ->
            val shared = richLyricLines(rich)
            SharedLyricLines.put(LyricLineKey(scope, track.id, seconds), shared)
            return shared.cues to shared.source
        }
        // 4) LRCLIB synced lyrics (same lookup as loadSyncedLyrics).
        try {
            val synced = lookupSyncedLyrics(track.title, artist, seconds)
            if (synced.isNotEmpty()) {
                SharedLyricLines.put(LyricLineKey(scope, track.id, seconds), LyricLines(synced, "LRCLIB", 25))
                return synced to "LRCLIB"
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (error: Exception) { ErrorReporter.report("share_clip", "synced_lyrics", error) }
        // 5) YouTube captions transcript, then native YouTube Music timed lyrics.
        if (track.isRemoteTrack) {
            val videoId = track.id.removePrefix("yt-track-")
            if (videoId.matches(Regex("[A-Za-z0-9_-]{11}"))) {
                try {
                    val cues = orderedPlaybackCues(youtube.transcript(videoId))
                    if (cues.isNotEmpty()) {
                        SharedLyricLines.put(LyricLineKey(scope, track.id, seconds), LyricLines(cues, "YouTube captions", 10))
                        return cues to "YouTube captions"
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (error: Exception) { ErrorReporter.report("share_clip", "transcript", error) }
                try {
                    val page = youtube.nextPage(YouTubeWatchEndpoint(videoId))
                    val native = orderedPlaybackCues(page.lyrics?.let { youtube.lyrics(it) }?.cues.orEmpty())
                    if (native.isNotEmpty()) {
                        SharedLyricLines.put(LyricLineKey(scope, track.id, seconds), LyricLines(native, "YouTube Music", 30))
                        return native to "YouTube Music"
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (error: Exception) { ErrorReporter.report("share_clip", "native_lyrics", error) }
            }
        }
        return Pair<List<YouTubeTranscriptCue>, String?>(emptyList(), null)
    }

    fun loadSyncedLyrics(force:Boolean=false) {
        val record=currentRecord ?: return
        val track=record.tracks.getOrNull(trackIndex) ?: return
        if(playbackExtrasTrackId==track.id && (remoteLyricsLoading || nativeTimedLyrics.isNotEmpty())) return
        if(syncedTrackId==track.id && (!force || syncedLoading)) return
        val seconds=if(duration in 1000L..3600000L) ((duration+500)/1000).toInt() else track.seconds
        if(seconds !in 1..3600) return
        syncedJob?.cancel()
        syncedTrackId=track.id
        syncedLyrics=emptyList()
        syncedLoading=true
        val revision=youtubeAccountRevision
        fun stillCurrent()=revision==youtubeAccountRevision && syncedTrackId==track.id &&
            currentRecord?.tracks?.getOrNull(trackIndex)?.id==track.id
        syncedJob=viewModelScope.launch {
            try {
                val result=lookupSyncedLyrics(track.title,track.artist ?: track.queueOrigin(record).artist,seconds)
                if(stillCurrent()) { syncedLyrics=result;shareTimedLyrics(track.id,result,"LRCLIB",25) }
            } catch(cancel:kotlinx.coroutines.CancellationException) { throw cancel }
            catch(error:Exception) { ErrorReporter.report("playback","synced_lyrics",error) }
            finally { if(stillCurrent()) syncedLoading=false }
        }
    }
    fun lyricsLoadingFor(trackId: String): Boolean = playbackExtrasTrackId == trackId && remoteLyricsLoading
    fun captionsLoadingFor(trackId: String): Boolean = transcriptTrackId == trackId && remoteTranscriptLoading

    fun loadRemotePlaybackContext(force: Boolean = false) {
        val record = currentRecord?.takeUnless { it.isDemo } ?: return
        val track = record.tracks.getOrNull(trackIndex)?.takeIf { it.isRemoteTrack } ?: return
        if (!force && playbackExtrasTrackId == track.id) return
        playbackExtrasTrackId = track.id
        remoteLyrics = null
        nativeTimedLyrics = emptyList()
        syncedJob?.cancel()
        syncedTrackId = null
        syncedLyrics = emptyList()
        syncedLoading = false
        remoteLyricsLoading = true
        if(transcriptTrackId != track.id) {
            transcriptJob?.cancel()
            transcriptTrackId = null
            remoteTranscript = emptyList()
            remoteTranscriptLoading = false
        }
        val revision = youtubeAccountRevision
        val generation = ++playbackExtrasGeneration
        fun stillCurrent() = generation == playbackExtrasGeneration && revision == youtubeAccountRevision &&
            playbackExtrasTrackId == track.id && currentRecord?.tracks?.getOrNull(trackIndex)?.id == track.id
        remoteQueueTracks = record.tracks
        val fillQueue=!record.isCuratedQueue && track.queueOrigin(record).kind==YouTubeKind.SONG && !suppressAutomaticQueue
        val queueRequest=queueGeneration
        if(fillQueue) {
            remoteQueueContinuation=null
            remoteQueueError=null
            remoteQueueLoading=true
        }
        if(!fillQueue) remoteQueueLoading=false
        playbackExtrasJob?.cancel()
        playbackExtrasJob = viewModelScope.launch {
            remoteRelatedRecords = emptyList()
            val videoId = track.id.removePrefix("yt-track-").takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) } ?: return@launch
            try {
                val page = youtube.nextPage(YouTubeWatchEndpoint(videoId))
                if (!stillCurrent()) return@launch
                if(fillQueue && queueRequest==queueGeneration && !suppressAutomaticQueue) {
                    queueVideoId=videoId
                    queueEndpoint=YouTubeWatchEndpoint(videoId)
                    remoteQueueContinuation=page.continuation
                    try {
                        // A MediaController can briefly expose its previous timeline after setMediaItems.
                        repeat(20) {
                            if(!stillCurrent() || queueRequest!=queueGeneration || suppressAutomaticQueue) return@launch
                            val active=currentRecord
                            val c=controller
                            if(active!=null && c!=null && !queueMatches(c,active)) delay(50)
                        }
                        appendRemoteQueue(record,page.tracks)
                        if(currentRecord?.tracks?.size?.let { it<=trackIndex+1 }==true) {
                            val next=page.automix?.takeUnless { it==queueEndpoint }
                            val extra=try {
                                when {
                                    next!=null -> youtube.nextPage(next)
                                    page.continuation!=null -> youtube.nextPage(YouTubeWatchEndpoint(videoId),page.continuation)
                                    else -> null
                                }
                            } catch(cancel:kotlinx.coroutines.CancellationException) { throw cancel }
                            catch(error:Exception) {
                                ErrorReporter.report("playback","queue_mix",error)
                                null
                            }
                            if(!stillCurrent() || queueRequest!=queueGeneration || suppressAutomaticQueue) return@launch
                            if(extra!=null) {
                                queueEndpoint=extra.endpoint ?: queueEndpoint
                                remoteQueueContinuation=extra.continuation
                                appendRemoteQueue(record,extra.tracks)
                            }
                        }
                        // Use the provider's related-song shelf if a generated queue isn't available.
                        if(currentRecord?.tracks?.size?.let { it<=trackIndex+1 }==true && page.related!=null) {
                            val related=youtube.related(page.related).records
                            if(!stillCurrent() || queueRequest!=queueGeneration || suppressAutomaticQueue) return@launch
                            remoteRelatedRecords=related
                            appendRemoteQueue(record,related.filter { it.remoteKind==YouTubeKind.SONG }.flatMap { it.tracks })
                        }
                        if(currentRecord?.tracks?.size?.let { it<=trackIndex+1 }==true)
                            remoteQueueError="No upcoming recommendations returned."
                    } catch(cancel:kotlinx.coroutines.CancellationException) { throw cancel }
                    catch(error:Exception) {
                        if(stillCurrent() && queueRequest==queueGeneration) remoteQueueError="Couldn't load recommendations."
                        ErrorReporter.report("playback","queue_recommendations",error)
                    } finally {
                        if(stillCurrent() && queueRequest==queueGeneration) remoteQueueLoading=false
                    }
                }
                val lyrics = page.lyrics?.let { youtube.lyrics(it) }
                if (!stillCurrent()) return@launch
                remoteLyrics = lyrics?.plain
                nativeTimedLyrics = lyrics?.cues.orEmpty()
                shareTimedLyrics(track.id,nativeTimedLyrics,"YouTube Music",30)
                remoteLyricsLoading = false
                page.related?.takeIf { remoteRelatedRecords.isEmpty() }?.let { endpoint ->
                    val related = youtube.related(endpoint).records
                    if(stillCurrent()) remoteRelatedRecords = related
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                ErrorReporter.report("playback", "queue_context", error)
                if(stillCurrent() && fillQueue && queueRequest==queueGeneration) remoteQueueError="Couldn't load recommendations."
            }
            finally {
                if(stillCurrent()) {
                    remoteLyricsLoading=false
                    if(queueRequest==queueGeneration) remoteQueueLoading=false
                }
            }
        }
    }

    private fun appendRemoteQueue(record: Record, tracks: List<Track>) {
        val current = currentRecord?.takeIf { it.id == record.id } ?: return
        val c=controller ?: return
        if (!queueMatches(c,current)) return
        val known = current.tracks.mapTo(mutableSetOf()) { it.id }
        val additions = tracks.asSequence().filter { it.id.startsWith("yt-track-") && it.id !in removedQueueIds && known.add(it.id) }
            .mapNotNull { t ->
                val song=SongMenuTarget(record,t).song
                val entry=song.tracks.single().withQueueOrigin(song)
                playbackItem(app,song,entry)?.let { entry to it }
            }
            .take((150-current.tracks.size).coerceAtLeast(0)).toList()
        if (additions.isEmpty()) return
        updateQueue(current,current.tracks + additions.map { it.first }) { c.addMediaItems(additions.map { it.second }) }
    }

    fun loadMoreRemoteQueue() {
        val continuation = remoteQueueContinuation ?: return
        val videoId = queueVideoId ?: return
        if (remoteQueueLoading) return
        val trackId = playbackExtrasTrackId
        val generation=queueGeneration
        val revision=youtubeAccountRevision
        remoteQueueLoading = true
        viewModelScope.launch {
            try {
                val page = youtube.nextPage(queueEndpoint ?: YouTubeWatchEndpoint(videoId), continuation)
                if (generation!=queueGeneration || revision!=youtubeAccountRevision || trackId != playbackExtrasTrackId) return@launch
                currentRecord?.let { appendRemoteQueue(it, page.tracks) }
                remoteQueueContinuation = page.continuation?.takeUnless { it == continuation }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) { ErrorReporter.report("playback", "queue_pagination", error); message="Could not load more queue" }
            finally { if(generation==queueGeneration) remoteQueueLoading = false }
        }
    }

    private fun queueMatches(c:MediaController,record:Record):Boolean =
        c.mediaItemCount==record.tracks.size && record.tracks.indices.all { c.getMediaItemAt(it).mediaId==record.tracks[it].id }

    private fun updateQueue(record:Record, tracks:List<Track>, change:()->Unit):Boolean {
        val updated=record.copy(tracks=tracks)
        currentRecord=updated
        remoteQueueTracks=tracks
        return try { change(); sync(); true }
        catch(error:Exception) {
            currentRecord=record; remoteQueueTracks=record.tracks; sync()
            ErrorReporter.report("playback","queue_edit",error)
            message="Could not edit the queue."
            false
        }
    }

    internal fun playQueueIndex(index:Int) {
        val c=controller ?: return
        val r=currentRecord ?: return
        if (!queueMatches(c,r) || index !in r.tracks.indices) return
        c.seekToDefaultPosition(index)
        if(c.playbackState==Player.STATE_IDLE) c.prepare()
        c.play()
        sync()
    }

    internal fun moveQueueItem(from:Int,to:Int):Boolean {
        val c=controller ?: return false
        val r=currentRecord ?: return false
        if(!queueMatches(c,r)) return false
        val tracks=moveUpcoming(r.tracks,c.currentMediaItemIndex,from,to) ?: return false
        resetSmartShuffle()
        return updateQueue(r,tracks) {
            c.shuffleModeEnabled=false
            c.moveMediaItem(from,to)
        }
    }

    internal fun removeQueueItem(index:Int) {
        val c=controller ?: return
        val r=currentRecord ?: return
        if(!queueMatches(c,r) || index !in r.tracks.indices || index<=c.currentMediaItemIndex) return
        removedQueueIds.add(r.tracks[index].id)
        if(!updateQueue(r,r.tracks.filterIndexed { i,_->i!=index }) { c.removeMediaItem(index) })
            removedQueueIds.remove(r.tracks[index].id)
    }

    internal fun clearUpcomingQueue() {
        val c=controller ?: return
        val r=currentRecord ?: return
        if(!queueMatches(c,r)) return
        resetSmartShuffle()
        val first=c.currentMediaItemIndex+1
        if(first in r.tracks.indices) {
            if(!updateQueue(r,r.tracks.take(first)) { c.removeMediaItems(first,c.mediaItemCount) }) return
            removedQueueIds.addAll(r.tracks.drop(first).map { it.id })
        }
        remoteQueueContinuation=null
        remoteQueueError=null
        queueGeneration++
        remoteQueueLoading=false
        // Do not silently repopulate an explicitly cleared queue from an in-flight request.
        suppressAutomaticQueue=true
    }

    private var suppressAutomaticQueue=false
    /** Queue picker searches independently of the main Search screen. */
    internal suspend fun searchQueueSongs(query:String,online:Boolean):List<Record> {
        val term=query.trim().take(200)
        if(!online) return localRecords.filter { it.tracks.size==1 &&
            (term.isBlank() || it.title.contains(term,true) || it.artist.contains(term,true)) }.take(40)
        val revision=youtubeAccountRevision
        val cached=(records + remoteHome + remoteRelatedRecords).filter {
            it.remoteKind==YouTubeKind.SONG && it.tracks.size==1 && !it.isDemo &&
            (term.isBlank() || it.title.contains(term,true) || it.artist.contains(term,true))
        }.distinctBy { it.id }
        if(term.isBlank()) return cached.take(40)
        val page=youtube.search(term,YouTubeKind.SONG)
        if(revision!=youtubeAccountRevision) return emptyList()
        return (page.records + cached).filter { it.remoteKind==YouTubeKind.SONG && it.tracks.size==1 }
            .distinctBy { it.id }.take(40)
    }

    internal fun enqueueSong(target:SongMenuTarget,next:Boolean) {
        val c=controller ?: run { message="Playback is starting. Try again."; return }
        val song=target.song
        val track=song.tracks.single().withQueueOrigin(song)
        val r=currentRecord
        if(r==null || c.mediaItemCount==0) { play(song); return }
        if(!queueMatches(c,r)) { message="Queue is updating. Try again."; return }
        val existing=r.tracks.indexOfFirst { it.id==track.id }
        if(existing>=0) {
            if(next && existing>c.currentMediaItemIndex+1) {
                if(moveQueueItem(existing,c.currentMediaItemIndex+1)) message="Moved to Play next"
            } else message="Song is already in the queue"
            return
        }
        if(r.tracks.size>=150) { message="Queue is full (150 tracks)."; return }
        val item=playbackItem(app,if(r.isNativePlaylist)r else song,track) ?: run { message="Track is unavailable."; return }
        val at=if(next) c.currentMediaItemIndex+1 else r.tracks.size
        if(at !in 0..r.tracks.size) return
        removedQueueIds.remove(track.id)
        val tracks=r.tracks.toMutableList().apply { add(at,track) }
        if(next)resetSmartShuffle()
        if(updateQueue(r,tracks) {
            if(next) c.shuffleModeEnabled=false
            c.addMediaItem(at,item)
        }) message=if(next)"Playing next" else "Added to queue"
    }

    fun loadTranscript(force: Boolean = false) {
        val track = currentRecord?.tracks?.getOrNull(trackIndex) ?: return
        val videoId = track.id.removePrefix("yt-track-").takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) } ?: return
        if(transcriptTrackId==track.id && (!force || remoteTranscriptLoading)) return
        transcriptJob?.cancel()
        transcriptTrackId=track.id
        remoteTranscript=emptyList()
        remoteTranscriptLoading=true
        val revision=youtubeAccountRevision
        fun stillCurrent() = revision==youtubeAccountRevision && transcriptTrackId==track.id &&
            currentRecord?.tracks?.getOrNull(trackIndex)?.id==track.id
        transcriptJob=viewModelScope.launch {
            try {
                val cues=youtube.transcript(videoId)
                if(stillCurrent()) { remoteTranscript=orderedPlaybackCues(cues);shareTimedLyrics(track.id,remoteTranscript,"YouTube captions",10) }
            }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) { ErrorReporter.report("playback", "transcript", error) }
            finally { if(stillCurrent()) remoteTranscriptLoading=false }
        }
    }

    fun playRemoteTrack(track: Track) {
        val record = currentRecord ?: return
        val existingIndex = record.tracks.indexOfFirst { it.id == track.id }
        if (existingIndex >= 0) {
            play(record, existingIndex)
            return
        }
        val videoId = track.id.removePrefix("yt-track-").takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) } ?: return
        play(Record(
            id = "yt-song-$videoId", title = track.title, artist = record.artist, source = Source.YOUTUBE,
            genre = "Song", artUri = record.artUri, tracks = listOf(track), remoteKind = YouTubeKind.SONG, remoteId = videoId
        ))
    }

    fun playRemoteEndpoint(endpoint: YouTubeWatchEndpoint,playlist:Record?=null) {
        pendingPlay?.cancel()
        pendingPlay = viewModelScope.launch {
            try {
                val page = youtube.nextPage(endpoint)
                val tracks = page.tracks.distinctBy { it.id }
                val first = tracks.firstOrNull() ?: throw IllegalStateException("YouTube Music returned an empty radio queue.")
                val videoId = first.id.removePrefix("yt-track-")
                val source = currentRecord ?: selected
                val record = playlist?.takeIf { it.remoteKind==YouTubeKind.PLAYLIST }
                    ?.copy(tracks=tracks) ?: Record(
                    id = "yt-radio-$videoId", title = page.title ?: source?.title ?: first.title, artist = source?.artist ?: first.artist.orEmpty(),
                    source = Source.YOUTUBE, genre = "Radio", artUri = source?.artUri ?: first.artUri, tracks = tracks,
                    remoteKind = YouTubeKind.SONG, remoteId = videoId
                )
                rememberRemote(listOf(record))
                startPlayback(record, page.currentIndex ?: 0, false)
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                ErrorReporter.report("playback", "radio_queue", error)
                message = error.message ?: "Could not start this radio mix."
            }
        }
    }

    suspend fun loadSearchSuggestions(input: String) {
        val query = input.trim().take(200)
        val generation = ++suggestionGeneration
        suggestionQuery = query
        searchSuggestions = YouTubeSuggestions(emptyList(),emptyList())
        if (!includesYouTube || query.length < 2) return
        val cached = suggestionCache.peek(query)
        if (cached != null) {
            searchSuggestions = cached.value
            if (cached.fresh) return
        }
        try {
            if (cached == null) delay(180)
            val result = suggestionCache.get(query) { youtube.suggestions(query) }
            if (generation == suggestionGeneration) {
                searchSuggestions = result
                rememberRemote(result.records)
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { /* Suggestions are optional; normal search remains usable. */ }
    }

    suspend fun loadRemoteSearch(
        query: String, kind: YouTubeKind?, force: Boolean = false, filter: YouTubeSearchFilter? = null
    ) {
        val generation = ++searchGeneration
        val key = SearchKey(query.trim(), kind, filter?.value)
        searchQuery = key.query; searchKind = kind; activeSearchFilter = filter
        displayedSearchQuery = key.query; displayedSearchKind = kind
        displayedSearchFilter = filter?.value
        remoteSearchError = null
        if (!includesYouTube) {
            remoteSearch = emptyList(); searchContinuation = null; remoteSearchLoading = false; return
        }
        val cached = searchCache.peek(key)
        remoteSearch = cached?.value?.records.orEmpty()
        searchContinuation = cached?.value?.continuation
        remoteSearchLoading = cached?.fresh != true || force
        if (cached?.fresh == true && !force) return
        try {
            // Debounce only network misses; cached searches appear without delay.
            if (cached == null && key.query.isNotBlank()) delay(300)
            val page = searchCache.get(key, force) {
                if (key.query.isBlank()) youtube.explore(kind)
                else if (filter != null) youtube.searchFiltered(key.query, filter)
                else youtube.search(key.query, kind)
            }
            if (generation == searchGeneration) {
                remoteSearch = page.records; searchContinuation = page.continuation; rememberRemote(page.records)
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (error: Exception) {
            ErrorReporter.report("catalog", "search", error)
            if (generation == searchGeneration && remoteSearch.isEmpty()) remoteSearchError = error.message ?: "Search unavailable."
        } finally { if (generation == searchGeneration) remoteSearchLoading = false }
    }

    fun loadMoreRemote() {
        val token = searchContinuation ?: return
        if (remoteSearchLoading || !includesYouTube) return
        val generation = searchGeneration
        val query = searchQuery; val kind = searchKind
        remoteSearchLoading = true; remoteSearchError = null
        viewModelScope.launch {
            try {
                val page = if (query.isBlank()) youtube.explore(kind, token)
                    else if (activeSearchFilter != null) youtube.searchFiltered(query, activeSearchFilter, token)
                    else youtube.search(query, kind, token)
                if (generation == searchGeneration) {
                    remoteSearch = (remoteSearch + page.records).distinctBy { it.id }
                    searchContinuation = page.continuation?.takeUnless { it == token }
                    searchCache.put(SearchKey(query, kind, activeSearchFilter?.value), YouTubePage(remoteSearch, searchContinuation))
                    rememberRemote(page.records)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                ErrorReporter.report("catalog", "pagination", error)
                if (generation == searchGeneration) remoteSearchError = error.message ?: "Could not load further results."
            } finally { if (generation == searchGeneration) remoteSearchLoading = false }
        }
    }
    private fun saveRemoteFavorites() {
        val array = JSONArray()
        remoteKnown.filter { it.id in liked }.forEach { record ->
            array.put(JSONObject().put("id", record.id).put("title", record.title).put("artist", record.artist)
                .put("genre", record.genre).put("kind", record.remoteKind?.name).put("remoteId", record.remoteId)
                .put("params", record.remoteParams).put("art", record.artUri).put("destinations",record.tracks.firstOrNull()?.destinations?.encode()))
        }
        prefs.edit().putString("remoteFavorites", array.toString()).apply()
    }
    private fun readRemoteFavorites(): List<Record> = runCatching {
        val array = JSONArray(prefs.getString("remoteFavorites", "[]"))
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val kind = runCatching { YouTubeKind.valueOf(o.getString("kind")) }.getOrNull() ?: return@mapNotNull null
            val id = o.getString("remoteId")
            val tracks = if (kind == YouTubeKind.SONG) listOf(Track(o.getString("title"), 0,
                "https://music.youtube.com/watch?v=$id", "yt-track-$id",destinations=SongDestinations.decode(o.optJSONObject("destinations")))) else emptyList()
            Record(o.getString("id"), o.getString("title"), o.getString("artist"), Source.YOUTUBE, o.getString("genre"),
                artUri = o.optString("art").ifBlank { null }, tracks = tracks, remoteKind = kind,
                remoteId = id, remoteParams = o.optString("params").ifBlank { null })
        }
    }.getOrDefault(emptyList())
    var localRecords by mutableStateOf(readLocal()); private set
    internal var nativePlaylists by mutableStateOf(NativePlaylistCodec.decode(prefs.getString("native_playlists",null))); private set
    internal val nativePlaylistRecords get()=nativePlaylists.map { it.asRecord(localRecords) }
    private fun savePlaylists(next:List<NativePlaylist>):Boolean {
        val encoded=NativePlaylistCodec.encode(next)
        if(encoded.length>PLAYLIST_STORAGE_LIMIT) { message="Playlist storage is full.";return false }
        nativePlaylists=next
        prefs.edit().putString("native_playlists",encoded).apply()
        selected?.takeIf { it.isNativePlaylist }?.let { r ->
            next.firstOrNull { it.id==r.id }?.let { selected=it.asRecord(localRecords) }
        }
        return true
    }
    internal fun saveMix(record:Record):Boolean {
        if(!record.isGeneratedMix || record.tracks.isEmpty())return false
        if(nativePlaylists.size>=PLAYLIST_LIMIT) { message="Playlist limit reached.";return false }
        val tracks=record.tracks.mapNotNull { playlistTrack(SongMenuTarget(record,it)) }.distinctBy{it.id}.take(PLAYLIST_TRACK_LIMIT)
        if(tracks.isEmpty())return false
        val p=NativePlaylist("vesper-playlist-"+UUID.randomUUID(),record.title,
            "Saved from Vesper mixes",tracks=tracks)
        return savePlaylists(listOf(p)+nativePlaylists).also { if(it)message="Mix saved as a playlist" }
    }
    internal fun createPlaylist(title:String,description:String="",song:SongMenuTarget?=null):String? {
        val name=title.trim().take(100)
        if(name.isBlank())return null
        if(nativePlaylists.size>=PLAYLIST_LIMIT) { message="Playlist limit reached ($PLAYLIST_LIMIT).";return null }
        var p=NativePlaylist("vesper-playlist-"+UUID.randomUUID(),name,description.trim().take(1000))
        if(song!=null) {
            val entry=playlistTrack(song) ?: run { message="This song cannot be added.";return null }
            p=p.add(entry) ?: return null
        }
        if(!savePlaylists(listOf(p)+nativePlaylists))return null
        message=if(song==null)"Playlist created" else "Added to "+name
        return p.id
    }
    internal fun renamePlaylist(id:String,title:String,description:String):Boolean {
        val name=title.trim().take(100)
        if(name.isBlank() || nativePlaylists.none { it.id==id })return false
        return savePlaylists(nativePlaylists.map { if(it.id==id)it.copy(title=name,description=description.trim().take(1000)) else it })
    }
    private fun playlistTrack(target:SongMenuTarget):Track? {
        val song=target.song
        // Store each song's own identity, never a signed media URL or album container.
        val t=song.tracks.single().copy(origin=null)
        if(t.isRemoteTrack && !t.id.removePrefix("yt-track-").matches(Regex("[A-Za-z0-9_-]{11}")))return null
        if(!t.isRemoteTrack && (!t.id.startsWith("local-") ||
            !(t.uri.startsWith("content://") || t.uri.startsWith("file://"))))return null
        return t.copy(uri=if(t.isRemoteTrack)"https://music.youtube.com/watch?v="+t.id.removePrefix("yt-track-") else t.uri)
            .withQueueOrigin(song)
    }
    internal fun addPlaylistSong(id:String,target:SongMenuTarget):Boolean {
        val p=nativePlaylists.firstOrNull { it.id==id } ?: return false
        val t=playlistTrack(target) ?: run { message="This song cannot be added.";return false }
        if(p.tracks.any { it.id==t.id }) { message="Already in "+p.title;return false }
        val next=p.add(t) ?: run { message="Playlist is full ($PLAYLIST_TRACK_LIMIT songs).";return false }
        return savePlaylists(nativePlaylists.map { if(it.id==id)next else it }).also { if(it)message="Added to "+p.title }
    }
    internal fun removePlaylistSong(id:String,trackId:String) {
        savePlaylists(nativePlaylists.map { if(it.id==id)it.remove(trackId) else it })
    }
    internal fun movePlaylistSong(id:String,from:Int,to:Int):Boolean {
        val p=nativePlaylists.firstOrNull { it.id==id } ?: return false
        val next=p.move(from,to) ?: return false
        return savePlaylists(nativePlaylists.map { if(it.id==id)next else it })
    }
    internal fun deletePlaylist(id:String) {
        if(!savePlaylists(nativePlaylists.filterNot { it.id==id }))return
        if(selected?.id==id) { back();selected=null }
        message="Playlist deleted"
    }
    internal var playlistSyncBusy by mutableStateOf(false); private set
    internal var playlistTransferBusy by mutableStateOf(false); private set
    internal fun canRefreshPlaylist(id:String):Boolean =
        youtubeAccountConnected && nativePlaylists.any { it.id==id && it.linkedPlaylist!=null && it.linkedScope==playbackScope(app) }
    internal fun syncYoutubePlaylist(record:Record) {
        val id=record.remoteId?.removePrefix("VL")?.takeIf(::validYoutubePlaylistId) ?: return
        if(record.remoteKind!=YouTubeKind.PLAYLIST)return
        if(!youtubeAccountConnected) { message="Connect YouTube Music to sync playlists.";return }
        pullPlaylist(id,record.title)
    }
    internal fun refreshLinkedPlaylist(id:String) {
        val p=nativePlaylists.firstOrNull { it.id==id } ?: return
        val remote=p.linkedPlaylist ?: return
        if(!canRefreshPlaylist(id)) { message="Open the original playlist with its connected account to sync again.";return }
        pullPlaylist(remote,p.title,id)
    }
    private fun pullPlaylist(remoteId:String,fallbackName:String,targetId:String?=null) {
        if(playlistSyncBusy || !youtubeAccountConnected)return
        val scope=playbackScope(app)
        val revision=youtubeAccountRevision
        playlistSyncBusy=true
        viewModelScope.launch {
            try {
                fun current()=revision==youtubeAccountRevision && scope==playbackScope(app) && youtubeAccountConnected
                val initial=youtube.playlist(remoteId)
                if(!current())return@launch
                val entries=initial.tracks.toMutableList()
                var token=initial.continuation
                val seen=mutableSetOf<String>()
                var partial=false
                while(token!=null && entries.distinctBy { it.id }.size<PLAYLIST_TRACK_LIMIT && seen.size<5) {
                    val next=token
                    if(!seen.add(next)) { partial=true;break }
                    val page=try { youtube.playlistContinuation(next) }
                        catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                        catch(_:Exception){partial=true;break}
                    if(!current())return@launch
                    entries+=page.records.flatMap { it.tracks }
                    token=page.continuation
                }
                if(token!=null)partial=true
                val remoteRecord=initial.record.copy(tracks=entries)
                val songs=entries.mapNotNull { t -> playlistTrack(SongMenuTarget(remoteRecord,t)) }
                    .filter { it.isRemoteTrack }.distinctBy { it.id }
                if(songs.isEmpty() && partial) { message="Couldn't sync playlist tracks.";return@launch }
                val existing=if(targetId!=null)nativePlaylists.firstOrNull { it.id==targetId &&
                    it.linkedPlaylist==remoteId && it.linkedScope==scope } ?: return@launch
                    else nativePlaylists.firstOrNull { it.linkedPlaylist==remoteId && it.linkedScope==scope }
                if(existing==null && nativePlaylists.size>=PLAYLIST_LIMIT) { message="Playlist limit reached.";return@launch }
                val merged=mergePlaylistTracks(existing?.tracks.orEmpty(),songs)
                val added=merged.size-(existing?.tracks?.size ?: 0)
                val result=(existing ?: NativePlaylist("vesper-playlist-"+UUID.randomUUID(),
                    initial.record.title.trim().take(100).ifBlank { fallbackName.take(100) },
                    cover=normalizedArtworkUrl(initial.record.artUri))).copy(
                    tracks=merged,linkedPlaylist=remoteId,linkedScope=scope,lastSync=System.currentTimeMillis())
                val next=if(existing==null)listOf(result)+nativePlaylists else nativePlaylists.map{if(it.id==result.id)result else it}
                if(savePlaylists(next))message="Synced $added new songs"+if(partial || merged.size>=PLAYLIST_TRACK_LIMIT)" · limited to $PLAYLIST_TRACK_LIMIT tracks / available pages" else ""
            } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
            catch(error:Exception) { ErrorReporter.report("library","playlist_sync",error);message="Couldn't sync playlist." }
            finally { playlistSyncBusy=false }
        }
    }
    internal fun importPlaylistFile(uri:Uri) {
        if(playlistTransferBusy)return
        if(nativePlaylists.size>=PLAYLIST_LIMIT) { message="Playlist limit reached.";return }
        playlistTransferBusy=true
        val local=localRecords.toList()
        viewModelScope.launch {
            try {
                val imported=withContext(Dispatchers.IO) {
                    val name=app.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)
                        ?.use { if(it.moveToFirst())it.getString(0) else null }?.substringBeforeLast(".") ?: "Imported playlist"
                    val raw=app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                        val out=StringBuilder();val buffer=CharArray(4096)
                        while(true) { val n=reader.read(buffer);if(n<0)break
                            if(out.length+n>PLAYLIST_STORAGE_LIMIT)error("Playlist file too large")
                            out.append(buffer,0,n)
                        }
                        out.toString()
                    } ?: error("Unreadable playlist file")
                    PlaylistTransfer.decode(raw,local,name)
                }
                if(imported==null) { message="No supported songs or playlist format found.";return@launch }
                if(nativePlaylists.size>=PLAYLIST_LIMIT) { message="Playlist limit reached.";return@launch }
                if(savePlaylists(listOf(imported.playlist)+nativePlaylists)) {
                    message="Imported ${imported.playlist.tracks.size} songs"+if(imported.skipped>0)" · ${imported.skipped} skipped (unmatched, duplicate or over limit)" else ""
                }
            } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
            catch(error:Exception){ErrorReporter.report("library","playlist_import",error);message="Couldn't import playlist file."}
            finally { playlistTransferBusy=false }
        }
    }
    internal fun exportPlaylistFile(id:String,uri:Uri,m3u:Boolean=false) {
        val p=nativePlaylists.firstOrNull { it.id==id } ?: return
        if(playlistTransferBusy)return
        playlistTransferBusy=true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val text=if(m3u)PlaylistTransfer.encodeM3u(p) else PlaylistTransfer.encode(p)
                    app.contentResolver.openOutputStream(uri,"wt")?.bufferedWriter()?.use { it.write(text) }
                        ?: error("Couldn't open destination")
                }
                message=if(m3u)"Exported online songs" else "Playlist exported"
            } catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
            catch(error:Exception){ErrorReporter.report("library","playlist_export",error);message="Couldn't export playlist."}
            finally { playlistTransferBusy=false }
        }
    }
    private fun setPlaylistCover(record:Record,uri:Uri) {
        viewModelScope.launch {
            val art=withContext(Dispatchers.IO) { runCatching {
                val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
                app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,bounds) }
                if(bounds.outWidth<=0 || bounds.outHeight<=0)error("Invalid image")
                var sample=1
                while(maxOf(bounds.outWidth,bounds.outHeight)/sample>1024)sample*=2
                val bitmap=app.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it,null,BitmapFactory.Options().apply { inSampleSize=sample })
                } ?: error("Invalid image")
                val temp=File(app.filesDir,"${record.id}-cover-${UUID.randomUUID()}.tmp")
                try {
                    temp.outputStream().use { if(!bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,88,it))error("Image conversion failed") }
                    val final=File(app.filesDir,"${record.id}-cover-${UUID.randomUUID()}.jpg")
                    if(!temp.renameTo(final))error("Image save failed")
                    Uri.fromFile(final).toString()
                } finally { bitmap.recycle();temp.delete() }
            }.getOrNull() }
            if(art==null) { message="Couldn't load playlist artwork.";return@launch }
            val p=nativePlaylists.firstOrNull { it.id==record.id } ?: return@launch
            if(savePlaylists(nativePlaylists.map { if(it.id==p.id)it.copy(cover=art) else it })) {
                p.cover?.takeIf { it.startsWith("file://") }?.let { old ->
                    Uri.parse(old).path?.let(::File)?.takeIf { it.parentFile==app.filesDir && it.name.startsWith(p.id+"-cover-") }?.delete()
                }
            }
        }
    }
    val records get() = (localRecords + remoteKnown).filterNot { it.isDemo }.distinctBy { it.id }
    var liked by mutableStateOf(prefs.getStringSet("liked", emptySet())!!.filterNot { it.startsWith("demo-") }.toSet()); private set
    // Ignore old saved Spotify/Both selections. YouTube Music is the only remote provider.
    val source: Source get() = Source.YOUTUBE
    private val homePrefs = app.getSharedPreferences("home_layout",0)
    internal var homePreferences by mutableStateOf(HomePreferences.decode(homePrefs.getString("settings",null))); private set
    internal fun updateHomePreferences(value:HomePreferences) {
        homePreferences=value
        homePrefs.edit().putString("settings",value.encode()).apply()
    }
    private fun speedDialPreferenceKey()="speed_dial_"+playbackScope(app)
    internal var speedDialPins by mutableStateOf(SpeedDialCodec.decode(homePrefs.getString(speedDialPreferenceKey(),null)));private set
    internal val speedDialRecords get():List<Record> {
        val available=(remoteHome+records+nativePlaylistRecords+localRecords).associateBy{it.id}
        return speedDialPins.mapNotNull{it.resolve(available)}
    }
    internal fun isPinned(record:Record)=speedDialPins.any{it.id==record.id}
    private fun saveSpeedDial(next:List<SpeedDialPin>) {
        speedDialPins=next
        homePrefs.edit().putString(speedDialPreferenceKey(),SpeedDialCodec.encode(next)).apply()
    }
    internal fun toggleSpeedDial(record:Record) {
        if(isPinned(record)){saveSpeedDial(speedDialPins.filterNot{it.id==record.id});message="Removed from Speed Dial";return}
        val pin=speedDialPin(record) ?: run{message="This item cannot be pinned.";return}
        if(speedDialPins.size>=SPEED_DIAL_LIMIT){message="Speed Dial is full (24 items).";return}
        saveSpeedDial(speedDialPins+pin)
        updateHomePreferences(homePreferences.copy(hidden=homePreferences.hidden-SPEED_DIAL_KEY,
            order=if(SPEED_DIAL_KEY in homePreferences.order)homePreferences.order else listOf(SPEED_DIAL_KEY)+homePreferences.order))
        message="Pinned to Speed Dial"
    }
    internal fun moveSpeedDial(id:String,to:String){saveSpeedDial(speedDialPins.movePin(id,to))}
    internal fun unpinSpeedDial(id:String){saveSpeedDial(speedDialPins.filterNot{it.id==id})}
    internal fun pruneUnavailableSpeedDial() {
        val available=(localRecords+nativePlaylistRecords).mapTo(mutableSetOf()){it.id}
        val next=speedDialPins.filter{it.remote!=null || it.id in available}
        if(next!=speedDialPins)saveSpeedDial(next)
    }
    internal var dailyMixRecords by mutableStateOf<List<Record>>(emptyList());private set
    internal var dailyMixLoading by mutableStateOf(false);private set
    internal var dailyMixDate by mutableStateOf<LocalDate?>(null);private set
    private var dailyMixGeneration=0L
    private var dailyMixSignature:List<Any?>?=null
    internal fun personalMixCatalog():List<Record> {
        val localIds=localRecords.flatMap{it.tracks}.mapTo(mutableSetOf()){it.id}
        return (localRecords+records+remoteHome+remoteHomeSections.flatMap{it.records}+
            remoteRelatedRecords+nativePlaylistRecords+listeningHistory.map{it.record}+speedDialRecords)
            .filterNot{it.isGeneratedMix || it.isDemo}
            .map{r->r.copy(tracks=r.tracks.filter{it.isRemoteTrack || it.id in localIds})}
    }
    internal suspend fun refreshDailyMixes(force:Boolean=false) {
        val today=LocalDate.now()
        val account=playbackScope(app)
        val store=InsightsStore.get(app)
        val catalog=personalMixCatalog()
        val favorites=liked.toSet()
        val signature=listOf(today,account,store.revision,catalog,favorites)
        if(!force && (dailyMixLoading || signature==dailyMixSignature))return
        val generation=++dailyMixGeneration
        dailyMixLoading=true
        try {
            val (mixes,statsAvailable)=withContext(Dispatchers.IO) {
                val rows=runCatching{store.readRows(account,today.minusDays(364),today)}
                personalMixes(catalog,favorites,rows.getOrDefault(emptyList()),today) to rows.isSuccess
            }
            if(generation==dailyMixGeneration && account==playbackScope(app)) {
                dailyMixRecords=mixes.filter{it.tracks.isNotEmpty()}.map{it.record(today)}
                dailyMixDate=today
                dailyMixSignature=signature.takeIf{statsAvailable}
            }
        } finally {if(generation==dailyMixGeneration)dailyMixLoading=false}
    }
    private fun moodPreferenceKey()="mood_tags_"+playbackScope(app)
    internal var moodTags by mutableStateOf(MoodTagsCodec.decode(homePrefs.getString(moodPreferenceKey(),null)));private set
    internal fun moodsFor(song:Record)=moodTags.firstOrNull{it.pin.id==song.id}?.moods.orEmpty()
    internal fun toggleMood(song:Record,mood:SessionMood) {
        val pin=speedDialPin(song) ?: return
        if(song.tracks.size!=1)return
        val old=moodsFor(song)
        val next=if(mood in old)old-mood else old+mood
        if(old.isEmpty() && moodTags.size>=300){message="Mood tag limit reached.";return}
        moodTags=(moodTags.filterNot{it.pin.id==song.id}+if(next.isEmpty())emptyList() else listOf(MoodTag(pin,next)))
        homePrefs.edit().putString(moodPreferenceKey(),MoodTagsCodec.encode(moodTags)).apply()
    }
    internal suspend fun createMoodSession(mood:SessionMood,minutes:Int,includeProvider:Boolean):MoodSession {
        val revision=youtubeAccountRevision
        val scope=playbackScope(app)
        val tags=moodTags.toList()
        val localIds=localRecords.flatMap{it.tracks}.mapTo(mutableSetOf()){it.id}
        val catalog=(localRecords+records+remoteHome+remoteHomeSections.flatMap{it.records}+
            nativePlaylistRecords+listeningHistory.map{it.record}).distinctBy{it.id}
        val recent=listeningHistory.take(15).flatMap{it.record.tracks}.mapTo(mutableSetOf()){it.id}
        val favorites=liked.toSet()
        val provider=mutableListOf<Record>()
        if(includeProvider && includesYouTube) {
            val moods=remoteExplore?.moodsAndGenres ?: try{youtube.explorePage().moodsAndGenres}
                catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                catch(_:Exception){emptyList()}
            val category=moods.firstOrNull{mood.matchesLabel(it.title)}
            if(category!=null) {
                val page=try{youtube.artistItems(category.endpoint)}
                    catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                    catch(_:Exception){null}
                val items=(page?.records.orEmpty()+page?.sections.orEmpty().flatMap{it.records}).distinctBy{it.id}
                provider+=items.filter{it.remoteKind==YouTubeKind.SONG && it.tracks.isNotEmpty()}
                for(item in items.filter{it.remoteKind==YouTubeKind.PLAYLIST || it.remoteKind==YouTubeKind.ALBUM}.take(3)) {
                    if(revision!=youtubeAccountRevision || provider.sumOf{it.tracks.size}>=60)break
                    val detail=try{fetchDetail(item)}catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}catch(_:Exception){null}
                    if(detail!=null)provider+=detail
                }
            }
        }
        if(revision!=youtubeAccountRevision || scope!=playbackScope(app))throw kotlinx.coroutines.CancellationException("Account changed")
        val session=withContext(Dispatchers.Default){buildMoodSession(mood,minutes,catalog,tags,provider,localIds,favorites,recent)}
        if(revision!=youtubeAccountRevision || scope!=playbackScope(app))throw kotlinx.coroutines.CancellationException("Account changed")
        return session
    }
    internal var playerLayout by mutableStateOf(PlayerLayout.decode(prefs.getString("player_layout",null))); private set
    internal fun updatePlayerLayout(value:PlayerLayout) {
        playerLayout=value
        prefs.edit().putString("player_layout",value.name).apply()
    }
    internal var miniPlayerStyle by mutableStateOf(MiniPlayerStyle.decode(prefs.getString("mini_player_style",null))); private set
    internal fun updateMiniPlayerStyle(value:MiniPlayerStyle) {
        miniPlayerStyle=value
        prefs.edit().putString("mini_player_style",value.name).apply()
    }
    internal var playerGestures by mutableStateOf(PlayerGesturePreferences.decode(prefs.getInt("player_gestures_v2",prefs.getInt("player_gestures",31) or 224))); private set
    internal fun updatePlayerGesture(gesture:PlayerGesture,enabled:Boolean) {
        playerGestures=playerGestures.with(gesture,enabled)
        prefs.edit().putInt("player_gestures_v2",playerGestures.mask).apply()
    }
    internal var lyricsAppearance by mutableStateOf(LyricsAppearance.decode(prefs.getString("lyrics_appearance",null))); private set
    internal fun updateLyricsAppearance(value:LyricsAppearance) {
        lyricsAppearance=value
        prefs.edit().putString("lyrics_appearance",value.encode()).apply()
    }
    internal var backgroundPreferences by mutableStateOf(BackgroundPreferences.decode(
        prefs.getString("background_preferences",null))); private set
    internal fun updateBackgroundPreferences(value:BackgroundPreferences) {
        backgroundPreferences=value
        prefs.edit().putString("background_preferences",value.encode()).apply()
    }
    var motionBackground by mutableStateOf(prefs.getBoolean("motion_background",true)); private set
    fun updateMotionBackground(value:Boolean) {
        motionBackground=value
        prefs.edit().putBoolean("motion_background",value).apply()
    }
    var hideIdleNavigation by mutableStateOf(prefs.getBoolean("hide_idle_navigation",true)); private set
    fun updateHideIdleNavigation(value:Boolean) {
        hideIdleNavigation=value
        prefs.edit().putBoolean("hide_idle_navigation",value).apply()
    }
    private var uiVisible by mutableStateOf(false)
    internal fun setUiVisible(visible:Boolean) {
        uiVisible=visible
        if(visible)sync()
    }
    var screen by mutableStateOf(Screen.HOME); private set
    var selected by mutableStateOf<Record?>(null); private set
    private val historyStore=ListeningHistory(app)
    internal var listeningHistory by mutableStateOf(historyStore.read()); private set
    private val historyListener=android.content.SharedPreferences.OnSharedPreferenceChangeListener { _,_ ->
        listeningHistory=historyStore.read()
    }
    internal val recentlyPlayedSongs get()=recentSongRecords(listeningHistory,localRecords,12)
    internal fun removeListeningEntry(entry:ListeningEntry) {
        historyStore.remove(entry)
        listeningHistory=historyStore.read()
        message="Removed from history"
    }
    internal fun openHistoryEntry(entry:ListeningEntry) {
        if(entry.playlist){open(entry.displayRecord());return}
        val song=recentSongRecords(listOf(entry),localRecords,1).firstOrNull()
        if(song==null){message="This local song is no longer in your library.";return}
        play(song)
    }
    internal fun playListeningHistory(entries:List<ListeningEntry>,shuffled:Boolean=false) {
        val songs=recentSongRecords(entries,localRecords,150)
        val tracks=songs.flatMap{r->r.tracks.map{it.withQueueOrigin(r)}}.distinctBy{it.id}
        if(tracks.isEmpty()){message="No playable songs in this history.";return}
        play(Record("vesper-mix-recent-history","Recently played","Listening history",Source.LOCAL,"Mix",
            artUri=songs.firstOrNull()?.artUri,tracks=tracks),index=if(shuffled)tracks.indices.random() else 0,shuffled=shuffled)
    }
    internal fun openListeningHistory() {
        libraryFilter=LibraryFilter.HISTORY
        navigate(Screen.LIBRARY)
    }
    internal fun clearListeningHistory() {
        historyStore.clear()
        listeningHistory=emptyList()
    }
    internal var downloadedIds by mutableStateOf(prefs.getStringSet("downloaded_audio",emptySet())!!.toSet()); private set
    /** Source song id → saved copy id, so a song that already has an offline copy isn't duplicated. */
    private var downloadSources:Map<String,String> = runCatching {
        val obj=JSONObject(prefs.getString("downloaded_sources","{}")!!)
        obj.keys().asSequence().associateWith { obj.getString(it) }
    }.getOrDefault(emptyMap())
    internal var downloadedSourceIds by mutableStateOf(downloadSources.filterValues {
        it in downloadedIds && savedAudioFile(File(app.noBackupFilesDir,"downloads"),it)!=null
    }.keys); private set
    internal val downloadedRecords get()=localRecords.filter { it.id in downloadedIds }

    // ---- Download state ----------------------------------------------------
    internal var downloadTasks by mutableStateOf<List<DownloadTask>>(emptyList()); private set
    internal var downloadProgressById by mutableStateOf<Map<String,DownloadProgress>>(emptyMap()); private set
    internal var downloadStorage by mutableStateOf(DownloadStorage.EMPTY); private set
    internal var damagedDownloads by mutableStateOf<Set<String>>(emptySet()); private set
    internal var downloadProgress by mutableStateOf<DownloadProgress?>(null); private set
    internal var downloadError by mutableStateOf<String?>(null); private set
    internal var pendingDownloads by mutableStateOf<List<Record>>(emptyList());private set
    internal var failedDownloads by mutableStateOf<List<Record>>(emptyList());private set

    /** Every task with bytes moving right now; two downloads can run at once. */
    internal val downloadActiveIds get()=downloadProgressById.keys
    internal val downloadActiveCount get()=downloadTasks.count{it.id in downloadActiveIds}
    internal val downloadQueuedCount get()=downloadTasks.count{it.error==null && it.id !in downloadActiveIds && !it.paused && !it.wifiHold}
    internal val downloadPausedCount get()=downloadTasks.count{it.error==null && (it.paused || it.wifiHold)}
    internal val downloadFailedCount get()=downloadTasks.count{it.error!=null}
    internal var downloadsPausedAll by mutableStateOf(DownloadQueue.pausedAll.value); private set
    internal val hasActiveDownloads get()=downloadTasks.any{it.error==null}

    internal var downloadQuality by mutableStateOf(runCatching{DownloadQuality.valueOf(prefs.getString("download_quality","HIGH")!!)}.getOrDefault(DownloadQuality.HIGH));private set
    internal var downloadWifiOnly by mutableStateOf(prefs.getBoolean("download_wifi_only",true)); private set
    internal var autoDownloadLiked by mutableStateOf(prefs.getBoolean("download_auto_liked",false)); private set
    internal var smartDownloadsEnabled by mutableStateOf(prefs.getBoolean("download_smart",false)); private set
    internal var smartDownloadLimit by mutableIntStateOf(prefs.getInt("download_smart_limit",10)); private set

    internal fun setDownloadQuality(q:DownloadQuality){downloadQuality=q;prefs.edit().putString("download_quality",q.name).apply()}
    internal fun setDownloadWifiOnly(value:Boolean) {
        downloadWifiOnly=value
        prefs.edit().putBoolean("download_wifi_only",value).apply()
        if(!value)DownloadQueue.releaseWifiHold(app)
    }
    internal fun setAutoDownloadLiked(value:Boolean) {
        autoDownloadLiked=value
        prefs.edit().putBoolean("download_auto_liked",value).apply()
        if(value)queueLikedSongs()
    }
    internal fun setSmartDownloadsEnabled(value:Boolean) {
        smartDownloadsEnabled=value
        prefs.edit().putBoolean("download_smart",value).apply()
        if(value)runSmartDownloads()
    }
    internal fun setSmartDownloadLimit(value:Int) {
        smartDownloadLimit=value.coerceIn(3,50)
        prefs.edit().putInt("download_smart_limit",smartDownloadLimit).apply()
    }

    private val downloadListener=android.content.SharedPreferences.OnSharedPreferenceChangeListener { _,key ->
        if(key=="downloaded_audio" || key=="downloaded_sources") {
            localRecords=readLocal()
            downloadedIds=prefs.getStringSet("downloaded_audio",emptySet()).orEmpty().toSet()
            val obj=JSONObject(prefs.getString("downloaded_sources","{}")!!)
            downloadSources=obj.keys().asSequence().associateWith{obj.getString(it)}
            downloadedSourceIds=downloadSources.filterValues{it in downloadedIds && savedAudioFile(File(app.noBackupFilesDir,"downloads"),it)!=null}.keys
            DownloadQueue.refreshStorage(app)
        }
    }
    private fun observeDownloads() {
        QualityCatalog.init(app)
        viewModelScope.launch{QualityCatalog.revision.collect{qualityRevision=it}}
        DownloadQueue.init(app)
        prefs.registerOnSharedPreferenceChangeListener(downloadListener)
        viewModelScope.launch { DownloadQueue.tasks.collect { tasks ->
            downloadTasks=tasks
            pendingDownloads=tasks.filter{it.error==null}.map{it.record()}
            failedDownloads=tasks.filter{it.error!=null}.map{it.record()}
        } }
        viewModelScope.launch { DownloadQueue.progress.collect { p ->
            val tasks=DownloadQueue.tasks.value
            val active=tasks.firstOrNull{it.id==p?.taskId}
            downloadProgress=p?.copy(sourceKey=active?.source ?: active?.id ?: p?.sourceKey)
        } }
        viewModelScope.launch { DownloadQueue.progressById.collect{downloadProgressById=it} }
        viewModelScope.launch { DownloadQueue.storage.collect{downloadStorage=it} }
        viewModelScope.launch { DownloadQueue.pausedAll.collect{downloadsPausedAll=it} }
        viewModelScope.launch { DownloadQueue.error.collect{downloadError=it} }
        viewModelScope.launch { DownloadQueue.notice.collect{notice->if(notice!=null){message=notice;DownloadQueue.notice.value=null}} }
        viewModelScope.launch {
            val verdicts=withContext(Dispatchers.IO){AudioDownloads(app).audit(downloadedIds)}
            damagedDownloads=verdicts.keys
        }
        DownloadQueue.refreshStorage(app)
        DownloadQueue.start(app)
    }

    // ---- Queue control -----------------------------------------------------
    private fun taskFor(id:String)=downloadTasks.firstOrNull{it.id==id || it.source==id}
    internal fun pauseDownload(id:String){taskFor(id)?.let{DownloadQueue.pause(app,it.id)}}
    internal fun resumeDownload(id:String){taskFor(id)?.let{DownloadQueue.resume(app,it.id)}}
    internal fun cancelQueuedDownload(id:String){taskFor(id)?.let{DownloadQueue.cancel(app,it.id)}}
    internal fun retryFailedDownload(id:String){downloadTasks.firstOrNull{(it.id==id || it.source==id) && it.error!=null}?.let{DownloadQueue.retry(app,it.id)}}
    internal fun pauseAllDownloads(){DownloadQueue.pauseAll(app)}
    internal fun resumeAllDownloads(){DownloadQueue.resumeAll(app)}
    internal fun retryAllDownloads(){DownloadQueue.retryAll(app);message="Retrying failed downloads"}
    internal fun clearFailedDownloads(){DownloadQueue.clearFailed(app);message="Failed downloads cleared"}
    internal fun clearDownloadQueue(){DownloadQueue.clearQueue(app);message="Download queue cleared"}
    internal fun moveDownloadToFront(id:String){taskFor(id)?.let{DownloadQueue.moveToFront(app,it.id)}}
    internal fun cancelDownload(){downloadProgress?.taskId?.let{DownloadQueue.cancel(app,it)}}

    // ---- Starting downloads ------------------------------------------------
    internal fun downloadAudio(url:String,flacQuality:String="HI_RES") {
        tidalTrackId(url)?.let { id ->
            val task=DownloadTask(UUID.randomUUID().toString(),"Tidal $id · $flacQuality","",
                "https://tidal.com/browse/track/$id",null,null,DownloadQuality.HIGH,null,
                trigger=DownloadTrigger.LINK,flacQuality=flacQuality)
            if(!DownloadQueue.enqueue(app,task))downloadError="Already in the download queue"
            return
        }
        if(directAudioUri(url)==null && !isHlsManifestUrl(url)) {
            downloadError="Enter a direct HTTPS audio file or HLS playlist URL."
            return
        }
        DownloadQueue.enqueue(app,DownloadTask(UUID.randomUUID().toString(),"Downloading audio","",url,
            null,null,downloadQuality,null,trigger=DownloadTrigger.LINK))
    }
    internal fun saveOfflineCopy(song:Record,trigger:DownloadTrigger=DownloadTrigger.MANUAL,collection:String?=null) {
        if(!FeatureFlags.DOWNLOADS)return
        val t=song.tracks.singleOrNull() ?: return
        if(song.id in downloadedIds || song.id in downloadedSourceIds){message="Already in Downloads";return}
        if(!t.isRemoteTrack && !t.uri.startsWith("content://") && !t.uri.startsWith("file://")) {
            message="This song is already on your device.";return
        }
        val task=DownloadTask(UUID.randomUUID().toString(),song.title,song.artist,
            if(t.isRemoteTrack)t.id else t.uri,song.id,t.artUri ?: song.artUri,downloadQuality,
            if(t.isRemoteTrack)playbackScope(app) else null,trigger=trigger,collection=collection,
            trackId=t.id,seconds=t.seconds)
        message=if(DownloadQueue.enqueue(app,task))"Download queued" else "Already in the download queue"
    }
    private fun queueLikedSongs() {
        val tasks=linkedSetOf<String>()
        liked.forEach { id ->
            val record=records.firstOrNull{it.id==id} ?: return@forEach
            val track=record.tracks.singleOrNull() ?: return@forEach
            if(!track.isRemoteTrack)return@forEach
            val video=track.id.removePrefix("yt-track-")
            if(!video.matches(REMOTE_TRACK_ID))return@forEach
            if("yt-song-$video" in downloadedSourceIds)return@forEach
            tasks+=video
        }
        if(tasks.isEmpty())return
        val scope=playbackScope(app)
        // Keep an accidental toggle from flooding the queue.
        val queued=tasks.take(100).map { video ->
            val record=records.firstOrNull{r->r.tracks.any{it.id=="yt-track-$video"}}
            val track=record?.tracks?.firstOrNull{it.id=="yt-track-$video"}
            DownloadTask(UUID.randomUUID().toString(),track?.title ?: "Liked song",track?.artist ?: record?.artist.orEmpty(),
                "yt-track-$video","yt-song-$video",track?.artUri ?: record?.artUri,downloadQuality,scope,
                trigger=DownloadTrigger.LIKED,trackId="yt-track-$video",seconds=track?.seconds ?: 0)
        }
        val added=DownloadQueue.enqueueAll(app,queued)
        if(added>0)message="Downloading "+added+" liked songs"
    }
    internal fun downloadCollection(record:Record) {
        if(!FeatureFlags.DOWNLOADS)return
        val remote=record.tracks.filter{it.isRemoteTrack}
        if(remote.isEmpty()){message="These songs are already on your device.";return}
        val trigger=if(record.isNativePlaylist || record.remoteKind==YouTubeKind.PLAYLIST)
            DownloadTrigger.PLAYLIST else DownloadTrigger.ALBUM
        val scope=playbackScope(app)
        val tasks=record.tracks.distinctBy{it.id}.filter{it.isRemoteTrack}.mapNotNull { t ->
            val video=t.id.removePrefix("yt-track-")
            if(!video.matches(REMOTE_TRACK_ID))return@mapNotNull null
            if("yt-song-$video" in downloadedSourceIds)return@mapNotNull null
            DownloadTask(UUID.randomUUID().toString(),t.title,t.artist ?: record.artist,t.id,"yt-song-$video",
                t.artUri ?: record.artUri,downloadQuality,scope,trigger=trigger,collection=record.id,
                collectionTitle=record.title,trackId=t.id,seconds=t.seconds)
        }
        if(tasks.isEmpty()){message="Everything here is already downloaded.";return}
        val added=DownloadQueue.enqueueAll(app,tasks)
        message=when {
            added<=0 -> "Download queue is full."
            added==tasks.size -> "Downloading "+added+" songs"
            else -> "Downloading "+added+" of "+tasks.size+" songs"
        }
    }

    // ---- Smart downloads ---------------------------------------------------
    private fun smartStats():List<PlayStat> {
        val grouped=linkedMapOf<String,PlayStat>()
        listeningHistory.forEach { entry ->
            val track=entry.record.tracks.singleOrNull() ?: return@forEach
            if(!track.isRemoteTrack)return@forEach
            val video=track.id.removePrefix("yt-track-")
            if(!video.matches(REMOTE_TRACK_ID))return@forEach
            val playedAt=entry.playedAt ?: 0L
            val previous=grouped[video]
            grouped[video]=if(previous==null) PlayStat(video,track.title,track.artist ?: entry.record.artist,
                track.seconds.coerceIn(0,86_400),1,playedAt)
            else previous.copy(plays=previous.plays+1,lastPlayed=maxOf(previous.lastPlayed,playedAt))
        }
        return grouped.values.toList()
    }
    private fun savedVideoIds():Set<String> =downloadSources.keys.mapNotNull{key->
        key.removePrefix("yt-song-").takeIf{key.startsWith("yt-song-") && it.matches(REMOTE_TRACK_ID)}
    }.toSet()
    internal fun smartDownloadCandidates():List<SmartDownloadPick> =
        smartDownloadPicks(smartStats(),savedVideoIds(),smartDownloadLimit,System.currentTimeMillis())
    internal fun runSmartDownloads() {
        if(!FeatureFlags.DOWNLOADS)return
        val picks=smartDownloadCandidates()
        if(picks.isEmpty()){message="Not enough listening history yet.";return}
        val scope=playbackScope(app)
        val tasks=picks.map { pick ->
            DownloadTask(UUID.randomUUID().toString(),pick.title,pick.artist,"yt-track-"+pick.videoId,
                "yt-song-"+pick.videoId,null,downloadQuality,scope,trigger=DownloadTrigger.SMART,
                trackId="yt-track-"+pick.videoId,seconds=pick.seconds)
        }
        val added=DownloadQueue.enqueueAll(app,tasks)
        message=if(added>0)"Smart downloads: "+added+" songs queued" else "Smart downloads are already queued"
    }

    // ---- Quality -----------------------------------------------------------
    private fun downloadsDirectory()=File(app.noBackupFilesDir,"downloads")
    /** Only reports a saved copy when the file is still on disk. */
    private fun savedCopyIdFor(track:Track):String? {
        val id=when {
            track.isRemoteTrack -> downloadSources["yt-song-"+track.id.removePrefix("yt-track-")]
            track.id in downloadedIds -> track.id
            else -> null
        } ?: return null
        return id.takeIf{savedAudioFile(downloadsDirectory(),it)!=null}
    }
    private fun qualityKeyFor(track:Track):String?=when {
        track.isRemoteTrack && REMOTE_TRACK_ID.matches(track.id.removePrefix("yt-track-")) ->
            "yt:"+track.id.removePrefix("yt-track-")
        validSavedAudioId(track.id) -> "local:"+track.id
        else -> null
    }
    /** Cached observations only during list composition. Metadata inspection is on demand. */
    private val unknownProfile=TrackQualityProfile()
    internal fun qualityProfileFor(track:Track):TrackQualityProfile? {
        @Suppress("UNUSED_VARIABLE") val observedRevision=qualityRevision
        savedCopyIdFor(track)?.let{id->return QualityCatalog.profile("local:"+id) ?: unknownProfile}
        QualityCatalog.profile(qualityKeyFor(track))?.let{return it}
        if(!track.isRemoteTrack)QualityCatalog.profile("local:"+track.id)?.let{return it}
        return unknownProfile
    }
    private fun readLocalQuality(uri:Uri,seconds:Int):TrackQualityProfile? {
        val extractor=android.media.MediaExtractor()
        val retriever=MediaMetadataRetriever()
        try {
            extractor.setDataSource(app,uri,null)
            val format=(0 until extractor.trackCount).map{extractor.getTrackFormat(it)}
                .firstOrNull{it.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/")==true} ?: return null
            val mime=format.getString(android.media.MediaFormat.KEY_MIME).orEmpty()
            val bitrate=runCatching{format.getInteger(android.media.MediaFormat.KEY_BIT_RATE)/1000}.getOrNull()?.takeIf{it>0}
                ?: runCatching{retriever.setDataSource(app,uri);retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.div(1000L)?.toInt()}.getOrNull()
                ?: return null
            val sampleRate=runCatching{format.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)}.getOrNull()?.takeIf{it>0}
            val channels=runCatching{format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)}.getOrNull()?.takeIf{it>0}
            return qualityProfile(listOf(AudioFormatInfo(bitrateKbps=bitrate,mimeType=mime,sampleRateHz=sampleRate,channelCount=channels)),System.currentTimeMillis())
        } finally {extractor.release();retriever.release()}
    }
    internal fun qualityBadgeFor(track:Track):String?=qualityProfileFor(track)?.badge()
    internal fun downloadSizeBytes(id:String):Long=savedAudioFile(File(app.noBackupFilesDir,"downloads"),id)?.length() ?: 0L

    // ---- Integrity ---------------------------------------------------------
    internal fun verifyDownloads() {
        val ids=downloadedIds
        if(ids.isEmpty()){message="Nothing to verify.";return}
        viewModelScope.launch {
            val results=withContext(Dispatchers.IO){val store=AudioDownloads(app);ids.associateWith{store.verify(it)}}
            val broken=results.filterValues{!it.healthy}
            damagedDownloads=broken.keys
            message=if(broken.isEmpty())"All "+ids.size+" downloads verified"
                else broken.size.toString()+" downloads need attention"
        }
    }
    internal fun removeDamagedDownloads() {
        val broken=damagedDownloads
        if(broken.isEmpty())return
        viewModelScope.launch {
            withContext(Dispatchers.IO){broken.forEach{AudioDownloads(app).delete(it)}}
            localRecords=localRecords.filterNot{it.id in broken}
            if(selected?.id?.let{it in broken}==true)selected=null
            downloadedIds=downloadedIds-broken
            downloadSources=downloadSources.filterValues{it !in broken}
            downloadedSourceIds=downloadSources.filterValues{it in downloadedIds && savedAudioFile(File(app.noBackupFilesDir,"downloads"),it)!=null}.keys
            damagedDownloads=emptySet()
            saveLocal()
            DownloadQueue.refreshStorage(app)
            message="Removed damaged downloads"
        }
    }
    internal fun clearDownloadError(){downloadError=null;DownloadQueue.error.value=null}
    internal fun removeSongDownload(song:Record) {
        val id=downloadSources[song.id] ?: song.id
        removeDownload(id)
    }
    internal fun removeDownload(id:String) {
        if(!FeatureFlags.DOWNLOADS)return
        if(id !in downloadedIds){message="This isn't a saved download.";return}
        if(currentRecord?.tracks?.any { t->t.id==id || downloadSources["yt-song-"+t.id.removePrefix("yt-track-")]==id }==true) {
            message="Remove this song from the playback queue before deleting its download.";return
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO){AudioDownloads(app).delete(id)}
            val removed=localRecords.firstOrNull{it.id==id}
            val sourceKey=downloadSources.entries.firstOrNull{it.value==id}?.key
            val seconds=removed?.tracks?.firstOrNull()?.seconds ?: 0
            DownloadLyrics.forget(app,playbackScope(app),removed?.tracks?.firstOrNull()?.id.orEmpty(),seconds)
            if(sourceKey!=null && sourceKey.startsWith("yt-song-")) {
                val video=sourceKey.removePrefix("yt-song-")
                if(video.matches(REMOTE_TRACK_ID))
                    DownloadLyrics.forget(app,playbackScope(app),"yt-track-"+video,seconds)
            }
            QualityCatalog.forget("local:"+id)
            localRecords=localRecords.filterNot { it.id==id }
            if(selected?.id==id)selected=null
            downloadedIds=downloadedIds-id
            downloadSources=downloadSources.filterValues { it!=id }
            downloadedSourceIds=downloadSources.filterValues{it in downloadedIds && savedAudioFile(File(app.noBackupFilesDir,"downloads"),it)!=null}.keys
            damagedDownloads=damagedDownloads-id
            saveLocal()
            DownloadQueue.refreshStorage(app)
            message="Download removed"
        }
    }
    private val lastPlayback = LastPlaybackStore(app)
    private val restoredPlayback = lastPlayback.read()
    var currentRecord by mutableStateOf(restoredPlayback?.record?.let { saved ->
        if(!saved.isNativePlaylist && saved.remoteKind==null && saved.tracks.size==1) localRecords.firstOrNull { it.id==saved.id } ?: saved else saved
    }); private set
    var trackIndex by mutableIntStateOf(restoredPlayback?.index ?: 0); private set
    var playing by mutableStateOf(false); private set
    var buffering by mutableStateOf(false); private set
    var remotePlaybackError by mutableStateOf<String?>(null); private set
    private val soundPrefs=audioPreferences(app)
    private val deviceEqStore=DeviceEqStore(soundPrefs)
    private val deviceEqMonitor=DeviceEqMonitor.get(app)
    internal var deviceEqSnapshot by mutableStateOf(deviceEqMonitor.snapshot);private set
    internal var deviceEqEnabled by mutableStateOf(deviceEqStore.enabled);private set
    internal var deviceEqSelection by mutableStateOf(deviceEqStore.selection);private set
    internal var deviceEqProfiles by mutableStateOf(deviceEqStore.profiles);private set
    internal val activeDeviceEq get()=selectedEqRoute(deviceEqEnabled,deviceEqSelection,deviceEqSnapshot)
    internal var soundSettings by mutableStateOf(deviceEqStore.effective(deviceEqSnapshot)); private set
    private fun reloadSoundSettings() {
        deviceEqEnabled=deviceEqStore.enabled;deviceEqSelection=deviceEqStore.selection
        deviceEqProfiles=deviceEqStore.profiles
        soundSettings=deviceEqStore.effective(deviceEqSnapshot)
    }
    private val deviceEqObserver:(EqRouteSnapshot)->Unit={snapshot->
        deviceEqSnapshot=snapshot;reloadSoundSettings()
    }
    private val soundPrefsListener=android.content.SharedPreferences.OnSharedPreferenceChangeListener{_,_->reloadSoundSettings()}
    internal fun refreshDeviceEq(){deviceEqMonitor.refresh(true)}
    internal fun enableDeviceEq(value:Boolean){deviceEqStore.setEnabled(value);reloadSoundSettings()}
    internal fun selectDeviceEq(key:String){
        if(key==AUTO_EQ_ROUTE || key==DEFAULT_EQ_ROUTE || deviceEqSnapshot.connected.any{it.key==key}) {
            deviceEqStore.select(key);reloadSoundSettings()
        }
    }
    internal fun resetDeviceEq(){activeDeviceEq?.let{deviceEqStore.reset(it);reloadSoundSettings()}}
    internal fun updateSoundSettings(next:AudioPreferences) {
        if(!deviceEqStore.saveSettings(next,deviceEqSnapshot))message="Device EQ profile limit reached."
        reloadSoundSettings()
    }
    var playbackSpeed by mutableFloatStateOf(prefs.getFloat("audio_speed",1f).coerceIn(.5f,2f)); private set
    var playbackPitch by mutableFloatStateOf(prefs.getFloat("audio_pitch",1f).coerceIn(.75f,1.25f)); private set
    var sleepSeconds by mutableIntStateOf(0); private set
    private var sleepJob: Job? = null
    private var pendingPlay: Job? = null
    var ready by mutableStateOf(false); private set
    var position by mutableLongStateOf(restoredPlayback?.position ?: 0L); private set
    var duration by mutableLongStateOf((currentRecord?.tracks?.getOrNull(trackIndex)?.seconds ?: 0)*1000L); private set
    var shuffle by mutableStateOf(false); private set
    internal var smartShuffle by mutableStateOf(false);private set
    internal var smartShuffleBusy by mutableStateOf(false);private set
    internal val shuffleChoice get()=if(smartShuffle)ShuffleChoice.SMART else if(shuffle)ShuffleChoice.RANDOM else ShuffleChoice.OFF
    private var smartShuffleJob:Job?=null
    private var smartShuffleGeneration=0L
    private fun resetSmartShuffle() {
        smartShuffleGeneration++
        smartShuffleJob?.cancel();smartShuffleJob=null
        smartShuffleBusy=false;smartShuffle=false
    }
    var repeat by mutableStateOf(false); private set
    internal var repeatOne by mutableStateOf(false); private set
    var message by mutableStateOf<String?>(null)
    private var detailOrigin = Screen.HOME
    private var playerOrigin = Screen.HOME
    private var opening = 0
    private var controller: MediaController? = null
    private var hapticImportJob: Job? = null
    internal fun importDebugHaptics(uri: Uri, mediaId: String) {
        if (!`in`.nishantapps.vesper.BuildConfig.DEBUG) return
        if (controller?.currentMediaItem?.mediaId != mediaId) {
            message = "Song changed; select the haptic file again."
            return
        }
        hapticImportJob?.cancel()
        hapticImportJob = viewModelScope.launch {
            try {
                val imported = withContext(Dispatchers.IO) {
                    val raw = app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                        val output = StringBuilder()
                        val buffer = CharArray(8192)
                        while (true) {
                            val count = reader.read(buffer)
                            if (count < 0) break
                            require(output.length + count <= 2_000_000) { "Haptic JSON is too large" }
                            output.append(buffer,0,count)
                        }
                        output.toString()
                    } ?: error("Cannot open file")
                    HapticJson.parse(raw,mediaId)
                }
                if (controller?.currentMediaItem?.mediaId != mediaId) {
                    message = "Song changed; select the haptic file again."
                    return@launch
                }
                if (duration > 0 && kotlin.math.abs(duration-imported.durationMs) > 3000L) {
                    message = "Haptic file duration differs from the current song."
                    return@launch
                }
                DebugHapticRecording.start(imported,controller?.currentPosition ?: position,playbackSpeed)
                DebugHapticTracks.set(imported)
                message = "Imported ${imported.eventCount} haptic events · recording"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "Haptic import failed: ${e.message?.take(120) ?: "Invalid JSON"}"
            }
        }
    }
    internal fun startDebugHapticRecording() {
        if (!`in`.nishantapps.vesper.BuildConfig.DEBUG) return
        val c=controller ?: return
        val track=DebugHapticTracks.track.value?.takeIf { it.mediaId==c.currentMediaItem?.mediaId } ?: return
        DebugHapticRecording.start(track,c.currentPosition,c.playbackParameters.speed)
        message="Haptic recording started"
    }
    internal fun stopDebugHapticRecording() {
        if (!`in`.nishantapps.vesper.BuildConfig.DEBUG) return
        DebugHapticRecording.stop("user_stopped",controller?.currentPosition ?: position,playbackSpeed)
        message="Haptic recording stopped"
    }
    internal fun exportDebugHapticRecording(uri:Uri) {
        if (!`in`.nishantapps.vesper.BuildConfig.DEBUG) return
        val snapshot=DebugHapticRecording.snapshot() ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val stream=app.contentResolver.openOutputStream(uri,"wt") ?: error("Cannot open output")
                    stream.bufferedWriter(Charsets.UTF_8).use { it.write(snapshot.toJson()) }
                }
                message="Haptic recording exported (${snapshot.commands.size} commands)"
            } catch(e:kotlinx.coroutines.CancellationException) { throw e }
            catch(e:Exception) { message="Couldn't export haptic recording" }
        }
    }
    internal fun clearDebugHaptics() {
        if (!`in`.nishantapps.vesper.BuildConfig.DEBUG) return
        hapticImportJob?.cancel()
        DebugHapticTracks.set(null)
    }

    private var dismissingPlayback=false
    private val future = MediaController.Builder(app, SessionToken(app,ComponentName(app,PlaybackService::class.java))).buildAsync()
    init {
        historyStore.observe(historyListener)
        soundPrefs.registerOnSharedPreferenceChangeListener(soundPrefsListener)
        deviceEqMonitor.observe(deviceEqObserver)
        observeDownloads()
        prefs.edit().remove("source").putStringSet("liked",liked).apply()
        if (youtubeSession.enabled) verifyYoutubeAccount()
        future.addListener({
            runCatching { future.get() }.onSuccess { c ->
                controller = c
                if(dismissingPlayback) {
                    c.pause();c.stop();c.clearMediaItems()
                }
                ready = true
                c.setPlaybackParameters(androidx.media3.common.PlaybackParameters(playbackSpeed,playbackPitch))
                c.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        sync()
                        if(events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) && activeTrackIsRemote && canLoadRecommendations &&
                            currentRecord?.tracks?.size?.let { it<=trackIndex+1 }==true)
                            loadRemotePlaybackContext()
                    }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        buffering = false
                        playing = false
                        if (activeTrackIsRemote) {
                            val causes = generateSequence<Throwable>(error) { it.cause }.toList()
                            val unavailable = causes.filterIsInstance<RemoteAudioUnavailable>().firstOrNull()
                            val responseCode = causes.filterIsInstance<MediaHttpFailure>().firstOrNull()?.status
                                ?: causes.filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                                    .firstOrNull()?.responseCode
                            remotePlaybackError = remoteAudioFailureMessage(responseCode, unavailable?.message)
                            message = remotePlaybackError
                        } else {
                            message = "Could not play this audio. Check that the file is still available."
                        }
                    }
                })
                if (c.currentMediaItem != null) {
                    val snapshot = lastPlayback.read()
                    if (snapshot != null && snapshot.record.tracks.any { it.id == c.currentMediaItem?.mediaId }) {
                        currentRecord = snapshot.record
                        trackIndex = snapshot.index
                    }
                }
                sync()
            }.onFailure { ErrorReporter.report("playback", "service_start", it); message = "Audio service could not start." }
        },app.mainExecutor)
        viewModelScope.launch {
            while(true) {
                // Controller events handle paused state, queue and errors.
                // Park the clock entirely when there is no visible moving player.
                snapshotFlow { uiVisible && (playing || buffering) }.first { it }
                delay(180)
                if(uiVisible && (playing || buffering)) {
                    controller?.let { position=it.currentPosition.coerceAtLeast(0) }
                }
            }
        }
    }
    private fun sync() {
        val c = controller ?: return
        val id = c.currentMediaItem?.mediaId
        if(dismissingPlayback) {
            if(id!=null)return
            dismissingPlayback=false
        }
        if(id != null) (currentRecord?.takeIf { r ->
            r.tracks.getOrNull(c.currentMediaItemIndex)?.id==id || r.tracks.getOrNull(trackIndex)?.id==id || r.tracks.any { it.id == id }
        }
            ?: records.firstOrNull { r -> r.tracks.any { it.id == id } }
            ?: lastPlayback.read()?.record?.takeIf { r -> r.tracks.any { it.id == id } })?.let { r ->
            if (currentRecord?.id != r.id) currentRecord = r
            val i = c.currentMediaItemIndex.takeIf { r.tracks.getOrNull(it)?.id==id }
                ?: r.tracks.indexOfFirst { it.id==id }
            if(i >= 0) {
                if(i!=trackIndex) {
                    remotePlaybackError=null
                    if(!r.tracks[i].isRemoteTrack) {
                        playbackExtrasJob?.cancel()
                        playbackExtrasGeneration++
                        playbackExtrasTrackId=null
                        remoteQueueLoading=false
                        remoteLyricsLoading=false
                        remoteRelatedRecords=emptyList()
                    }
                }
                trackIndex=i
            }
        }
        playing=c.isPlaying
        buffering=c.playWhenReady && c.playbackState==Player.STATE_BUFFERING
        position=c.currentPosition.coerceAtLeast(0)
        duration=if(c.duration>0) c.duration else (currentRecord?.tracks?.getOrNull(trackIndex)?.seconds ?: 0)*1000L
        if(c.shuffleModeEnabled || c.mediaItemCount==0)smartShuffle=false
        shuffle=c.shuffleModeEnabled; repeat=c.repeatMode!=Player.REPEAT_MODE_OFF; repeatOne=c.repeatMode==Player.REPEAT_MODE_ONE
    }
    private var settingsOrigin=Screen.HOME
    fun navigate(to: Screen) {
        if(to==Screen.SETTINGS && screen!=Screen.SETTINGS) settingsOrigin=screen
        detailJob?.cancel(); opening++; screen=to
    }

    fun open(requested: Record) {
        val record=if(requested.isNativePlaylist) nativePlaylists.firstOrNull { it.id==requested.id }?.asRecord(localRecords)
            ?: run { message="Playlist no longer exists.";return } else requested
        if (record.isDemo || record.source !in setOf(Source.YOUTUBE, Source.LOCAL)) return
        // A song is a playback action, not a detail destination.
        if (record.playsDirectlyOnTap()) {
            play(record)
            return
        }
        detailJob?.cancel()
        val cached = if (record.remoteKind != null) detailCache.peek(detailKey(record)) else null
        selected = cached?.value ?: record
        detailOrigin = if(screen==Screen.LOADING || screen==Screen.ALBUM) detailOrigin else screen
        val token = ++opening
        // Cached album details can open immediately.
        val ready = record.remoteKind == null || record.remoteKind == YouTubeKind.SONG || cached != null || record.tracks.isNotEmpty()
        screen = if(ready) Screen.ALBUM else Screen.LOADING
        if(record.remoteKind == null) return
        detailJob = viewModelScope.launch {
            try {
                val loaded = if (record.remoteKind == YouTubeKind.SONG) record
                    else if (cached?.fresh == true) cached.value else fetchDetail(record)
                if (opening == token && screen in listOf(Screen.ALBUM, Screen.LOADING)) {
                    selected = loaded
                    rememberRemote(listOf(loaded))
                    screen = Screen.ALBUM
                }
                // Colour extraction is optional and must not hold up album navigation.
                if (opening == token && loaded.artUri != null) {
                    val colors = withContext(Dispatchers.IO) { palette(loaded.artUri) }
                    if (opening == token && screen == Screen.ALBUM && selected?.id == loaded.id) {
                        selected = loaded.copy(colors = colors)
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                ErrorReporter.report("catalog", "album_details", error)
                if (opening == token && screen == Screen.LOADING) {
                    message = error.message ?: "Couldn't load this record."
                    screen = Screen.ALBUM
                }
            }
        }
    }
    fun back() {
        if(screen==Screen.LIBRARY && libraryFilter!=LibraryFilter.ALL) {
            libraryFilter=LibraryFilter.ALL
            return
        }
        detailJob?.cancel()
        opening++
        screen= when(screen) {
            Screen.PLAYER -> playerOrigin
            Screen.SETTINGS -> settingsOrigin
            Screen.BROWSE -> browseOrigin
            Screen.ALBUM, Screen.LOADING -> detailOrigin
            Screen.SEARCH,Screen.LIBRARY -> Screen.HOME
            else -> Screen.HOME
        }
    }
    fun play(record: Record, index:Int=0, shuffled:Boolean=false) {
        if (record.isDemo || record.source !in setOf(Source.YOUTUBE, Source.LOCAL)) return
        if(record.isNativePlaylist && record.tracks.isEmpty()) { message="Add songs to this playlist first.";return }
        remotePlaybackError=null
        pendingPlay?.cancel()
        pendingPlay = null
        val cachedRecord = if (record.remoteKind != null) detailCache.peek(detailKey(record))?.value else null
        val playable = if (record.tracks.isNotEmpty()) record else cachedRecord ?: record
        if (playable.remoteKind != null && playable.tracks.isEmpty()) {
            message = "Loading tracks…"
            pendingPlay = viewModelScope.launch {
                try {
                    val loaded = fetchDetail(record)
                    if (loaded.tracks.isEmpty()) {
                        ErrorReporter.report("playback", "empty_tracks")
                        message = "No playable tracks available."
                        return@launch
                    }
                    val complete = loaded
                    rememberRemote(listOf(complete))
                    if (selected?.id == record.id) selected = complete
                    startPlayback(complete, index, shuffled)
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (error: Exception) { ErrorReporter.report("playback", "load_tracks", error); message = error.message ?: "Could not load tracks." }
            }
            return
        }
        startPlayback(playable, index, shuffled)
    }

    private fun startPlayback(sourceRecord: Record, index:Int, shuffled:Boolean) {
        resetSmartShuffle()
        val record=sourceRecord.copy(tracks=sourceRecord.tracks.map { it.withQueueOrigin(sourceRecord) })
        playbackExtrasJob?.cancel()
        queueGeneration++
        removedQueueIds.clear()
        suppressAutomaticQueue=record.isCuratedQueue
        playbackExtrasTrackId = null
        queueVideoId = null
        queueEndpoint = null
        remoteQueueError = null
        remoteQueueContinuation = null
        remoteQueueLoading = false
        remoteQueueTracks = record.tracks
        remoteLyrics = null
        nativeTimedLyrics = emptyList()
        richLyricsJob?.cancel()
        richLyricsTrackId=null
        richLyrics=null
        richLyricsGeneration++
        richLyricsLoading=false
        syncedJob?.cancel()
        syncedTrackId = null
        syncedLyrics = emptyList()
        syncedLoading = false
        remoteLyricsLoading = false
        transcriptJob?.cancel()
        transcriptTrackId = null
        remoteTranscriptLoading = false
        remoteTranscript = emptyList()
        remoteRelatedRecords = emptyList()
        if (record.tracks.isEmpty()) { ErrorReporter.report("playback", "empty_tracks"); message="No playable tracks available."; return }
        val c=controller ?: run { message="Playback is starting. Try again in a moment."; return }
        val items=record.tracks.map { t ->
            playbackItem(app, record, t) ?: run {
                ErrorReporter.report("playback", "invalid_track")
                message="This track has an invalid music ID."
                return
            }
        }
        if (record.remoteKind != null && !record.isMixedQueue) {
            rememberRemote(listOf(sourceRecord))
            val revision = youtubeAccountRevision
            viewModelScope.launch {
                if (record.artUri != null) {
                    val colors = withContext(Dispatchers.IO) { palette(record.artUri) }
                    if (revision == youtubeAccountRevision && currentRecord?.id == record.id && currentRecord?.artUri == record.artUri) {
                        currentRecord = currentRecord?.copy(colors = colors)
                    }
                }
            }
        }
        message = null
        val startIndex = index.coerceIn(0,items.lastIndex)
        dismissingPlayback=false
        currentRecord=record
        c.setMediaItems(items,startIndex,0L)
        c.shuffleModeEnabled=shuffled
        currentRecord=record
        trackIndex=startIndex
        position=0; duration=record.tracks[startIndex].seconds*1000L
        playing=false; buffering=true
        c.prepare()
        c.play()
        sync()
        // Keep navigation independent of playback. The mini-player observes currentRecord.
        playbackExtrasTrackId = null
        if (activeTrackIsRemote && canLoadRecommendations) loadRemotePlaybackContext()
    }
    fun retryNativePlayback() {
        val c=controller ?: return
        if(currentRecord==null || c.currentMediaItem==null) return
        remotePlaybackError=null
        c.prepare()
        c.play()
        sync()
    }

    fun setAudioSettings(speed:Float,pitch:Float) {
        playbackSpeed=speed.coerceIn(.5f,2f)
        playbackPitch=pitch.coerceIn(.75f,1.25f)
        prefs.edit().putFloat("audio_speed",playbackSpeed).putFloat("audio_pitch",playbackPitch).apply()
        controller?.setPlaybackParameters(androidx.media3.common.PlaybackParameters(playbackSpeed,playbackPitch))
    }

    fun startSleepTimer(minutes:Int) {
        if(!FeatureFlags.SLEEP_TIMER && minutes>0)return
        sleepJob?.cancel()
        sleepSeconds=(minutes.coerceIn(0,60))*60
        if(sleepSeconds==0) return
        val deadline=android.os.SystemClock.elapsedRealtime()+sleepSeconds*1000L
        sleepJob=viewModelScope.launch {
            while(true) {
                sleepSeconds=((deadline-android.os.SystemClock.elapsedRealtime()+999L)/1000L).coerceAtLeast(0).toInt()
                if(sleepSeconds<=0) break
                delay(1000)
            }
            controller?.pause()
            playing=false; buffering=false
            message="Sleep timer ended"
        }
    }

    internal fun dismissPlayback() {
        // Stop actual audio, cancel deferred queue/lyrics work and prevent
        // a dismissed session from being restored on a future launch.
        dismissingPlayback=true
        pendingPlay?.cancel();pendingPlay=null
        playbackExtrasJob?.cancel();playbackExtrasGeneration++;playbackExtrasTrackId=null
        queueGeneration++;queueEndpoint=null;queueVideoId=null
        remoteQueueTracks=emptyList();remoteQueueContinuation=null;remoteQueueLoading=false;remoteQueueError=null
        removedQueueIds.clear()
        richLyricsJob?.cancel();richLyricsGeneration++;richLyricsTrackId=null;richLyrics=null;richLyricsLoading=false
        syncedJob?.cancel();syncedTrackId=null;syncedLyrics=emptyList();syncedLoading=false
        transcriptJob?.cancel();transcriptTrackId=null;remoteTranscript=emptyList();remoteTranscriptLoading=false
        remoteLyrics=null;nativeTimedLyrics=emptyList();remoteLyricsLoading=false;remoteRelatedRecords=emptyList()
        sleepJob?.cancel();sleepSeconds=0
        remotePlaybackError=null
        currentRecord=null;trackIndex=0;playing=false;buffering=false;position=0L;duration=0L
        if(screen==Screen.PLAYER)back()
        controller?.let { it.pause();it.stop();it.clearMediaItems() }
        lastPlayback.clear()
    }

    fun showPlayer() { if(currentRecord!=null && screen!=Screen.PLAYER) { playerOrigin=screen; screen=Screen.PLAYER } }
    fun toggle() {
        controller?.let { c ->
            if(c.playWhenReady && (c.isPlaying || c.playbackState==Player.STATE_BUFFERING)) c.pause()
            else {
                if(c.playbackState==Player.STATE_ENDED) c.seekTo(0)
                if(c.playbackState==Player.STATE_IDLE) c.prepare()
                c.play()
            }
        }; sync()
    }
    fun seek(fraction:Float) {
        if(duration<=0)return
        val to=(fraction.coerceIn(0f,1f)*duration).toLong()
        controller?.seekTo(to);sync()
    }
    fun next() {
        controller?.let {
            if(it.hasNextMediaItem()) it.seekToNextMediaItem() else it.seekTo(0,0)
            if(it.playbackState==Player.STATE_IDLE) { it.prepare(); it.play() }
        }; sync()
    }
    fun previous() {
        controller?.let { if(it.currentPosition>3000) it.seekTo(0) else if(it.hasPreviousMediaItem()) it.seekToPreviousMediaItem() else it.seekTo(0) }; sync()
    }
    internal fun previousSong() {
        controller?.let { if(it.hasPreviousMediaItem())it.seekToPreviousMediaItem() else it.seekTo(0) }
        sync()
    }
    fun toggleShuffle() { setShuffleChoice(if(shuffleChoice==ShuffleChoice.OFF)ShuffleChoice.RANDOM else ShuffleChoice.OFF) }
    internal fun setShuffleChoice(choice:ShuffleChoice) {
        val c=controller ?: return
        resetSmartShuffle()
        if(choice!=ShuffleChoice.SMART) {
            c.shuffleModeEnabled=choice==ShuffleChoice.RANDOM
            sync()
            return
        }
        val record=currentRecord ?: return
        val index=c.currentMediaItemIndex
        if(!queueMatches(c,record) || index !in record.tracks.indices || record.tracks.size-index<=2) {
            message="Add at least two upcoming songs for Smart Shuffle."
            return
        }
        val revision=youtubeAccountRevision
        val scope=playbackScope(app)
        val history=listeningHistory.toList()
        val favorites=liked.toSet()
        smartShuffleBusy=true
        val generation=smartShuffleGeneration
        smartShuffleJob=viewModelScope.launch {
            try {
                val order=withContext(Dispatchers.IO) {
                    val today=LocalDate.now()
                    val rows=runCatching{InsightsStore.get(app).readRows(scope,today.minusDays(29),today)}.getOrDefault(emptyList())
                    smartUpcomingOrder(record.tracks,index,record.artist,favorites,history,rows,today)
                }
                if(generation!=smartShuffleGeneration || revision!=youtubeAccountRevision || scope!=playbackScope(app) || controller!==c ||
                    c.currentMediaItemIndex!=index || currentRecord?.tracks!=record.tracks || !queueMatches(c,record)) {
                    message="Queue changed. Try Smart Shuffle again."
                    return@launch
                }
                val moves=upcomingMoves(record.tracks.size,index,order)
                val reordered=record.tracks.take(index+1)+order.map{record.tracks[it]}
                c.shuffleModeEnabled=false
                if(updateQueue(record,reordered){moves.forEach{(from,to)->c.moveMediaItem(from,to)}}) {
                    smartShuffle=true
                    message="Smart Shuffle · upcoming songs arranged"
                }
            } finally { if(generation==smartShuffleGeneration)smartShuffleBusy=false }
        }
    }
    fun toggleRepeat() {
        controller?.let { it.repeatMode=if(it.repeatMode==Player.REPEAT_MODE_OFF) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF };sync()
    }
    fun toggleLike(record:Record) {
        if (record.remoteKind != null) rememberRemote(listOf(record))
        val liking=record.id !in liked
        liked=if(!liking) liked-record.id else liked+record.id
        prefs.edit().putStringSet("liked",liked).apply()
        if (record.remoteKind != null) saveRemoteFavorites()
        // Automatic downloads for songs the listener explicitly saves.
        if(liking && autoDownloadLiked && FeatureFlags.DOWNLOADS && record.tracks.size==1 && record.remoteKind==YouTubeKind.SONG)
            saveOfflineCopy(record,DownloadTrigger.LIKED)
    }

    fun importAudio(uri: Uri, downloaded:Boolean=false) {
        if(downloaded) {
            if(!FeatureFlags.DOWNLOADS)return
            runCatching{app.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)}
            DownloadQueue.enqueue(app,DownloadTask(UUID.randomUUID().toString(),"Saving audio","",uri.toString(),null,null,downloadQuality,null))
            return
        }
        viewModelScope.launch {
            val record=withContext(Dispatchers.IO) { runCatching {
                app.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val id="local-"+UUID.randomUUID()
                val display=app.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst()) it.getString(0) else null } ?: "Local song"
                val retriever=MediaMetadataRetriever()
                try {
                    retriever.setDataSource(app,uri)
                    val title=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: display.substringBeforeLast(".")
                    val artist=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: "Local audio"
                    val seconds= max(1,(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L).div(1000).toInt())
                    val art=retriever.embeddedPicture?.let { data -> File(app.filesDir,"$id.jpg").apply { writeBytes(data) }.let { Uri.fromFile(it).toString() } }
                    val bitrate=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                        ?.toLongOrNull()?.div(1000L)?.toInt()?.takeIf{it>0}
                    if(bitrate!=null)QualityCatalog.recordSingle("local:"+id,bitrate,
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE))
                    Record(id,title,artist,Source.LOCAL,"Local audio",artUri=art,tracks=listOf(Track(title,seconds,uri.toString(),id)),colors=palette(art))
                } finally { retriever.release() }
            }.onFailure { ErrorReporter.report("library", "import_audio", it) }.getOrNull() }
            if(record==null) { message="Couldn't import this audio file."; return@launch }
            val existing=localRecords.firstOrNull { it.tracks.singleOrNull()?.uri==uri.toString() }
            val imported=existing ?: record
            if(existing==null) { localRecords=localRecords+imported; saveLocal() }
            selected=imported; detailOrigin=Screen.LIBRARY; screen=Screen.ALBUM
        }
    }
    fun setCover(record:Record,uri:Uri) {
        if(record.isNativePlaylist) { setPlaylistCover(record,uri);return }
        if(record.source!=Source.LOCAL) return
        viewModelScope.launch {
            val updated=withContext(Dispatchers.IO) { runCatching {
                val target=File(app.filesDir,"${record.id}-cover-${UUID.randomUUID()}")
                app.contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { input.copyTo(it) } } ?: error("No image")
                val art=Uri.fromFile(target).toString()
                record.copy(artUri=art,colors=palette(art))
            }.onFailure { ErrorReporter.report("artwork", "set_cover", it) }.getOrNull() }
            if(updated==null) {message="Couldn't load artwork.";return@launch}
            localRecords=localRecords.map { if(it.id==updated.id)updated else it }
            if(selected?.id==updated.id) selected=updated
            else if(selected?.isNativePlaylist==true) selected=nativePlaylists.firstOrNull { it.id==selected?.id }?.asRecord(localRecords)
            currentRecord?.let { queue ->
                val ids=updated.tracks.mapTo(mutableSetOf()) { it.id }
                if(queue.tracks.any { !it.isRemoteTrack && it.id in ids }) {
                    val changed=queue.tracks.map { t ->
                        if(!t.isRemoteTrack && t.id in ids) t.copy(artUri=updated.artUri,origin=null).withQueueOrigin(updated) else t
                    }
                    currentRecord=queue.copy(tracks=changed,artUri=if(queue.id==updated.id)updated.artUri else queue.artUri,
                        colors=if(queue.id==updated.id)updated.colors else queue.colors)
                    controller?.let { c ->
                        changed.forEachIndexed { index,t ->
                            if(!t.isRemoteTrack && t.id in ids && c.mediaItemCount>index && c.getMediaItemAt(index).mediaId==t.id)
                                playbackItem(app,if(queue.isNativePlaylist)queue else updated,t)?.let { c.replaceMediaItem(index,it) }
                        }
                    }
                }
            }
            saveLocal()
        }
    }
    private fun palette(uri:String?):List<Color> {
        if(uri==null)return listOf(Color(0xff91849a),Color(0xff54485d),Color(0xff292331))
        paletteCache.get(uri)?.let { return it }
        return runCatching {
            val options=BitmapFactory.Options().apply {inSampleSize=4}
            val bitmap=openCoverStream(app, Uri.parse(uri))?.use { BitmapFactory.decodeStream(it,null,options) } ?: error("Invalid art")
            val p=Palette.from(bitmap).maximumColorCount(12).generate()
            val swatches=p.swatches.sortedByDescending { it.population }.map { Color(it.rgb) }
            bitmap.recycle(); swatches.ifEmpty { listOf(Color(0xff6d6574)) }.also { paletteCache.put(uri,it) }
        }.onFailure { ErrorReporter.report("artwork", "extract_palette", it) }.getOrDefault(listOf(Color(0xff6d6574)))
    }
    private fun saveLocal() {
        val data=JSONArray()
        localRecords.forEach { r -> data.put(JSONObject().apply {
            put("id",r.id);put("title",r.title);put("artist",r.artist);put("art",r.artUri ?: "");put("uri",r.tracks.first().uri);put("seconds",r.tracks.first().seconds)
            put("colors",JSONArray(r.colors.map { it.toArgb() }))
        }) }
        prefs.edit().putString("local",data.toString()).putStringSet("downloaded_audio",downloadedIds)
            .putString("downloaded_sources",JSONObject(downloadSources).toString()).apply()
    }
    private fun readLocal():List<Record> = runCatching {
        val a=JSONArray(prefs.getString("local","[]"))
        (0 until a.length()).map { i ->
            val o=a.getJSONObject(i);val id=o.getString("id");val title=o.getString("title");val c=o.getJSONArray("colors")
            Record(id,title,o.getString("artist"),Source.LOCAL,"Local audio",artUri=o.optString("art").ifBlank { null },tracks=listOf(Track(title,o.getInt("seconds"),o.getString("uri"),id)),colors=(0 until c.length()).map { Color(c.getInt(it)) })
        }
    }.getOrDefault(emptyList())
    override fun onCleared() {
        historyStore.unobserve(historyListener)
        soundPrefs.unregisterOnSharedPreferenceChangeListener(soundPrefsListener)
        deviceEqMonitor.unobserve(deviceEqObserver)
        prefs.unregisterOnSharedPreferenceChangeListener(downloadListener)
        MediaController.releaseFuture(future); super.onCleared()
    }
}
