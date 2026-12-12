package `in`.nishantapps.vesper.data.downloads

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class GrowingFlacTest {
    @Test fun temporaryEndDoesNotEndPlayback() {
        val dir=Files.createTempDirectory("flac-test").toFile()
        try {
            val file=dir.resolve("audio.part")
            file.writeBytes(byteArrayOf(102,76,97,67,0,0,0,34)+ByteArray(65528))
            GrowingFlac(0).use { source ->
                val bytes=ByteArray(65536)
                source.probe(dir)
                assertEquals(65536,source.poll(bytes,0,bytes.size))
                assertEquals(0,source.poll(bytes,0,1))
                file.appendBytes(byteArrayOf(42))
                source.finish(file)
                file.delete()
                assertEquals(1,source.poll(bytes,0,1))
                assertEquals(42,bytes[0].toInt())
                assertEquals(-1,source.poll(bytes,0,1))
            }
        } finally {dir.deleteRecursively()}
    }
    @Test fun waitsForLateFile() {
        val file=Files.createTempFile("late",".flac").toFile()
        try {
            val bytes=ByteArray(4)
            GrowingFlac(0).use { source ->
                assertEquals(0,source.poll(bytes,0,4))
                file.writeText("fLaC")
                source.finish(file)
                assertEquals(4,source.poll(bytes,0,4))
                assertEquals("fLaC",String(bytes))
            }
        } finally {file.delete()}
    }
}
