package `in`.nishantapps.vesper.ui.library

import `in`.nishantapps.vesper.core.state.RoomModel
import `in`.nishantapps.vesper.data.downloads.*
import `in`.nishantapps.vesper.ui.components.*

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun DownloadAudioContent(m:RoomModel,onDone:()->Unit) {
    var url by remember{mutableStateOf("")}
    var hiRes by remember{mutableStateOf(true)}
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=20.dp).padding(bottom=24.dp),
        verticalArrangement=Arrangement.spacedBy(14.dp)) {
        Headline("Download audio",28)
        Text("Paste a Tidal track link, direct HTTPS audio link or .m3u8 playlist. Only download music you have permission to save.",
            color=Muted,fontSize=13.sp,lineHeight=19.sp)
        TidalLookup { url=it; m.clearDownloadError() }
        BasicTextField(value=url,onValueChange={url=it;m.clearDownloadError()},singleLine=true,
            textStyle=TextStyle(color=Ink,fontSize=15.sp),cursorBrush=SolidColor(Accent),
            modifier=Modifier.fillMaxWidth().glass(20).padding(16.dp),
            decorationBox={field->Box{if(url.isBlank())Text("https://…/audio.mp3 or …/index.m3u8",color=Muted,fontSize=15.sp);field()}})
        if(tidalTrackId(url)!=null) {
            Text("FLACidal sends this track ID to third-party services. Hi-Res may fall back to standard FLAC. 250 MB limit.",color=Muted,fontSize=13.sp)
            Row(verticalAlignment=Alignment.CenterVertically) {
                androidx.compose.material3.Switch(checked=hiRes,onCheckedChange={hiRes=it})
                Text(if(hiRes) "  Prefer Hi-Res FLAC" else "  Lossless FLAC",color=Ink)
            }
        } else DownloadQualityPicker(m)
        if(url.isNotBlank())Primary("Download",RecordIcons.Download,Modifier.fillMaxWidth()){m.downloadAudio(url.trim(),if(hiRes) "HI_RES" else "LOSSLESS")}
        val active=m.downloadTasks.filter{it.error==null}
        if(active.isNotEmpty()) {
            Text("Queue · ${active.size}",color=Muted,fontSize=13.sp)
            val currentId=m.downloadProgress?.taskId
            active.take(6).forEach { task -> DownloadTaskRow(m,task,m.downloadProgressById[task.id] ?: if(task.id==currentId)m.downloadProgress else null) }
        }
        if(m.downloadFailedCount>0) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text("${m.downloadFailedCount} failed",Modifier.weight(1f),color=Muted,fontSize=13.sp)
                GlassActionButton(onClick={m.retryAllDownloads()}){Text("Retry all")}
            }
        }
        m.downloadError?.let{Text(it,color=Accent,fontSize=13.sp)}
        DownloadStorageCard(m)
        Primary("Done",RecordIcons.Done,Modifier.fillMaxWidth(),onClick=onDone)
    }
}


@Composable
private fun TidalLookup(select:(String)->Unit) {
    val context=LocalContext.current.applicationContext
    val clipboard=LocalClipboardManager.current
    val scope=rememberCoroutineScope()
    var query by remember{mutableStateOf("")}
    var busy by remember{mutableStateOf(false)}
    var hits by remember{mutableStateOf(emptyList<TidalHit>())}
    var note by remember{mutableStateOf("")}
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        BasicTextField(value=query,onValueChange={query=it.take(200);hits=emptyList();note=""},
            singleLine=true,enabled=!busy,textStyle=TextStyle(color=Ink,fontSize=15.sp),
            cursorBrush=SolidColor(Accent),modifier=Modifier.fillMaxWidth().glass(20).padding(16.dp),
            decorationBox={field->Box{if(query.isEmpty())Text("Song title and artist",color=Muted);field()}})
        Text("Search sends your query to FLACidal’s third-party providers.",color=Muted,fontSize=12.sp)
        GlassActionButton(enabled=!busy && query.isNotBlank(),onClick={
            val text=query.trim()
            busy=true;note="";hits=emptyList()
            scope.launch {
                try {
                    hits=withContext(Dispatchers.IO){Flacidal.search(context,text)}
                    if(hits.isEmpty())note="No tracks found. Try adding the artist."
                } catch(e:CancellationException){throw e}
                catch(e:LinkageError){note="FLACidal library unavailable for this device."}
                catch(e:Exception){note="Search unavailable. Retry or paste a Tidal URL below."}
                finally {busy=false}
            }
        }) {Text(if(busy) "Searching…" else "Search Tidal")}
        if(note.isNotEmpty())Text(note,color=Muted,fontSize=13.sp)
        hits.forEach { hit ->
            val time=if(hit.seconds>0) " · ${hit.seconds/60}:${(hit.seconds%60).toString().padStart(2,'0')}" else ""
            Column(Modifier.fillMaxWidth().glass(16).padding(12.dp)) {
                Text(hit.title,color=Ink,fontWeight=FontWeight.SemiBold)
                Text(hit.artist+time,color=Muted,fontSize=13.sp)
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    GlassActionButton(onClick={select(hit.url);hits=emptyList();note="Selected: ${hit.title} · ${hit.artist}"}){Text("Use link")}
                    GlassActionButton(onClick={clipboard.setText(AnnotatedString(hit.url));note="Copied ${hit.url}"}){Text("Copy URL")}
                }
            }
        }
    }
}
