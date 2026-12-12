package `in`.nishantapps.vesper.playback

import `in`.nishantapps.vesper.BuildConfig
import `in`.nishantapps.vesper.data.downloads.healthyOfflineFile
import `in`.nishantapps.vesper.playback.audio.resolvedQuality
import com.metrolist.innertubex.extraction.AudioQuality

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import com.metrolist.innertubex.sabr.SabrChunk
import kotlinx.coroutines.flow.Flow
import java.io.RandomAccessFile
import java.io.File
import kotlin.math.min

/** Resolve on the loader worker; never block the playback or UI thread with network requests. */
@UnstableApi
internal class RemoteMediaSourceFactory(
    private val context: Context,
    private val provider: InnerTubeXAudioProvider,
    private val local: DefaultMediaSourceFactory,
    private val http: DataSource.Factory
) : MediaSource.Factory {
    private val cache = DirectAudioCache(provider, SystemClock::elapsedRealtime)
    private var errorPolicy: LoadErrorHandlingPolicy = DefaultLoadErrorHandlingPolicy()
    private var drmProvider: DrmSessionManagerProvider? = null

    fun invalidate() = cache.invalidate()
    override fun getSupportedTypes(): IntArray = local.supportedTypes
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory = apply {
        drmProvider = provider
        local.setDrmSessionManagerProvider(provider)
    }
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory = apply {
        errorPolicy = policy
        local.setLoadErrorHandlingPolicy(policy)
    }
    override fun createMediaSource(item: MediaItem): MediaSource {
        if (item.localConfiguration?.uri?.scheme == "vesper-flac") {
            return ProgressiveMediaSource.Factory(DataSource.Factory { TidalDataSource(context) })
                .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0)).createMediaSource(item)
        }
        if (item.localConfiguration?.uri?.scheme != "vesper-yt") return local.createMediaSource(item)
        // Keep the original MediaItem identity and account scope in the playlist.
        // The composite source resolves the local file at preparation time, including restored queues.
        return RemoteMediaSource(item, context, provider, cache, http, errorPolicy, drmProvider,local)
    }
}

