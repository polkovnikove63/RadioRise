package app.radiorise.data.remote

import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * API каталога Radio Browser (раздел 06). Параметры URL-encode выполняет Retrofit.
 * click регистрируется ТОЛЬКО при явном пользовательском запуске (json/url/{uuid}).
 */
interface RadioBrowserApi {
    @GET("json/stations/search")
    suspend fun search(
        @Query("name") name: String? = null,
        @Query("countrycode") countryCode: String? = null,
        @Query("tag") tag: String? = null,
        @Query("hidebroken") hideBroken: Boolean = true,
        @Query("order") order: String = "clickcount",
        @Query("reverse") reverse: String = "true",
        @Query("limit") limit: Int = 30,
        @Query("offset") offset: Int = 0,
    ): List<StationDto>

    @GET("json/stations/byuuid/{uuid}")
    suspend fun byUuid(@Path("uuid") uuid: String): StationDto

    @GET("json/countries")
    suspend fun countries(): List<CountryDto>

    @GET("json/tags")
    suspend fun tags(): List<TagDto>

    @GET("json/url/{uuid}")
    suspend fun registerClick(@Path("uuid") uuid: String): StationDto
}

/**
 * Discovery зеркал по документации Radio Browser: DNS-lookup all.api.radio-browser.info,
 * перемешивание, кэш последнего рабочего сервера, проверенный bootstrap при отказе DNS.
 * TLS не отключается, IP в HTTPS не подставляется.
 */
class ServerDiscovery(
    private val lookup: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
) {
    @Volatile
    var lastWorkingBaseUrl: String? = null
        private set

    /**
     * Упорядоченные кандидаты: last-working → DNS discovery → bootstrap.
     * Только hostname-URL: сертификаты зеркал не содержат IP SAN, поэтому IP-литералы
     * в HTTPS дают SslHandshakeException (по докам radio-browser — reverse-DNS).
     */
    fun candidates(): List<String> {
        val result = mutableListOf<String>()
        lastWorkingBaseUrl?.let { result += it }
        val dnsHosts = try {
            lookup(DISCOVERY_HOST)
                .mapNotNull { it.hostName?.takeIf { name -> !name.isIpLiteral() } }
                .shuffled()
        } catch (e: Exception) {
            emptyList()
        }
        result += dnsHosts.map { "https://$it" }
        result += BOOTSTRAP_BASE_URLS
        return result.distinct()
    }

    private fun String.isIpLiteral(): Boolean = contains(':') || IPV4_REGEX.matches(this)

    fun markWorking(baseUrl: String) {
        lastWorkingBaseUrl = baseUrl
    }

    companion object {
        const val DISCOVERY_HOST = "all.api.radio-browser.info"
        private val IPV4_REGEX = Regex("""\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}""")

        // 2026-12: fi1 исчез из DNS (A/AAAA пустые); nl1/at1, предлагавшиеся как
        // замена, тоже не существуют — в пуле live только de1 (тот же IP, что и у
        // all.api). Bootstrap сознательно из одного хоста: главный источник
        // кандидатов — DNS-discovery через all.api.
        val BOOTSTRAP_BASE_URLS = listOf(
            "https://de1.api.radio-browser.info",
        )
    }
}

/** Честный User-Agent (раздел 06): RadioRise/<version>; без контакта, пока его нет. */
class UserAgentInterceptor(private val version: String) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder()
            .header("User-Agent", "RadioRise/$version")
            .build()
        return chain.proceed(request)
    }
}

/**
 * Network-interceptor видит каждый hop при followRedirects=true.
 * Счётчик на Call: hop 0 = исходный запрос; hop > maxRedirects → отказ (раздел 10).
 */
internal class HttpsAndRedirectLimitInterceptor(
    private val maxRedirects: Int,
) : Interceptor {
    // WeakHashMap: Call держит счётчик только пока жив сам Call (без утечки после завершения).
    private val hopCounts = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<okhttp3.Call, java.util.concurrent.atomic.AtomicInteger>(),
    )

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.isHttps) {
            throw java.io.IOException("Blocked non-HTTPS hop: policy")
        }
        val call = chain.call()
        val hops = hopCounts.getOrPut(call) { java.util.concurrent.atomic.AtomicInteger(0) }
        val hop = hops.getAndIncrement()
        if (hop > maxRedirects) {
            hopCounts.remove(call)
            throw java.io.IOException("Too many redirects: policy (>$maxRedirects)")
        }
        return chain.proceed(request)
    }
}

/**
 * OkHttp-фабрика: общая база (SafeDns, UA, HTTPS-only на каждый хоп), поверх —
 * два профиля: каталог со строгими таймаутами и стриминг БЕЗ callTimeout
 * (иначе живой эфир рвётся через 30 с воспроизведения).
 */
object NetworkFactory {

    const val MAX_REDIRECTS = 5

