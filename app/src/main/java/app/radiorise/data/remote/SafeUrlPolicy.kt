package app.radiorise.data.remote

import okhttp3.Dns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException

/**
 * Guard публичных URL (раздел 10): HTTPS-only, без userinfo, блокировка
 * loopback/link-local/private/multicast/unspecified/IPv4-mapped-IPv6/локальных имён.
 *
 * Проверяется НЕ строка hostname, а фактически разрешаемые IP (SafeDns),
 * на каждом соединении, включая каждый redirect и сегмент HLS (всё идёт через один OkHttp).
 */
object HostGuard {

    private val BLOCKED_HOSTNAMES = setOf(
        "localhost", "localhost.localdomain", "ip6-localhost", "ip6-loopback",
    )
    private val BLOCKED_SUFFIXES = listOf(".local", ".lan", ".home", ".internal", ".intranet", ".corp")

    /** Максимальная длина URL (анти-DoS, раздел 10). */
    const val MAX_URL_LENGTH = 2048

    sealed interface Check {
        data object Allowed : Check
        data class Blocked(val reason: String) : Check
    }

    fun checkHttpsUrl(rawUrl: String): Check {
        if (rawUrl.length > MAX_URL_LENGTH) return Check.Blocked("URL_TOO_LONG")
        val uri = try {
            URI(rawUrl.trim())
        } catch (e: Exception) {
            return Check.Blocked("MALFORMED")
        }
        if (uri.scheme?.lowercase() != "https") return Check.Blocked("NOT_HTTPS")
        // Раздел 10: не принимать URL с userinfo; MVP без авторизованных потоков.
        if (uri.rawUserInfo != null) return Check.Blocked("USERINFO")
        val host = uri.host?.lowercase() ?: return Check.Blocked("NO_HOST")
        if (isBlockedHostname(host)) return Check.Blocked("LOCAL_HOST")
        return Check.Allowed
    }

    /** IPv4-литерал: 4 десятичных октета через точку. */
    private val V4_LITERAL = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    fun isBlockedHostname(host: String): Boolean {
        val h = host.lowercase().trimEnd('.').removeSurrounding("[", "]")
        if (h.isEmpty()) return true
        if (h in BLOCKED_HOSTNAMES) return true
        if (BLOCKED_SUFFIXES.any { h.endsWith(it) }) return true
        // Проверяем по значению ТОЛЬКО синтаксические IP-литералы: getByName на обычном
        // hostname выполнял бы блокирующий DNS на каждый URL каждого ответа каталога.
        // DNS-защита для имён — в SafeDns (резолв + фильтр фактических адресов).
        return when {
            V4_LITERAL.matches(h) -> parseLiteral(h)?.let(::isBlockedAddress) ?: true
            h.contains(':') -> parseLiteral(h)?.let(::isBlockedAddress) ?: true
            else -> false
        }
    }

    /** Парсинг литерала без DNS-запроса (числовой разбор). */
    private fun parseLiteral(literal: String): InetAddress? = try {
        InetAddress.getByName(literal)
    } catch (e: Exception) {
        null
    }

    fun isBlockedAddress(addr: InetAddress): Boolean {
        if (addr is Inet4Address) {
            val a = addr.address
            if (a[0] == 0.toByte()) return true // 0.0.0.0/8 unspecified
            if (a[0] == 127.toByte()) return true // loopback
            if (a[0] == 10.toByte()) return true // 10/8
            if (a[0] == 172.toByte() && (a[1].toInt() and 0xF0) == 16) return true // 172.16/12
            if (a[0] == 192.toByte() && a[1] == 168.toByte()) return true // 192.168/16
            if (a[0] == 169.toByte() && a[1] == 254.toByte()) return true // link-local
            // multicast 224.0.0.0/4 (октеты 224..239), не только 224.*
            if ((a[0].toInt() and 0xF0) == 0xE0) return true
            // Сравнение БЕЗЗНАКОВОЕ: байт знаковый, и «a[0] >= 240.toByte()» (== -16)
            // блокировал бы почти весь интернет (октеты 0..239).
            if ((a[0].toInt() and 0xFF) >= 240) return true // reserved 240/4 + 255.255.255.255
            if (a[0] == 100.toByte() && (a[1].toInt() and 0xC0) == 64) return true // CGNAT 100.64/10
        }
        if (addr is Inet6Address) {
            val a = addr.address
            if (a.indices.all { a[it] == 0.toByte() }) return true // "::" unspecified
            // Любая форма со встроенным IPv4 в младших 32 битах: ::a.b.c.d (compatible),
            // ::ffff:a.b.c.d (mapped). Проверяем вложенный адрес рекурсивно —
            // ::1 (== 0.0.0.1), ::127.0.0.2 и т.п. отсекаются v4-правилами.
            if (a.sliceArray(0..11).all { it == 0.toByte() }) {
                return isBlockedAddress(InetAddress.getByAddress(a.sliceArray(12..15)))
            }
            if ((a[0].toInt() and 0xFE) == 0xFC) return true // fc00::/7 ULA
            if ((a[0].toInt() and 0xFF) == 0xFE && (a[1].toInt() and 0xC0) == 0x80) return true // fe80::/10 link-local
            if ((a[0].toInt() and 0xFF) == 0xFF) return true // ff00::/8 multicast
            // 64:ff9b::/96 NAT64: не блокируем префикс целиком — на IPv6-only сетях это
            // легитимный путь к IPv4-интернету. Решает вложенный IPv4 по общим v4-правилам.
            // Байты префикса: 00 64 ff 9b (hextet 0x0064:0xff9b → старший байт 0x00).
            if (a[0] == 0x00.toByte() && a[1] == 0x64.toByte() &&
                a[2] == 0xff.toByte() && a[3] == 0x9b.toByte() &&
                a.sliceArray(4..11).all { it == 0.toByte() }
            ) {
                return isBlockedAddress(InetAddress.getByAddress(a.sliceArray(12..15)))
            }
        }
        return false
    }
}

