package `in`.nishantapps.vesper.data.downloads

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files

/** Media3's reader owns an open descriptor, not the native worker's temporary pathname.
 * On Android the descriptor stays readable after rename/unlink. Never report a temporary EOF.
 */
internal class GrowingFlac(private var position:Long):Closeable {
    private var reader:RandomAccessFile?=null
    private var complete=false
    private var closed=false
    private var failure:IOException?=null

    @Synchronized fun probe(dir:File) {
        if(closed || reader!=null)return
        dir.walkTopDown().maxDepth(6).onEnter{!Files.isSymbolicLink(it.toPath())}.forEach { f ->
            if(!Files.isSymbolicLink(f.toPath()) && f.isFile && f.length()>=65536L) {
                val candidate=try { RandomAccessFile(f,"r") } catch(_:IOException){return@forEach}
                try {
                    if(candidate.readInt()==0x664c6143 && candidate.readInt() and 0x7fffffff == 34) {
                        reader=candidate
                        return
                    }
                } catch(_:IOException) { /* file still being assembled */ }
                finally {if(reader!==candidate)candidate.close()}
            }
        }
    }

    @Synchronized fun finish(file:File) {
        if(closed)return
        // Keep the original inode if tag writing replaced it with a new one. Switching
        // offsets mid-playback would splice two different FLAC metadata layouts.
        if(position==0L || reader==null) {
            reader?.close()
            reader=RandomAccessFile(file,"r")
        }
        complete=true
    }

    @Synchronized fun fail(error:Throwable) {failure=IOException("Tidal FLAC unavailable",error)}

    /** 0 means wait, -1 is final EOF. Keep the lock only for one disk read. */
    @Synchronized fun poll(bytes:ByteArray,offset:Int,length:Int):Int {
        if(closed)throw IOException("Playback stopped")
        failure?.let{throw it}
        val input=reader ?: return 0
        val available=input.length()-position
        if(available<=0)return if(complete) -1 else 0
        input.seek(position)
        val count=input.read(bytes,offset,minOf(length.toLong(),available).toInt())
        if(count>0)position+=count
        return if(count<0 && !complete)0 else count
    }

    @Synchronized override fun close() {closed=true;reader?.close();reader=null}
}
