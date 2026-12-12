package `in`.nishantapps.vesper.ui.search

import `in`.nishantapps.vesper.core.model.*
import `in`.nishantapps.vesper.core.state.*
import `in`.nishantapps.vesper.data.catalog.*
import `in`.nishantapps.vesper.ui.components.*
import `in`.nishantapps.vesper.ui.home.*

import `in`.nishantapps.vesper.data.downloads.Flacidal
import `in`.nishantapps.vesper.data.downloads.TidalHit
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun updatedSearchHistory(old:List<String>,input:String):List<String> {
    val query=input.trim().take(200)
    if(query.isBlank())return old
    return (listOf(query)+old.filterNot { it.equals(query,true) }).take(12)
}

internal fun localSearchMatches(records:List<Record>,query:String):List<Record> {
    val words=query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    if(words.isEmpty())return emptyList()
    return records.filter { record ->
        val text=record.title+" "+record.artist
        words.all { text.contains(it,ignoreCase=true) }
    }.distinctBy { it.id }
}

@Composable
internal fun SearchScreen(m:RoomModel,scroll:LazyListState,bottomClearance:Dp,topClearance:Dp) {
    val query=m.searchInput
    val tab=m.searchTab
    val context=LocalContext.current.applicationContext
    val prefs=remember(context){context.getSharedPreferences("tidal_search",0)}
    var enabled by remember{mutableStateOf(prefs.getBoolean("enabled",false))}
    val showTidal=enabled && query.isNotBlank() && (tab==5 || tab==3)
    var hits by remember(showTidal,query){mutableStateOf(emptyList<TidalHit>())}
    var status by remember(showTidal,query){mutableStateOf("Searching Tidal…")}
    LaunchedEffect(showTidal,query) {
        if(!showTidal)return@LaunchedEffect
        delay(550)
        try {
            hits=withContext(Dispatchers.IO){Flacidal.search(context,query)}
            status=if(hits.isEmpty())"No Tidal matches" else "Tap to play · FLAC requested"
        } catch(e:CancellationException){throw e}
        catch(e:LinkageError){status="FLACidal library missing or incompatible"}
        catch(e:Exception){status="Tidal search unavailable"}
    }
    val blank=query.isBlank()
    var retry by remember { mutableIntStateOf(0) }
    var handledRetry by remember { mutableIntStateOf(0) }
    var focused by remember { mutableStateOf(false) }
    var initialRequestStarted by remember(m.youtubeAccountRevision) { mutableStateOf(false) }
    val focus=LocalFocusManager.current
    val keyboard=LocalSoftwareKeyboardController.current
    val kind=if(blank)null else when(tab) {
        0 -> YouTubeKind.ALBUM
        1 -> YouTubeKind.ARTIST
        2 -> YouTubeKind.PLAYLIST
        3,4 -> YouTubeKind.SONG
        else -> null
    }
    val filter=if(blank)null else when(tab) {
        0 -> YouTubeSearchFilter.ALBUM
        1 -> YouTubeSearchFilter.ARTIST
        2 -> if(m.playlistSearchFilter==0)YouTubeSearchFilter.FEATURED_PLAYLIST else YouTubeSearchFilter.COMMUNITY_PLAYLIST
        3 -> YouTubeSearchFilter.SONG
        4 -> YouTubeSearchFilter.VIDEO
        else -> null
    }
    fun submit(value:String) {
        val normalized=value.trim().take(200)
        m.searchInput=normalized
        m.rememberSearch(normalized)
        focus.clearFocus();keyboard?.hide()
    }
    fun open(record:Record) {
        m.rememberSearch(query)
        focus.clearFocus();keyboard?.hide()
        m.open(record)
    }
    LaunchedEffect(query,focused,m.youtubeAccountRevision) {
        if(focused && !blank)m.loadSearchSuggestions(query)
    }
    LaunchedEffect(query,kind,filter,m.youtubeAccountRevision,retry) {
        val force=retry!=handledRetry
        handledRetry=retry
        initialRequestStarted=true
        m.loadRemoteSearch(query,kind,force,filter)
    }
    val matches=m.displayedSearchQuery==query.trim() &&
        m.displayedSearchKind==kind && m.displayedSearchFilter==filter?.value
    val results=if(matches)m.remoteSearch.distinctBy { it.id } else emptyList()
    val local=remember(m.localRecords,query,tab) {
        if(tab==5 || tab==3)localSearchMatches(m.localRecords,query) else emptyList()
    }
    val suggestions=m.searchSuggestions.takeIf {
        focused && !blank && m.suggestionQuery==query.trim().take(200)
    }
    LaunchedEffect(blank,m.youtubeAccountRevision) {
        if(blank && m.remoteExplore==null) m.loadRemoteExplore()
    }
    val loading=!matches || m.remoteSearchLoading || (!initialRequestStarted && results.isEmpty())
    val error=m.remoteSearchError.takeIf { matches }
    Column(Modifier.fillMaxSize().padding(top=(topClearance-64.dp).coerceAtLeast(0.dp))) {
        // Persistent search field, independent of the results viewport.
        Row(Modifier.fillMaxWidth().padding(start=20.dp,end=20.dp,top=12.dp,bottom=10.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Text("Search",color=Ink,fontSize=24.sp,fontWeight=FontWeight.Medium)
        }
        Row(Modifier.padding(horizontal=16.dp).fillMaxWidth().height(54.dp)
            .glass(27,1.15f).padding(start=16.dp,end=4.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Icon(RecordIcons.Search,null,Modifier.size(23.dp),tint=Muted)
            Spacer(Modifier.width(12.dp))
            BasicTextField(value=query,onValueChange={m.searchInput=it.take(200)},
                modifier=Modifier.weight(1f).onFocusChanged { focused=it.isFocused },
                singleLine=true,textStyle=TextStyle(color=Ink,fontSize=16.sp),
                cursorBrush=SolidColor(Accent),
                keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),
                keyboardActions=KeyboardActions(onSearch={submit(query)}),
                decorationBox={ inner ->
                    Box {
                        if(blank)Text("Songs, artists, albums…",color=Muted,fontSize=16.sp,maxLines=1)
                        inner()
                    }
                })
            if(!blank) IconButton(onClick={m.searchInput="";m.searchTab=5}) {
                Icon(RecordIcons.Close,"Clear search",tint=Muted)
            }
        }
        if(!blank) {
            LazyRow(contentPadding=PaddingValues(horizontal=16.dp,vertical=10.dp),
                horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                items(listOf(5 to "All",3 to "Songs",0 to "Albums",1 to "Artists",2 to "Playlists",4 to "Videos"),key={it.first}) { (index,label) ->
                    SearchFilterChip(label,tab==index) {
                        m.searchTab=index
                        submit(query)
                    }
                }
            }
            if(tab==2) Row(Modifier.padding(start=16.dp,end=16.dp,bottom=8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                SearchFilterChip("Featured",m.playlistSearchFilter==0){m.selectPlaylistSearchFilter(0);submit(query)}
                SearchFilterChip("Community",m.playlistSearchFilter==1){m.selectPlaylistSearchFilter(1);submit(query)}
            }
        } else Spacer(Modifier.height(14.dp))
        LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=scroll,
            contentPadding=PaddingValues(start=16.dp,end=16.dp,top=6.dp,bottom=bottomClearance+16.dp),
            verticalArrangement=Arrangement.spacedBy(6.dp)) {
            if(blank && m.recentSearches.isNotEmpty()) {
                item("history-heading") {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        SearchHeading("Recent searches")
                        Spacer(Modifier.weight(1f))
                        GlassActionButton(onClick=m::clearRecentSearches){Text("Clear all")}
                    }
                }
                items(m.recentSearches,key={"history:"+it}) { recent ->
                    Row(Modifier.fillMaxWidth().height(44.dp),verticalAlignment=Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).fillMaxHeight().clickable{submit(recent)}.padding(horizontal=8.dp),
                            verticalAlignment=Alignment.CenterVertically) {
                            Icon(RecordIcons.History,null,Modifier.size(20.dp),tint=Muted)
                            Spacer(Modifier.width(12.dp))
                            Text(recent,color=Ink,maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                        IconButton(onClick={m.removeRecentSearch(recent)}) {
                            Icon(RecordIcons.Close,"Remove recent search",Modifier.size(17.dp),tint=Muted)
                        }
                    }
                }
                item("history-space"){Spacer(Modifier.height(10.dp))}
            }
            if(suggestions!=null && (suggestions.queries.isNotEmpty() || suggestions.records.isNotEmpty())) {
                item("suggestion-title"){SearchHeading("Suggestions")}
                items(suggestions.queries.distinct().take(5),key={"suggest:"+it}) { suggestion ->
                    Row(Modifier.fillMaxWidth().height(44.dp).clickable{submit(suggestion)}.padding(horizontal=8.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Icon(RecordIcons.Search,null,Modifier.size(18.dp),tint=Muted)
                        Spacer(Modifier.width(12.dp))
                        Text(suggestion,Modifier.weight(1f),color=Ink,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Icon(RecordIcons.Chevron,null,Modifier.size(18.dp),tint=Muted)
                    }
                }
                items(suggestions.records.distinctBy { it.id }.take(3),key={"suggest-record:"+it.id}) { record ->
                    SearchResultRow(record,m=m){open(record)}
                }
            }
            if(!blank && (tab==5 || tab==3)) {
                item("tidal-header") {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end=8.dp)) {
                            Text("Tidal · Lossless",color=Ink,fontWeight=FontWeight.SemiBold)
                            Text(if(enabled)status else "Also send searches to FLACidal providers",color=Muted,fontSize=12.sp)
                        }
                        Switch(checked=enabled,onCheckedChange={enabled=it;prefs.edit().putBoolean("enabled",it).apply()})
                    }
                }
                if(showTidal && hits.isNotEmpty())item("tidal-tracks") {
                    LazyRow(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        items(hits,key={it.id}) { hit ->
                            Column(Modifier.width(250.dp).glass(18).clickable {
                                focus.clearFocus();keyboard?.hide();m.rememberSearch(query)
                                val key="tidal-track-${hit.id}"
                                val song=Track(hit.title,hit.seconds.coerceAtLeast(0),"vesper-flac://${hit.id}/audio.flac",key,artist=hit.artist)
                                m.play(Record(key,hit.title,hit.artist,Source.LOCAL,"Tidal",tracks=listOf(song)))
                            }.padding(14.dp)) {
                                Text(hit.title,color=Ink,maxLines=1,overflow=TextOverflow.Ellipsis,fontWeight=FontWeight.SemiBold)
                                Text(hit.artist,color=Muted,maxLines=1,overflow=TextOverflow.Ellipsis)
                                Text(hit.url,color=Accent,fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            if(local.isNotEmpty()) {
                item("local-title"){SearchHeading("On your device")}
                items(local,key={"local:"+it.id}){record->SearchResultRow(record,m=m){open(record)}}
            }
            if(blank) {
                val moods=m.remoteExplore?.moodsAndGenres.orEmpty().distinctBy { it.endpoint }.take(24)
                if(moods.isNotEmpty()) {
                    item("moods-heading"){SearchHeading("Moods & genres")}
                    item("moods-rail") {
                        LazyRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            items(moods,key={it.endpoint.toString()}) { mood ->
                                Row(Modifier.width(150.dp).height(54.dp).glass(16).clickable {
                                    focus.clearFocus();keyboard?.hide()
                                    m.openBrowse(mood.endpoint,mood.title)
                                }.padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                                    Text(mood.title,Modifier.weight(1f),color=Ink,fontSize=13.sp,
                                        fontWeight=FontWeight.Medium,maxLines=2,overflow=TextOverflow.Ellipsis)
                                    Icon(RecordIcons.Chevron,null,Modifier.size(17.dp),tint=Accent)
                                }
                            }
                        }
                    }
                }
            }
            item("results-heading"){SearchHeading(if(blank)"Explore music" else "Results")}
            if(loading && results.isEmpty()) {
                items(6,key={"loading:"+it}) { SearchSkeletonRow() }
            } else if(error!=null && results.isEmpty()) {
                item("search-error") {
                    Column(Modifier.fillMaxWidth().glass(22).padding(18.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text("Couldn't load music",color=Ink,fontWeight=FontWeight.Medium)
                        Text("Check your connection and try again.",color=Muted,fontSize=13.sp)
                        GlassActionButton(onClick={retry++}){Text("Retry")}
                    }
                }
            } else if(results.isEmpty()) {
                item("search-empty") {
                    Column(Modifier.fillMaxWidth().padding(vertical=32.dp),
                        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Icon(RecordIcons.Search,null,Modifier.size(32.dp),tint=Muted)
                        Text(if(blank)"Nothing to explore yet" else "No matching music",color=Ink,fontWeight=FontWeight.Medium)
                        Text(if(blank)"Try searching for a song or artist." else "Try a different title, artist or filter.",color=Muted,fontSize=13.sp)
                    }
                }
            } else {
                items(results,key={"result:"+it.id}){record->SearchResultRow(record,video=tab==4 && !blank,m=m){open(record)}}
            }
            if(results.isNotEmpty() && (loading || m.searchContinuation!=null || error!=null)) {
                item("more-results") {
                    Row(Modifier.fillMaxWidth().padding(vertical=12.dp),horizontalArrangement=Arrangement.Center) {
                        if(loading)CircularProgressIndicator(Modifier.size(24.dp),strokeWidth=2.dp,color=Accent)
                        else GlassActionButton(onClick={if(m.searchContinuation!=null)m.loadMoreRemote() else retry++}) {
                            Text(if(error!=null)"Retry" else "Load more results")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchHeading(label:String) {
    Text(label,Modifier.padding(start=4.dp,top=8.dp,bottom=6.dp),fontSize=19.sp,color=Ink,fontWeight=FontWeight.Medium)
}

@Composable
internal fun SearchFilterChip(label:String,active:Boolean,onClick:()->Unit) {
    Row(Modifier.height(40.dp).glass(20,if(active)1.55f else .65f)
        .clickable(role=Role.Tab,onClick=onClick).semantics { selected=active }.padding(horizontal=15.dp),
        verticalAlignment=Alignment.CenterVertically) {
        Text(label,color=if(active)Accent else Ink,fontWeight=if(active)FontWeight.SemiBold else FontWeight.Normal,
            fontSize=13.sp,maxLines=1)
    }
}

@Composable
internal fun SearchResultRow(record:Record,video:Boolean=false,m:RoomModel?=null,onClick:()->Unit) {
    val artist=record.remoteKind==YouTubeKind.ARTIST
    val song=record.playsDirectlyOnTap()
    val kind=when {
        record.isNativePlaylist -> "Playlist · ${record.tracks.size} songs"
        record.source==Source.LOCAL -> "On device"
        video -> "Video"
        artist -> "Artist"
        record.remoteKind==YouTubeKind.ALBUM -> "Album"
        record.remoteKind==YouTubeKind.PLAYLIST -> "Playlist"
        else -> "Song"
    }
    val subtitle=if(artist || record.artist.isBlank())kind else "$kind · ${record.artist}"
    Row(Modifier.fillMaxWidth().height(74.dp).glass(18,.65f).then(if(m!=null) Modifier.songClickable(m,record,onClick=onClick) else Modifier.clickable(onClick=onClick)).padding(horizontal=9.dp),
        verticalAlignment=Alignment.CenterVertically) {
        Cover(record,Modifier.size(54.dp).clip(if(artist)CircleShape else RoundedCornerShape(10.dp)))
        Column(Modifier.weight(1f).padding(horizontal=12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(record.title,color=Ink,fontSize=15.sp,fontWeight=FontWeight.Medium,maxLines=1,minLines=1,overflow=TextOverflow.Ellipsis)
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Text(subtitle,color=Muted,fontSize=12.sp,maxLines=1,minLines=1,overflow=TextOverflow.Ellipsis,
                    modifier=Modifier.weight(1f,fill=false))
                if(song && m!=null) record.tracks.firstOrNull()?.let { track -> QualityBadges(m,track) }
            }
        }
        if(song && m!=null) IconButton(onClick={m.openSongMenu(record)},modifier=Modifier.size(40.dp)) { Icon(RecordIcons.More,"Song options",tint=Muted) }
        else if(song)GlassIcon(RecordIcons.Play,"Play "+record.title,size=36,onClick=onClick)
        else Icon(RecordIcons.Chevron,null,Modifier.size(21.dp),tint=Muted)
    }
}

@Composable
internal fun SearchSkeletonRow() {
    val phase=rememberInfiniteTransition(label="search shimmer").animateFloat(-.8f,1.8f,
        infiniteRepeatable(tween(1900,easing=LinearEasing)),label="search shimmer phase")
    Row(Modifier.fillMaxWidth().height(74.dp).glass(18,.65f).padding(horizontal=9.dp),
        verticalAlignment=Alignment.CenterVertically) {
        SkeletonBlock(Modifier.size(54.dp),10,phase)
        Column(Modifier.weight(1f).padding(horizontal=12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            SkeletonBlock(Modifier.fillMaxWidth(.78f).height(14.dp),5,phase)
            SkeletonBlock(Modifier.fillMaxWidth(.48f).height(10.dp),5,phase)
        }
        SkeletonBlock(Modifier.size(32.dp),16,phase)
    }
}