/**
 * DNS OkHttp-клиента: резолвит и отвергает соединения с заблокированными IP.
 * Каждый redirect/сегмент HLS проходит через тот же резолвер.
 * IPv4 идёт первым (HappyEyeballs-подобный порядок): DNS может отдать AAAA раньше A,
 * а IPv6-маршрут бывает недоступен (эмулятор slirp, NAT64-сети) — OkHttp перебирает
 * адреса последовательно и без сортировки ждёт таймаут на мёртвом IPv6.
 */
class SafeDns(private val delegate: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (HostGuard.isBlockedHostname(hostname)) {
            throw UnknownHostException("Blocked hostname: policy")
        }
        val resolved = delegate.lookup(hostname)
        val allowed = resolved.filter { !HostGuard.isBlockedAddress(it) }
        if (allowed.isEmpty()) {
            throw UnknownHostException("All resolved addresses blocked by policy")
        }
        return allowed.sortedBy { it.address.size == 16 } // Inet6Address (16 байт) — в конец
    }
}

/**
 * Память маршрутов для аудио-стримов: у одного hostname несколько A-записей,
 * и OkHttp после SSLHandshakeException на первом IP часто НЕ пробует следующий
 * (TCP уже «успел»). На Samsung stream.gakku.kz: 89.x — битый TLS, 91.x — ок.
 * Бан неудачного IP + предпочтение last-good → будильник и вкладка «Радио» сходятся.
 */
object StreamingRouteMemory {
    private val banUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastGoodIp = java.util.concurrent.ConcurrentHashMap<String, String>()
    const val BAN_TTL_MS = 10 * 60_000L

    fun ban(ip: String?) {
        if (ip.isNullOrBlank()) return
        banUntilMs[ip] = System.currentTimeMillis() + BAN_TTL_MS
        android.util.Log.w("NetPath", "ban stream IP $ip for ${BAN_TTL_MS / 1000}s")
    }

    fun markGood(hostname: String?, ip: String?) {
        if (hostname.isNullOrBlank() || ip.isNullOrBlank()) return
        lastGoodIp[hostname] = ip
    }

    fun order(hostname: String, addrs: List<InetAddress>): List<InetAddress> {
        val now = System.currentTimeMillis()
        banUntilMs.entries.removeIf { it.value < now }
        val filtered = addrs.filter { addr ->
            val ip = addr.hostAddress ?: return@filter true
            val until = banUntilMs[ip] ?: return@filter true
            until < now
        }.ifEmpty { addrs }
        val good = lastGoodIp[hostname]
        return filtered.sortedWith(
            compareBy<InetAddress> { if (it.hostAddress == good) 0 else 1 }
                .thenBy { if (it.address.size == 16) 1 else 0 },
        )
    }

    /** Для тестов. */
    fun clear() {
        banUntilMs.clear()
        lastGoodIp.clear()
    }
}

/** Dns аудио-клиента: SafeDns + StreamingRouteMemory. */
class StreamingDns(private val inner: Dns = SafeDns()) : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        StreamingRouteMemory.order(hostname, inner.lookup(hostname))
}