    /**
     * Диагностика сетевого пути каталога (расследование read-timeout 2026-12):
     * какой фактический адрес/семейство выбрал OkHttp — IPv4 или IPv6/NAT64.
     * Дешёвые D-логи; нужны на устройствах, где TLS проходит, а байты ответа нет.
     */
    private val pathDebug: okhttp3.EventListener = object : okhttp3.EventListener() {
        override fun connectStart(
            call: okhttp3.Call,
            inetSocketAddress: java.net.InetSocketAddress,
            proxy: java.net.Proxy,
        ) {
            android.util.Log.d(
                "NetPath",
                "connectStart ${inetSocketAddress.address.hostAddress} " +
                    "(${inetSocketAddress.address.javaClass.simpleName})",
            )
        }

        override fun connectFailed(
            call: okhttp3.Call,
            inetSocketAddress: java.net.InetSocketAddress,
            proxy: java.net.Proxy,
            protocol: okhttp3.Protocol?,
            cause: java.io.IOException,
        ) {
            android.util.Log.d("NetPath", "connectFailed ${inetSocketAddress.address.hostAddress}: $cause")
        }

        override fun callFailed(call: okhttp3.Call, cause: java.io.IOException) {
            android.util.Log.d("NetPath", "callFailed ${call.request().url.host}: $cause")
        }
    }

    /**
     * Для стримов: бан IP с битым TLS и запоминание last-good.
     * OkHttp после SSLHandshakeException на первом A-записи не обязан пробовать остальные.
     */
    private val streamingPathDebug: okhttp3.EventListener = object : okhttp3.EventListener() {
        override fun connectStart(
            call: okhttp3.Call,
            inetSocketAddress: java.net.InetSocketAddress,
            proxy: java.net.Proxy,
        ) {
            android.util.Log.d(
                "NetPath",
                "stream connectStart host=${call.request().url.host} ip=${inetSocketAddress.address.hostAddress}",
            )
        }

        override fun connectEnd(
            call: okhttp3.Call,
            inetSocketAddress: java.net.InetSocketAddress,
            proxy: java.net.Proxy,
            protocol: okhttp3.Protocol?,
        ) {
            StreamingRouteMemory.markGood(
                call.request().url.host,
                inetSocketAddress.address.hostAddress,
            )
        }

        override fun connectFailed(
            call: okhttp3.Call,
            inetSocketAddress: java.net.InetSocketAddress,
            proxy: java.net.Proxy,
            protocol: okhttp3.Protocol?,
            cause: java.io.IOException,
        ) {
            android.util.Log.d("NetPath", "stream connectFailed ${inetSocketAddress.address.hostAddress}: $cause")
            if (isTlsTrustFailure(cause)) {
                StreamingRouteMemory.ban(inetSocketAddress.address.hostAddress)
            }
        }

        override fun callFailed(call: okhttp3.Call, cause: java.io.IOException) {
            android.util.Log.d("NetPath", "stream callFailed ${call.request().url.host}: $cause")
            if (isTlsTrustFailure(cause)) {
                // IP мог не дойти до connectFailed на всех путях — подстрахуемся.
                // Конкретный IP банит connectFailed; здесь только лог.
            }
        }

        private fun isTlsTrustFailure(cause: Throwable): Boolean {
            var t: Throwable? = cause
            while (t != null) {
                if (t is javax.net.ssl.SSLHandshakeException) return true
                if (t is java.security.cert.CertPathValidatorException) return true
                if (t is java.security.cert.CertificateException) return true
                t = t.cause
            }
            return false
        }
    }

    private fun base(version: String): OkHttpClient.Builder = OkHttpClient.Builder()
        .dns(SafeDns())
        // Без системного прокси: иначе SafeDns не видит IP назначения за proxy (SSRF).
        .proxy(java.net.Proxy.NO_PROXY)
        .addInterceptor(UserAgentInterceptor(version))
        .followRedirects(true)
        .followSslRedirects(true)
        // Каждый фактический хоп (в т.ч. redirect) обязан быть HTTPS; лимит редиректов.
        .addNetworkInterceptor(HttpsAndRedirectLimitInterceptor(MAX_REDIRECTS))

    /** Клиент каталога radio-browser: строгие таймауты (раздел 10). callTimeout 12 с —
     *  тарпит-зеркала не должны растягивать цепочку поиска на минуты (см. PROGRESS 2026-12). */
    fun okHttp(version: String): OkHttpClient = base(version)
        .eventListener(pathDebug)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /** Клиент аудиопотоков: callTimeout(0) — ограничение только connect/read. */
    fun streamingOkHttp(version: String): OkHttpClient = base(version)
        .dns(StreamingDns())
        .eventListener(streamingPathDebug)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    /**
     * Общий streaming-клиент для вкладки «Радио» и звонка будильника.
     * StreamingDns банит IP с битым сертификатом; retry будильника берёт другой A-запись.
     */
    val sharedStreamingOkHttp: OkHttpClient by lazy { streamingOkHttp("media") }

    fun radioBrowserApi(client: OkHttpClient, baseUrl: String): RadioBrowserApi {
        val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(RadioBrowserApi::class.java)
    }
}