@UnstableApi
private class RemoteMediaSource(
    private val item: MediaItem,
    private val context: Context,
    private val provider: InnerTubeXAudioProvider,
    private val cache: DirectAudioCache,
    private val http: DataSource.Factory,
    private val policy: LoadErrorHandlingPolicy,
    private val drmProvider: DrmSessionManagerProvider?,
    private val localFactory:DefaultMediaSourceFactory
) : CompositeMediaSource<Int>() {
    private var child: MediaSource? = null
    private var scope: CoroutineScope? = null
    private var failure: IOException? = null
    private var store: SabrByteStore? = null
    private var generation = 0
    private var quality=AudioQuality.HIGH

    override fun getMediaItem(): MediaItem = item
    override fun prepareSourceInternal(listener: TransferListener?) {
        super.prepareSourceInternal(listener)
        failure = null
        val token = ++generation
        quality=resolvedQuality(context)
        if(item.mediaMetadata.extras?.getString("vesper.scope")==playbackScope(context)) {
            val video=item.localConfiguration?.uri?.lastPathSegment
            val file=video?.let { healthyOfflineFile(context,"yt-song-$it") }
            if(file!=null) {
                val source=localFactory.createMediaSource(item.buildUpon().setUri(Uri.fromFile(file)).build())
                child=source
                prepareChildSource(0,source)
                debugPlayback("transport_prepared_offline")
                return
            }
        }
        val handler = Handler(checkNotNull(Looper.myLooper()))
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = worker
        worker.launch {
            val started=SystemClock.elapsedRealtime()
            val result = runCatching {
                if(item.mediaMetadata.extras?.getString("vesper.scope") != playbackScope(context))
                    throw RemoteAudioUnavailable("The music account changed. Select the song again.")
                val id = item.localConfiguration?.uri?.lastPathSegment
                    ?: throw RemoteAudioUnavailable("Invalid track ID.")
                runInterruptible { cache.resolve(id,quality) }
            }
            debugPlayback("transport_resolve_ms="+(SystemClock.elapsedRealtime()-started))
            handler.post {
                if (token != generation) return@post
                try {
                    val stream = result.getOrThrow()
                    if(item.mediaMetadata.extras?.getString("vesper.scope") != playbackScope(context))
                        throw RemoteAudioUnavailable("The music account changed. Select the song again.")
                    val source = buildChild(stream)
                    child = source
                    prepareChildSource(0, source)
                    debugPlayback("transport_prepared_" + stream.transport.name.lowercase())
                } catch (e: Exception) {
                    failure = e as? RemoteAudioUnavailable ?: RemoteAudioUnavailable("Could not prepare the audio stream.")
                    debugPlayback("transport_prepare_failed " + playbackExceptionTypes(e))
                }
            }
        }
    }

    private fun buildChild(stream: RemoteAudioStream): MediaSource {
        if (stream.transport == AudioTransport.HLS) {
            val revision = provider.sessionRevision
            val factory = HlsMediaSource.Factory(DataSource.Factory {
                ValidatedHttpSource(http.createDataSource(), stream.headers, true) {
                    provider.sessionRevision == revision
                }
            }).setLoadErrorHandlingPolicy(policy)
            drmProvider?.let { factory.setDrmSessionManagerProvider(it) }
            return factory.createMediaSource(item.buildUpon().setUri(stream.url).setMimeType(MimeTypes.APPLICATION_M3U8).build())
        }
        val dataFactory = when (stream.transport) {
            AudioTransport.SABR -> {
                val spool = SabrByteStore(context.cacheDir, provider.sabrChunks(stream), { provider.sessionRevision })
                store = spool
                DataSource.Factory { SabrDataSource(spool, stream.contentLength) }
            }
            AudioTransport.RANGED -> DataSource.Factory {
                val id = requireNotNull(item.localConfiguration?.uri?.lastPathSegment)
                RangeAudioSource(http, stream, { cache.resolve(id,quality) }, { cache.invalidate(id) })
            }
            else -> DataSource.Factory {
                val id = requireNotNull(item.localConfiguration?.uri?.lastPathSegment)
                // Refresh the signed URL on a fresh load after expiry or CDN rejection.
                object : DataSource {
                    private var delegate: ValidatedHttpSource? = null
                    private val listeners = mutableListOf<TransferListener>()
                    override fun addTransferListener(listener: TransferListener) { listeners.add(listener); delegate?.addTransferListener(listener) }
                    private var refreshedOnReject = false
                    override fun open(spec: DataSpec): Long {
                        var current = cache.resolve(id,quality)
                        if (!sameAudioFormat(stream, current)) throw RemoteAudioUnavailable("The audio transport changed. Retry playback.")
                        val source = ValidatedHttpSource(http.createDataSource(), current.headers, false)
                        delegate = source
                        listeners.forEach(source::addTransferListener)
                        return try {
                            source.open(spec.withUri(Uri.parse(current.url)))
                        } catch (e: MediaHttpFailure) {
                            if (refreshedOnReject || (e.status != 403 && e.status != 410)) throw e
                            refreshedOnReject = true
                            debugPlayback("media_inline_refresh_" + e.status)
                            source.close()
                            cache.invalidate(id)
                            current = cache.resolve(id,quality)
                            if (!sameAudioFormat(stream, current)) throw RemoteAudioUnavailable("The audio transport changed. Retry playback.")
                            val retry = ValidatedHttpSource(http.createDataSource(), current.headers, false)
                            delegate = retry
                            listeners.forEach(retry::addTransferListener)
                            retry.open(spec.withUri(Uri.parse(current.url)))
                        }
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int) = checkNotNull(delegate).read(buffer, offset, length)
                    override fun getUri() = item.localConfiguration?.uri
                    override fun getResponseHeaders() = delegate?.responseHeaders ?: emptyMap()
                    override fun close() { delegate?.close(); delegate = null }
                }
            }
        }
        val factory = ProgressiveMediaSource.Factory(dataFactory)
            .setContinueLoadingCheckIntervalBytes(65_536)
            .setLoadErrorHandlingPolicy(policy)
        drmProvider?.let { factory.setDrmSessionManagerProvider(it) }
        val progressiveItem = stream.mimeType?.takeIf { it.isNotBlank() }?.let { mime ->
            item.buildUpon().setMimeType(mime.substringBefore(';').trim()).build()
        } ?: item
        return factory.createMediaSource(progressiveItem)
    }

    override fun maybeThrowSourceInfoRefreshError() {
        failure?.let { throw it }
        super.maybeThrowSourceInfoRefreshError()
    }
    override fun onChildSourceInfoRefreshed(id: Int, source: MediaSource, timeline: Timeline) {
        // Keep transient media URLs out of the public player/session timeline.
        refreshSourceInfo(object : ForwardingTimeline(timeline) {
            override fun getWindow(index: Int, window: Timeline.Window, projectionUs: Long): Timeline.Window {
                super.getWindow(index, window, projectionUs)
                window.mediaItem = item
                return window
            }
        })
    }
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        checkNotNull(child).createPeriod(id, allocator, startPositionUs)
    override fun releasePeriod(period: MediaPeriod) { child?.releasePeriod(period) }
    override fun releaseSourceInternal() {
        ++generation
        scope?.cancel()
        scope = null
        super.releaseSourceInternal()
        child = null
        store?.close()
        store = null
        failure = null
    }
}

