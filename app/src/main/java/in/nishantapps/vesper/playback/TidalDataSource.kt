package `in`.nishantapps.vesper.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import `in`.nishantapps.vesper.data.downloads.Flacidal
import `in`.nishantapps.vesper.data.downloads.GrowingFlac
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InterruptedIOException

@UnstableApi
internal class TidalDataSource(private val context:Context):BaseDataSource(true) {
    private var source:Uri?=null
    private var buffer:GrowingFlac?=null
    private var transfer:Job?=null
    private var remaining=C.LENGTH_UNSET.toLong()

    override fun getUri():Uri?=source

    override fun open(dataSpec:DataSpec):Long {
        transferInitializing(dataSpec)
        val id=dataSpec.uri.host?.toLongOrNull()?.takeIf{it>0} ?: throw IOException("Invalid Tidal ID")
        source=dataSpec.uri
        remaining=dataSpec.length
        val stream=GrowingFlac(dataSpec.position)
        buffer=stream
        transfer=CoroutineScope(Dispatchers.IO).launch {
            try { Flacidal.listen(context,id,stream) }
            catch(e:Exception){stream.fail(e)}
            catch(e:LinkageError){stream.fail(e)}
        }
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(target:ByteArray,offset:Int,length:Int):Int {
        if(length==0)return 0
        if(remaining==0L)return C.RESULT_END_OF_INPUT
        val stream=buffer ?: throw IOException("No active FLAC source")
        val size=if(remaining<0)length else minOf(remaining,length.toLong()).toInt()
        while(true) {
            val n=stream.poll(target,offset,size)
            if(n<0)return C.RESULT_END_OF_INPUT
            if(n>0) {
                if(remaining>0)remaining-=n
                bytesTransferred(n)
                return n
            }
            try {Thread.sleep(60)} catch(_:InterruptedException){throw InterruptedIOException()}
        }
    }

    override fun close() {
        transfer?.cancel();transfer=null
        try {buffer?.close()} finally {
            buffer=null
            if(source!=null){source=null;transferEnded()}
        }
    }
}
