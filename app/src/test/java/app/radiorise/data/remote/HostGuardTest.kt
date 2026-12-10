package app.radiorise.data.remote

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Регрессия P1: «reserved 240/4» сравнивался со знаковым байтом
 * (a[0] >= 240.toByte() == >= -16), из-за чего блокировался почти весь интернет
 * (все IPv4 с первым октетом 0..239) — поиск станций всегда падал в «Нет сети».
 */
class HostGuardTest {

    private fun addr(literal: String): InetAddress = InetAddress.getByName(literal)

    @Test
    fun `public IPv4 first octets 1-239 are allowed`() {
        // 91.98.4.78 — реальный IPv4 зеркала de1.api.radio-browser.info
        assertFalse(HostGuard.isBlockedAddress(addr("91.98.4.78")))
        assertFalse(HostGuard.isBlockedAddress(addr("8.8.8.8")))
        assertFalse(HostGuard.isBlockedAddress(addr("1.1.1.1")))
    }

    @Test
    fun `reserved 240-255 are blocked`() {
        assertTrue(HostGuard.isBlockedAddress(addr("240.0.0.1")))
        assertTrue(HostGuard.isBlockedAddress(addr("255.255.255.255")))
    }

    @Test
    fun `private and special IPv4 ranges are blocked`() {
        assertTrue(HostGuard.isBlockedAddress(addr("10.1.2.3")))
        assertTrue(HostGuard.isBlockedAddress(addr("172.16.0.1")))
        assertTrue(HostGuard.isBlockedAddress(addr("172.31.255.255")))
        assertFalse(HostGuard.isBlockedAddress(addr("172.32.0.1")))
        assertTrue(HostGuard.isBlockedAddress(addr("192.168.1.1")))
        assertTrue(HostGuard.isBlockedAddress(addr("127.0.0.1")))
        assertTrue(HostGuard.isBlockedAddress(addr("169.254.1.1")))
        assertTrue(HostGuard.isBlockedAddress(addr("0.0.0.0")))
        assertTrue(HostGuard.isBlockedAddress(addr("100.64.0.1")))
        assertFalse(HostGuard.isBlockedAddress(addr("100.128.0.1")))
        assertTrue(HostGuard.isBlockedAddress(addr("224.0.0.1")))
        // Весь multicast 224/4, не только 224.*
        assertTrue(HostGuard.isBlockedAddress(addr("239.255.255.250")))
    }

    @Test
    fun `IPv4-mapped IPv6 follows nested IPv4 rules`() {
        assertFalse(HostGuard.isBlockedAddress(addr("::ffff:91.98.4.78")))
        assertTrue(HostGuard.isBlockedAddress(addr("::ffff:127.0.0.1")))
        assertTrue(HostGuard.isBlockedAddress(addr("::1")))
    }

    @Test
    fun `NAT64 64-ff9b follows nested IPv4 rules`() {
        // 64:ff9b::5b62:44e -> вложенный 91.98.4.78 (5B=91, 62=98, 04=4, 4E=78)
        assertFalse(HostGuard.isBlockedAddress(addr("64:ff9b::5b62:44e")))
        assertTrue(HostGuard.isBlockedAddress(addr("64:ff9b::7f00:1"))) // 127.0.0.1
    }

    @Test
    fun `IPv6 special ranges are blocked`() {
        assertTrue(HostGuard.isBlockedAddress(addr("fc00::1")))
        assertTrue(HostGuard.isBlockedAddress(addr("fe80::1")))
        assertTrue(HostGuard.isBlockedAddress(addr("ff02::1")))
    }

    @Test
    fun `url policy stays https and host-based`() {
        assertTrue(HostGuard.checkHttpsUrl("http://de1.api.radio-browser.info") is HostGuard.Check.Blocked)
        assertTrue(HostGuard.checkHttpsUrl("https://localhost/x") is HostGuard.Check.Blocked)
        assertTrue(HostGuard.checkHttpsUrl("https://192.168.1.1:8000/x") is HostGuard.Check.Blocked)
        assertTrue(HostGuard.checkHttpsUrl("https://de1.api.radio-browser.info/json") is HostGuard.Check.Allowed)
    }
}