/** All remote URLs are checked before opening. Account credentials never travel to the CDN. */
@UnstableApi
private class ValidatedHttpSource(
    private val upstream: DataSource,
    private val headers: Map<String, String>,
    private val hls: Boolean,
    private val sessionValid: () -> Boolean = { true }
) : DataSource by upstream {
    override fun open(dataSpec: DataSpec): Long {
        if (!sessionValid()) throw RemoteAudioUnavailable("Account changed. Retry playback.")
        val url = dataSpec.uri.toString()
        if (!isAllowedMediaUrl(url) && !(hls && isAllowedHlsUrl(url))) {
            throw RemoteAudioUnavailable("Unexpected media server.")
        }
        return try {
            debugPlayback("media_open url=" + redactedStreamUrl(url))
            upstream.open(dataSpec.withRequestHeaders(safeMediaHeaders(dataSpec.httpRequestHeaders) + headers)).also {
                debugPlayback("media_open_success bytes=" + it)
            }
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            debugPlayback("media_http_" + e.responseCode)
            throw MediaHttpFailure(e.responseCode)
        } catch (e: IOException) {
            throw IOException("Media connection failed.")
        }
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = try {
        if (!sessionValid()) throw RemoteAudioUnavailable("Account changed. Retry playback.")
        upstream.read(buffer, offset, length)
    } catch (e: RemoteAudioUnavailable) {
        throw e
    } catch (e: IOException) {
        if (e is java.net.SocketTimeoutException || e is java.net.ConnectException) throw MediaTransientFailure()
        throw IOException("Media read failed.")
    }
}

internal class MediaHttpFailure(val status: Int) : IOException("Media server HTTP $status")

/** A finite series of normal HTTP byte ranges, respecting Media3's requested offset/length. */
@UnstableApi
private class RangeAudioSource(
    private val factory: DataSource.Factory,
    private val stream: RemoteAudioStream,
    private val refresh: () -> RemoteAudioStream,
    private val invalidate: () -> Unit = {}
) : BaseDataSource(true) {
    private var spec: DataSpec? = null
    private var upstream: DataSource? = null
    private var position = 0L
    private var remaining = 0L
    private var chunkRemaining = 0L
    private var refreshedOnReject = false
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val size = requireNotNull(stream.contentLength)
        if (dataSpec.position > size) throw IOException("Invalid byte offset.")
        position = dataSpec.position
        remaining = (size - position).let { if (dataSpec.length == C.LENGTH_UNSET.toLong()) it else min(it, dataSpec.length) }
        spec = dataSpec
        transferStarted(dataSpec)
        return remaining
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        if (chunkRemaining == 0L) openChunk(allowRefresh = true)
        val count = upstream!!.read(buffer, offset, min(length.toLong(), chunkRemaining).toInt())
        if (count == C.RESULT_END_OF_INPUT) throw IOException("Media range ended early.")
        position += count
        remaining -= count
        chunkRemaining -= count
        if (count > 0) bytesTransferred(count)
        return count
    }
    private fun openChunk(allowRefresh: Boolean) {
        upstream?.close()
        val current = refresh()
        if (!sameAudioFormat(stream, current)) throw RemoteAudioUnavailable("The audio transport changed. Retry playback.")
        val source = ValidatedHttpSource(factory.createDataSource(), current.headers, false)
        upstream = source
        val chunk = min(remaining, current.rangeChunkSize.coerceIn(1L, 1_048_576L))
        val range = requireNotNull(spec).buildUpon().setUri(current.url)
            .setPosition(position).setLength(chunk).build()
        try {
            source.open(range)
            chunkRemaining = chunk
        } catch (e: MediaHttpFailure) {
            if (!allowRefresh || refreshedOnReject || (e.status != 403 && e.status != 410)) throw e
            refreshedOnReject = true
            debugPlayback("range_inline_refresh_" + e.status)
            source.close()
            invalidate()
            openChunk(allowRefresh = false)
        }
    }
    override fun getUri(): Uri? = spec?.uri
    override fun close() {
        try { upstream?.close() } finally {
            upstream = null
            chunkRemaining = 0
            if (spec != null) { spec = null; transferEnded() }
        }
    }
}

