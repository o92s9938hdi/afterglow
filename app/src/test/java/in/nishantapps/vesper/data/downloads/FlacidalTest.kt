package `in`.nishantapps.vesper.data.downloads

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class FlacidalTest {
    @Test fun searchLinks() {
        val hits=tidalHits(org.json.JSONObject("""{"result":[{"id":123,"title":"Song"},
            {"id":123,"title":"Duplicate"},{"ID":"456","Title":"Other","Artist":"Band"},
            {"title":"Missing ID"},{"id":-1,"title":"Bad"}]}"""))
        assertEquals(listOf(123L,456L),hits.map{tidalTrackId(it.url)})
        assertEquals("Band",hits.last().artist)
        assertEquals("https://tidal.com/browse/track/123",hits.first().url)
    }
    @Test fun shareLinks() {
        assertEquals(123L,tidalTrackId("https://tidal.com/browse/track/123?u=share"))
        assertEquals(123L,tidalTrackId("https://listen.tidal.com/album/4/track/123/"))
        assertEquals(123L,tidalTrackId("https://tidal.com/track/123"))
    }
    @Test fun rejectsOtherHostsAndNonTracks() {
        listOf("http://tidal.com/track/1","https://tidal.com.evil.test/track/1",
            "https://user@tidal.com/track/1","https://tidal.com/album/123",
            "https://tidal.com/track/0","https://tidal.com/track/1/2").forEach { assertNull(tidalTrackId(it)) }
    }
    @Test fun queueRoundTrip() {
        val task=DownloadTask(UUID.randomUUID().toString(),"Track","","https://tidal.com/browse/track/123",
            null,null,DownloadQuality.HIGH,null,trigger=DownloadTrigger.LINK,flacQuality="LOSSLESS")
        assertEquals(task,DownloadTaskCodec.decode(DownloadTaskCodec.encode(listOf(task))).single())
    }
}
