package app.radiorise.data.remote

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Discovery зеркал: только hostname-URL (IP-литералы в HTTPS ломают TLS —
 * у сертификатов зеркал нет IP SAN), last-working первым, bootstrap в хвосте.
 */
class ServerDiscoveryTest {

    private fun inet(host: String): InetAddress =
        InetAddress.getByAddress(host, byteArrayOf(1, 2, 3, 4))

    @Test
    fun `candidates use hostnames, never IP literals`() {
        // reverse-DNS возвращает имена зеркал
        val discovery = ServerDiscovery(lookup = { listOf(inet("de1.api.radio-browser.info")) })
        val urls = discovery.candidates()
        assertTrue(urls.isNotEmpty())
        urls.forEach { url ->
            val host = url.removePrefix("https://").removeSuffix("/")
            assertTrue("IP-литерал в URL: $url", !host.contains(':') && !host.matches(Regex("""\d+\.\d+\.\d+\.\d+""")))
            assertTrue(url.startsWith("https://"))
        }
    }

    @Test
    fun `reverse lookup failure falls back to bootstrap, no raw IPs`() {
        // hostName == литерал (reverse-DNS не сработал) — кандидат должен отфильтроваться
        val discovery = ServerDiscovery(lookup = { listOf(inet("93.184.216.34")) })
        val urls = discovery.candidates()
        assertEquals(ServerDiscovery.BOOTSTRAP_BASE_URLS, urls)
    }

    @Test
    fun `dns failure falls back to bootstrap`() {
        val discovery = ServerDiscovery(lookup = { throw java.net.UnknownHostException(DISCOVERY_FAIL) })
        assertEquals(ServerDiscovery.BOOTSTRAP_BASE_URLS, discovery.candidates())
    }

    @Test
    fun `last working server goes first`() {
        val discovery = ServerDiscovery(lookup = { emptyList() })
        discovery.markWorking("https://fi1.api.radio-browser.info")
        assertEquals("https://fi1.api.radio-browser.info", discovery.candidates().first())
    }

    @Test
    fun `candidates are distinct and bootstrap always present`() {
        val discovery = ServerDiscovery(lookup = { listOf(inet("fi1.api.radio-browser.info")) })
        val urls = discovery.candidates()
        assertEquals(urls.size, urls.distinct().size)
        ServerDiscovery.BOOTSTRAP_BASE_URLS.forEach { assertTrue(it in urls) }
    }

    private companion object {
        const val DISCOVERY_FAIL = "all.api.radio-browser.info"
    }
}
