package `in`.nishantapps.vesper.data.downloads

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.IBinder
import android.os.SystemClock
import `in`.nishantapps.vesper.MainActivity
import `in`.nishantapps.vesper.data.catalog.InnerTubeClient
import `in`.nishantapps.vesper.playback.AudioTransport
import `in`.nishantapps.vesper.playback.InnerTubeXAudioProvider
import `in`.nishantapps.vesper.playback.canSaveOffline
import `in`.nishantapps.vesper.playback.playbackScope
import com.metrolist.innertubex.extraction.AudioQuality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Foreground download worker. Up to [MAX_PARALLEL_DOWNLOADS] tracks transfer at once; each track
 * keeps its own partial file and resume point, so concurrency cannot mix two streams. The queue
 * itself lives in [DownloadQueue] so work survives the service, the process and a reboot.
 */
class DownloadService:Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var runner:Job?=null
    /** Every in-flight transfer, by task id: the notification and the commands read this. */
    private val running=java.util.concurrent.ConcurrentHashMap<String,Job>()
    private var completedCount=0
    private var lastPersist=0L
    private var lastSampleAt=0L
    private var lastSampleBytes=0L
    private var expectedTotal=0
    private val manager get()=getSystemService(NotificationManager::class.java)
    private val connectivity get()=getSystemService(ConnectivityManager::class.java)

    private val networkCallback=object:ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network:Network) { networkChanged() }
        override fun onCapabilitiesChanged(network:Network,capabilities:NetworkCapabilities) { networkChanged() }
    }

    companion object {
        private const val CHANNEL="downloads"
        private const val DONE_CHANNEL="downloads_done"
        private const val NOTIFICATION_ID=820
        private const val SUMMARY_ID=821
        fun pauseActive(c:Context) {
            runCatching{c.startService(Intent(c,DownloadService::class.java).setAction("pause_active"))}
        }
        fun cancelActive(c:Context,id:String) {
            runCatching{c.startService(Intent(c,DownloadService::class.java).setAction("cancel").putExtra("id",id))}
        }
        /** A short, URL-free explanation safe to show in the UI and notifications. */
        internal fun failureMessage(error:Throwable):String {
            val raw=generateSequence(error){it.cause}.mapNotNull{it.message}.firstOrNull{it.isNotBlank()}
                ?: "Download failed."
            val clean=raw.replace(Regex("""https?://\S+"""),"[link]").replace(Regex("""\s+""")," ").trim()
            return when {
                clean.contains("account",true) -> "Sign in with the account that started this download."
                clean.contains("no supported",true) -> "This song is only available as a stream that can't be saved."
                clean.contains("250 MB",true) -> "Audio exceeds the 250 MB limit."
                clean.contains("audio file",true) -> "This link does not return an audio file."
                clean.contains("HTTP",true) -> clean.take(120)
                clean.length in 1..120 -> clean
                else -> "Download failed. Retry when the source is available."
            }
        }
    }

    override fun onBind(intent:Intent?):IBinder?=null

    override fun onCreate() {
        super.onCreate()
        DownloadQueue.init(this)
        DownloadLog.info("service_created","queued="+DownloadQueue.tasks.value.size)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,"Downloads",NotificationManager.IMPORTANCE_LOW).apply {
            description="Progress of audio downloads"
            setShowBadge(false)
        })
        manager.createNotificationChannel(NotificationChannel(DONE_CHANNEL,"Download results",NotificationManager.IMPORTANCE_MIN).apply {
            description="Completed and failed downloads"
            setShowBadge(false)
        })
        runCatching{connectivity.registerDefaultNetworkCallback(networkCallback)}
    }

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        DownloadQueue.init(this)
        DownloadLog.info("service_command","action="+(intent?.action?.takeIf{it in setOf("pause","pause_active","cancel","retry","resume","pause_all","resume_all")} ?: "start"))
        when(intent?.action) {
            "pause" -> intent.getStringExtra("id")?.let{ id -> running[id]?.cancel() }
            "pause_active" -> running.values.forEach{it.cancel()}
            "cancel" -> {
                val id=intent.getStringExtra("id")
                if(id!=null)running[id]?.cancel()
            }
            "retry" -> {
                val id=intent.getStringExtra("id")
                if(id!=null)DownloadQueue.retry(this,id) else DownloadQueue.retryAll(this)
            }
            "resume" -> {
                val id=intent.getStringExtra("id")
                if(id!=null)DownloadQueue.resume(this,id) else DownloadQueue.resumeAll(this)
            }
            "pause_all" -> DownloadQueue.pauseAll(this)
            "resume_all" -> DownloadQueue.resumeAll(this)
        }
        ensureRunner()
        return START_STICKY
    }

    private fun networkChanged() {
        if(!DownloadQueue.wifiOnly(this))return
        val waiting=DownloadQueue.tasks.value.any{it.wifiHold}
        if(waiting && unmetered()) {
            DownloadLog.info("network_unmetered")
            DownloadQueue.releaseWifiHold(this)
            ensureRunner()
        }
    }

    private fun unmetered():Boolean=runCatching {
        val capabilities=connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return@runCatching false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    private fun ensureRunner() {
        if(runner?.isActive==true)return
        val tasks=DownloadQueue.tasks.value
        if(DownloadQueue.pausedAll.value || tasks.none{it.ready}) {
            if(tasks.any{it.wifiHold}) {
                showWaiting()
                return
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if(!startForegroundCompat(buildNotification(null))) {
            stopSelf()
            return
        }
        completedCount=0
        runner=scope.launch {
            try { runQueue() } finally { runner=null }
        }
    }

    private fun startForegroundCompat(notification:Notification):Boolean=try {
        if(android.os.Build.VERSION.SDK_INT>=29)
            startForeground(NOTIFICATION_ID,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIFICATION_ID,notification)
        true
    } catch(error:Exception) {
        DownloadLog.failure("foreground_start_failed",error)
        false
    }

    private suspend fun runQueue() {
        while(true) {
            if(DownloadQueue.pausedAll.value)break
            if(DownloadQueue.wifiOnly(this) && !unmetered()) {
                DownloadQueue.holdForWifi(this)
                break
            }
            val ready=DownloadQueue.tasks.value.filter{it.ready}
            if(ready.isEmpty())break
            // Fill the free slots with tasks that are not already moving.
            val free=(MAX_PARALLEL_DOWNLOADS-running.size).coerceAtLeast(0)
            if(free>0) {
                val starts=ready.filterNot{running.containsKey(it.id)}.take(free)
                if(starts.isEmpty())break
                expectedTotal=DownloadQueue.tasks.value.count{it.ready}
                lastSampleAt=SystemClock.elapsedRealtime()
                lastSampleBytes=0L
                starts.forEach(::startTask)
                if(running.size>1)
                    DownloadLog.info("parallel_started","active="+running.size+" slots="+MAX_PARALLEL_DOWNLOADS)
            }
            if(running.isEmpty())break
            // Wake as soon as any single transfer ends, so a freed slot is refilled immediately.
            val snapshot=running.values.toList()
            select<Unit> { snapshot.forEach { job -> job.onJoin {} } }
        }
        finishRun()
    }

    /** Starts one transfer and removes it from [running] as soon as it stops. */
    private fun startTask(task:DownloadTask) {
        DownloadQueue.activeIds.value=DownloadQueue.activeIds.value+task.id
        val job=scope.launch {
            try {
                execute(task)
            } finally {
                running.remove(task.id)
                DownloadQueue.clearProgress(task.id)
                DownloadQueue.activeIds.value=DownloadQueue.activeIds.value-task.id
                updateNotification(null)
            }
        }
        running[task.id]=job
        updateNotification(null)
    }

    private fun finishRun() {
        DownloadQueue.progress.value=null
        val waiting=DownloadQueue.tasks.value.filter{it.wifiHold}
        val healthy=DownloadQueue.tasks.value.filter{it.ready}
        DownloadLog.info("queue_run_finished","completed=$completedCount waiting="+waiting.size+" ready="+healthy.size)
        if(completedCount>0)postCompletion()
        if(waiting.isNotEmpty() && healthy.isEmpty() && !DownloadQueue.pausedAll.value) {
            showWaiting()
            return
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopIfIdle()
    }

    private fun stopIfIdle() {
        if(DownloadQueue.tasks.value.none{it.ready} && DownloadQueue.tasks.value.none{it.wifiHold})stopSelf()
    }

    private suspend fun execute(task:DownloadTask) {
        val store=AudioDownloads(this)
        val savedId=DownloadQueue.savedId(task.id)
        val tag="task="+DownloadLog.task(task.id)
        try {
            if(task.source!=null && offlineFile(this,task.source)!=null) {
                DownloadLog.info("already_saved",tag)
                DownloadQueue.update(this,DownloadQueue.tasks.value.filterNot{it.id==task.id})
                return
            }
            val resumeFrom=store.partialBytes(savedId)
            DownloadLog.info("task_started","$tag quality="+task.quality.name+" trigger="+task.trigger.name+" resume_bytes=$resumeFrom attempts="+task.attempts)
            var logAt=0L
            var lastBytes=resumeFrom
            var lastAt=SystemClock.elapsedRealtime()
            val report:(Long,Long?)->Unit={bytes,total->
                val now=SystemClock.elapsedRealtime()
                val elapsed=now-lastAt
                val speed=if(elapsed>=400L) ((bytes-lastBytes)*1000L/elapsed).coerceAtLeast(0L) else 0L
                if(elapsed>=400L) { lastAt=now;lastBytes=bytes }
                val position=DownloadQueue.tasks.value.count{it.ready && it.id!=task.id}
                val snapshot=DownloadProgress(task.progressTitle(),bytes,total,task.source ?: task.id,task.id,
                    DownloadState.ACTIVE,speed,if(expectedTotal>0)(expectedTotal-position).coerceAtLeast(0) else 0,
                    expectedTotal,resumeFrom)
                if(now-logAt>=2000L || logAt==0L) {
                    DownloadLog.info("progress","$tag bytes=$bytes total=${total ?: -1} speed_Bps=$speed")
                    logAt=now
                }
                DownloadQueue.publish(snapshot)
                updateNotification(snapshot)
                if(now-lastPersist>=3000L) {
                    lastPersist=now
                    DownloadQueue.updateTask(this,task.id){it.copy(bytesDone=bytes)}
                }
            }
            val onValidator:(String?,Long?)->Unit={validator,total->
                DownloadLog.info("resume_metadata","$tag validator_present="+(validator!=null)+" total="+(total ?: -1))
                DownloadQueue.updateTask(this,task.id){it.copy(validator=validator ?: it.validator,
                    bytesTotal=total ?: it.bytesTotal)}
            }
            val result=withContext(Dispatchers.IO) {
                val tidalId=tidalTrackId(task.uri)
                val transferResult=when {
                    tidalId!=null && task.flacQuality!=null && task.trigger==DownloadTrigger.LINK -> Flacidal.save(this@DownloadService,store,tidalId,
                        task.flacQuality,savedId,report)
                    task.scope!=null -> saveCatalog(store,task,savedId,resumeFrom,report,onValidator)
                    task.uri.startsWith("content://") || task.uri.startsWith("file://") ->
                        store.copy(Uri.parse(task.uri),task.title,savedId,report)
                    else -> saveLink(store,task,savedId,resumeFrom,report,onValidator)
                }
                val withCover=store.withOfflineCover(transferResult.saved,task.art)
                transferResult.copy(saved=withCover)
            }
            currentCoroutineContext().ensureActive()
            if(task.scope!=null && task.scope!=playbackScope(this))
                throw SavedCopyException("Account changed during download.")
            if(DownloadQueue.tasks.value.none{it.id==task.id})return
            DownloadQueue.register(this,task,result.saved,result.integrity)
            DownloadQueue.update(this,DownloadQueue.tasks.value.filterNot{it.id==task.id})
            completedCount++
            DownloadLog.info("completed","$tag bytes="+result.integrity.bytes+" bitrate_kbps="+result.integrity.bitrateKbps+" quality="+result.integrity.quality.name+" resumed_bytes="+result.resumedFrom)
            DownloadQueue.notice.value="Saved "+result.saved.title
            if(result.resumedFrom>0L)
                DownloadQueue.notice.value="Saved "+result.saved.title+" ("+formatBytes(result.resumedFrom)+" resumed)"
            DownloadQueue.refreshStorage(this)
            // Lyrics are fetched in parallel with the next transfer; failure never blocks the queue.
            task.scope?.let { accountScope ->
                val trackId=task.trackId ?: trackIdFor(task)
                scope.launch {
                    runCatching {
                        DownloadLyrics.capture(this@DownloadService,accountScope,trackId,task.remoteVideoId,
                            task.title,task.artist,task.collectionTitle.orEmpty(),result.saved.seconds)
                    }
                }
            }
        } catch(cancel:CancellationException) {
            DownloadLog.info("transfer_interrupted","$tag partial_bytes="+store.partialBytes(savedId))
            throw cancel
        } catch(error:Exception) {
            DownloadLog.failure("task_failed",error,"$tag partial_bytes="+store.partialBytes(savedId))
            val message=failureMessage(error)
            DownloadQueue.error.value=message
            DownloadQueue.updateTask(this,task.id){it.copy(error=message,attempts=(it.attempts+1).coerceAtMost(9),
                bytesDone=it.bytesDone)}
        } finally {
            DownloadQueue.clearProgress(task.id)
        }
    }

    /**
     * Saves a catalog track through whatever transport the provider offers. When the first
     * transport fails the other transports and the other quality tiers are tried, so only a
     * genuinely unsaveable stream (copy-protected DRM) ends the task.
     *
     * Resolution goes through the playback provider (`InnerTubeXAudioProvider`), not the catalog
     * client: a connected account's player document usually carries only `serverAbrStreamingUrl`,
     * and the catalog resolver refuses that while the provider builds the SABR bootstrap. The
     * provider instance is reused for the SABR chunks so bootstrap and auth stay consistent; the
     * catalog resolver stays as a second attempt per tier.
     */
    /** Download quality mapped onto the playback extractor's tiers. */
    private fun DownloadQuality.playbackQuality():AudioQuality=when(this) {
        DownloadQuality.LOW -> AudioQuality.LOW
        DownloadQuality.HIGH -> AudioQuality.HIGH
        // Not every innertubex build exposes a middle tier; the highest one is the safe choice.
        DownloadQuality.MEDIUM -> AudioQuality.values().firstOrNull{it.name=="MEDIUM"} ?: AudioQuality.HIGH
    }

    private suspend fun saveCatalog(store:AudioDownloads,task:DownloadTask,savedId:String,resumeFrom:Long,
        report:(Long,Long?)->Unit,onValidator:(String?,Long?)->Unit):SavedTransfer {
        if(task.scope!=playbackScope(this))throw SavedCopyException("Sign in with the account that started this download.")
        val video=task.uri.removePrefix("yt-track-")
        val client=InnerTubeClient(this)
        val provider=InnerTubeXAudioProvider(client)
        val tiers=linkedSetOf(task.quality).apply { DownloadQuality.entries.forEach{add(it)} }
        var last:Exception?=null
        var first=true
        try {
            for(tier in tiers) {
                val tag="task="+DownloadLog.task(task.id)+" quality="+tier.name
                DownloadLog.info("resolve_started","$tag path=provider")
                val stream=try {
                    provider.resolveAudio(video,tier.playbackQuality())
                } catch(cancel:CancellationException) {
                    throw cancel
                } catch(error:Exception) {
                    DownloadLog.failure("resolve_provider_failed",error,tag)
                    // Simpler second attempt: only plain URLs and HLS manifests, no SABR.
                    try {
                        DownloadLog.info("resolve_started","$tag path=catalog")
                        client.resolveAudio(video,tier)
                    } catch(cancel:CancellationException) {
                        throw cancel
                    } catch(fallback:Exception) {
                        DownloadLog.failure("resolve_failed",fallback,tag)
                        last=fallback
                        continue
                    }
                }
                DownloadLog.info("stream_resolved","$tag transport="+stream.transport.name+" bitrate_kbps="+stream.bitrateKbps+" bytes="+(stream.contentLength ?: -1))
                if(stream.bitrateKbps>0)
                    QualityCatalog.recordSingle("yt:"+video,stream.bitrateKbps,stream.mimeType)
                try {
                    val attemptResume=if(first)resumeFrom else 0L
                    DownloadLog.info("transport_attempt","$tag transport="+stream.transport.name+" resume_bytes=$attemptResume")
                    return when {
                        // A plain audio file: byte-exact resume and full verification.
                        stream.canSaveOffline() -> store.fetch(DownloadSource(stream.url,stream.headers,
                            task.title,task.artist,stream.mimeType,stream.bitrateKbps),savedId,attemptResume,
                            if(first)task.validator else null,report,onValidator)
                        // A playlist: segments are fetched, decrypted and concatenated.
                        stream.transport==AudioTransport.HLS -> store.fetchHls(stream.url,savedId,stream.headers,
                            stream.bitrateKbps,stream.mimeType,false,task.title,report)
                        // A session: byte ranges are assembled into one verified file.
                        stream.transport==AudioTransport.SABR -> store.fetchSabr(
                            provider.sabrChunks(stream).map { chunk ->
                                StreamChunk(chunk.startRange,chunk.endRangeExclusive,chunk.data)
                            },savedId,stream.contentLength,attemptResume,task.seconds,stream.mimeType,
                            task.title,report)
                        else -> throw StreamAttemptFailed(
                            "This track only streams in a copy-protected format that can't be saved.")
                    }
                } catch(cancel:CancellationException) {
                    throw cancel
                } catch(error:SavedCopyException) {
                    throw error
                } catch(error:Exception) {
                    DownloadLog.failure("transport_failed_fallback",error,tag)
                    last=error
                } finally {
                    first=false
                }
            }
        } finally {
            runCatching { provider.close() }
        }
        throw SavedCopyException(last?.message?.takeIf{it.isNotBlank()}
            ?: "No supported downloadable audio file.")
    }

    /** Saves a URL the user supplied: a direct audio file, or a playlist when it turns out to be one. */
    private suspend fun saveLink(store:AudioDownloads,task:DownloadTask,savedId:String,resumeFrom:Long,
        report:(Long,Long?)->Unit,onValidator:(String?,Long?)->Unit):SavedTransfer {
        if(isHlsManifestUrl(task.uri))
            return store.fetchHls(task.uri,savedId,emptyMap(),0,null,true,task.title,report)
        return try {
            store.fetch(DownloadSource(task.uri,title=task.title,artist=task.artist),savedId,resumeFrom,
                task.validator,report,onValidator)
        } catch(error:HlsManifestDetected) {
            DownloadLog.info("direct_to_hls","task="+DownloadLog.task(task.id))
            // The URL had no manifest suffix but served a playlist, so save it as one.
            store.fetchHls(error.url,savedId,emptyMap(),0,null,true,task.title,report)
        }
    }

    private fun trackIdFor(task:DownloadTask):String=
        task.trackId ?: ("yt-track-"+task.uri.removePrefix("yt-track-"))

    // ---- Notifications -----------------------------------------------------

    private fun currentTask():DownloadTask?=running.keys.firstOrNull()
        ?.let{id->DownloadQueue.tasks.value.firstOrNull{it.id==id}}

    private fun updateNotification(progress:DownloadProgress?) {
        runCatching{manager.notify(NOTIFICATION_ID,buildNotification(progress ?: DownloadQueue.progress.value))}
    }

    private fun actions(task:DownloadTask?):Array<Notification.Action> {
        val list=mutableListOf<Notification.Action>()
        fun action(code:Int,icon:Int,title:String,intent:Intent) {
            intent.setClass(this,DownloadService::class.java)
            list+=Notification.Action.Builder(icon,title,
                PendingIntent.getService(this,code,intent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build()
        }
        if(task!=null) {
            if(task.paused)action(1,android.R.drawable.ic_media_play,"Resume",
                Intent().setAction("resume").putExtra("id",task.id))
            else action(2,android.R.drawable.ic_media_pause,"Pause",Intent().setAction("pause").putExtra("id",task.id))
            action(3,android.R.drawable.ic_menu_close_clear_cancel,"Cancel",Intent().setAction("cancel").putExtra("id",task.id))
        }
        val waiting=DownloadQueue.tasks.value.count{it.ready}
        if(waiting>1) {
            if(DownloadQueue.pausedAll.value)action(4,android.R.drawable.ic_media_play,"Resume all",Intent().setAction("resume"))
            else action(5,android.R.drawable.ic_media_pause,"Pause all",Intent().setAction("pause_all"))
        }
        return list.toTypedArray()
    }

    private fun buildNotification(progress:DownloadProgress?):Notification {
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val task=currentTask()
        val queued=DownloadQueue.tasks.value.count{it.ready}
        val builder=Notification.Builder(this,CHANNEL).setContentIntent(open)
            .setSmallIcon(android.R.drawable.stat_sys_download).setOnlyAlertOnce(true).setOngoing(true)
            .setShowWhen(false).setColor(0xff6d6574.toInt())
        val inFlight=running.keys.mapNotNull{id->DownloadQueue.progressById.value[id]}
        if(running.size>1) {
            val bytes=inFlight.sumOf{it.bytes}
            val total=inFlight.mapNotNull{it.total}.takeIf{it.size==inFlight.size}?.sumOf{it}
            val percent=total?.takeIf{it>0}?.let{((bytes*100)/it).toInt()}
            val speed=inFlight.sumOf{it.bytesPerSecond}
            val parts=mutableListOf(running.size.toString()+" tracks")
            if(speed>0)parts+=formatBytes(speed)+"/s"
            if(bytes>0)parts+=formatBytes(bytes)+(total?.let{" / "+formatBytes(it)} ?: "")
            builder.setContentTitle("Downloading "+running.size+" tracks")
                .setContentText(parts.joinToString(" · "))
                .setProgress(100,percent ?: 0,percent==null)
            actions(task).forEach{builder.addAction(it)}
            return builder.build()
        }
        if(task==null) {
            builder.setContentTitle(if(queued>0)"Preparing downloads" else "Downloads paused")
                .setContentText(if(queued>0)queued.toString()+" waiting" else "Open Vesper to resume")
                .setProgress(0,0,queued>0)
        } else {
            val percent=progress?.fraction?.let{(it*100).toInt()}
            builder.setContentTitle(if(task.paused)task.title+" · Paused" else task.title)
            val parts=mutableListOf<String>()
            task.collectionTitle?.takeIf{it.isNotBlank()}?.let{parts+=it}
            progress?.let { value ->
                value.speedLabel().takeIf{it.isNotBlank()}?.let{parts+=it}
                if(value.bytes>0)parts+=formatBytes(value.bytes)+(value.total?.let{" / "+formatBytes(it)} ?: "")
                value.percent?.let{parts+=it.toString()+"%"}
                value.etaSeconds?.let{seconds->parts+=" ~"+formatDuration(seconds)+" left" }
            }
            if(queued>1)parts+=currentPosition().toString()+" of "+queued
            builder.setContentText(parts.joinToString(" · "))
            builder.setProgress(100,percent ?: 0,percent==null)
        }
        actions(task).forEach{builder.addAction(it)}
        return builder.build()
    }

    private fun currentPosition():Int {
        val ready=DownloadQueue.tasks.value.filter{it.ready}
        val index=ready.indexOfFirst{running.containsKey(it.id)}
        return if(index>=0)index+1 else 1
    }

    private fun formatDuration(seconds:Long):String=
        if(seconds>=3600)String.format(Locale.ROOT,"%d:%02d:%02d",seconds/3600,(seconds%3600)/60,seconds%60)
        else String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60)

    private fun showWaiting() {
        val notification=Notification.Builder(this,CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Waiting for Wi-Fi")
            .setContentText("Tap to download over mobile data")
            .setOnlyAlertOnce(true).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this,1,Intent(this,MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .build()
        startForegroundCompat(notification)
    }

    private fun postCompletion() {
        val notification=Notification.Builder(this,DONE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(if(completedCount==1)"Download complete" else completedCount.toString()+" downloads complete")
            .setContentText("Saved for offline listening")
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this,2,Intent(this,MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .build()
        runCatching{manager.notify(SUMMARY_ID,notification)}
    }

    override fun onDestroy() {
        runCatching{connectivity.unregisterNetworkCallback(networkCallback)}
        DownloadLog.info("service_destroyed")
        scope.cancel()
        super.onDestroy()
    }

    override fun onTimeout(startId:Int, fgsType:Int) {
        DownloadLog.warn("service_timeout","type=$fgsType")
        DownloadQueue.holdForWifi(this)
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}

/** Our own content problem, not a transient transport failure. */
internal class SavedCopyException(message:String):Exception(message)
