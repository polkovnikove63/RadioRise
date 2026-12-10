package app.radiorise.data.remote

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class StreamingRouteMemoryTest {

    @Before
    fun setUp() {
        StreamingRouteMemory.clear()
    }

    @Test
    fun `banned IP is skipped so other A record is used`() {
        val bad = InetAddress.getByName("89.219.33.66")
        val good = InetAddress.getByName("91.98.4.78")
        StreamingRouteMemory.ban(bad.hostAddress)
        val ordered = StreamingRouteMemory.order("stream.gakku.kz", listOf(bad, good))
        assertEquals(listOf(good), ordered)
    }

    @Test
    fun `last-good IP is preferred`() {
        val a = InetAddress.getByName("89.219.33.66")
        val b = InetAddress.getByName("91.98.4.78")
        StreamingRouteMemory.markGood("stream.gakku.kz", b.hostAddress)
        val ordered = StreamingRouteMemory.order("stream.gakku.kz", listOf(a, b))
        assertEquals(b.hostAddress, ordered.first().hostAddress)
    }

    @Test
    fun `if all banned falls back to original list`() {
        val a = InetAddress.getByName("89.219.33.66")
        StreamingRouteMemory.ban(a.hostAddress)
        val ordered = StreamingRouteMemory.order("stream.gakku.kz", listOf(a))
        assertEquals(listOf(a), ordered)
    }
}