/**
 * InnerTubeX's SABR parser supplies media chunks, not an ordinary URL.
 * Store a bounded, private, temporary contiguous byte prefix so progressive
 * extractors can reopen at an offset. This is not a permanent download cache.
 */
@androidx.media3.common.util.UnstableApi
internal class SabrByteStore(
    directory: File,
    private val chunks: Flow<SabrChunk>,
    private val sessionRevision: () -> Long,
    private val clock: () -> Long = SystemClock::elapsedRealtime
) : AutoCloseable {
    private val file = File.createTempFile("vesper-sabr-", ".part", directory)
    private val io = RandomAccessFile(file, "rw")
    private val monitor = Object()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var available = 0L
    private var requested = 0L
    private var complete = false
    private var closed = false
    private var failure: IOException? = null
    private var started = false
    private val limit = 64L * 1024 * 1024
    private val revision = sessionRevision()

    private fun start() {
        if (started) return
        started = true
        scope.launch {
            try {
                chunks.collect { chunk ->
                    synchronized(monitor) {
                        while (!closed && available > requested + 2L * 1024 * 1024) monitor.wait(200L)
                        if (closed || revision != sessionRevision()) throw IOException("Playback session changed.")
                        val end = chunk.endRangeExclusive
                        if (end > limit || chunk.startRange > available) throw IOException("Unsupported SABR byte range.")
                        if (end > available) {
                            val skip = (available - chunk.startRange).toInt()
                            io.seek(available)
                            io.write(chunk.data, skip, chunk.data.size - skip)
                            available = end
                            monitor.notifyAll()
                        }
                    }
                }
                synchronized(monitor) { complete = true; monitor.notifyAll() }
            } catch (e: Exception) {
                synchronized(monitor) {
                    if (!closed) failure = if (e is java.net.SocketTimeoutException || e is java.net.ConnectException)
                        MediaTransientFailure() else IOException("SABR stream ended unexpectedly.")
                    monitor.notifyAll()
                }
                if (BuildConfig.DEBUG && !closed) runCatching { debugPlayback("sabr_read_failed") }
            }
        }
    }
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = synchronized(monitor) {
        if (length == 0) return@synchronized 0
        if (position < 0 || position >= limit) throw IOException("Invalid SABR offset.")
        requested = maxOf(requested, position + length)
        start()
        monitor.notifyAll()
        val deadline = clock() + 30_000L
        while (available <= position && !complete && failure == null && !closed) {
            if (clock() >= deadline) throw MediaTransientFailure()
            try { monitor.wait(250L) } catch (e: InterruptedException) { throw IOException("SABR read cancelled.") }
        }
        if (closed || revision != sessionRevision()) throw IOException("Playback session changed.")
        failure?.let { throw it }
        if (available <= position) return@synchronized C.RESULT_END_OF_INPUT
        val count = min(length.toLong(), available - position).toInt()
        io.seek(position)
        io.readFully(buffer, offset, count)
        count
    }
    override fun close() {
        synchronized(monitor) {
            if (closed) return
            closed = true
            monitor.notifyAll()
            io.close()
            file.delete()
        }
        scope.cancel()
    }
}

@UnstableApi
private class SabrDataSource(private val store: SabrByteStore, private val contentLength: Long?) : BaseDataSource(true) {
    private var spec: DataSpec? = null
    private var position = 0L
    private var remaining = C.LENGTH_UNSET.toLong()
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        spec = dataSpec
        position = dataSpec.position
        remaining = if (dataSpec.length >= 0) dataSpec.length else contentLength?.let { (it - position).coerceAtLeast(0L) } ?: C.LENGTH_UNSET.toLong()
        transferStarted(dataSpec)
        return remaining
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count = store.read(position, buffer, offset, if (remaining < 0) length else min(remaining, length.toLong()).toInt())
        if (count > 0) {
            position += count
            if (remaining >= 0) remaining -= count
            bytesTransferred(count)
        }
        return count
    }
    override fun getUri(): Uri? = spec?.uri
    override fun close() {
        if (spec != null) { spec = null; transferEnded() }
    }
}


internal fun sameAudioFormat(original: RemoteAudioStream, current: RemoteAudioStream): Boolean =
    original.transport == current.transport && original.itag == current.itag &&
        (original.contentLength == null || current.contentLength == original.contentLength)
