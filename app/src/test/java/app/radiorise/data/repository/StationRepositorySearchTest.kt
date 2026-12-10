package app.radiorise.data.repository

import app.radiorise.data.ce.CatalogCacheDao
import app.radiorise.data.ce.CatalogCacheEntity
import app.radiorise.data.ce.StationDao
import app.radiorise.data.ce.StationEntity
import app.radiorise.data.remote.CatalogResult
import app.radiorise.data.remote.CountryDto
import app.radiorise.data.remote.LocalCatalogSource
import app.radiorise.data.remote.RadioBrowserApi
import app.radiorise.data.remote.ServerDiscovery
import app.radiorise.data.remote.StationDto
import app.radiorise.data.remote.TagDto
import app.radiorise.data.repository.Mappers.toEntity
import java.net.SocketTimeoutException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Резервный проход поиска: деградировавший clickcount-скан (все зеркала TIMEOUT)
 * → повтор с order=votes; успешный основной проход fallback не запускает.
 */
class StationRepositorySearchTest {

    private class FakeApi(
        private val behavior: (order: String) -> List<StationDto>,
    ) : RadioBrowserApi {
        val requestedOrders = mutableListOf<String>()
        val clicks = mutableListOf<String>()
        override suspend fun search(
            name: String?, countryCode: String?, tag: String?, hideBroken: Boolean,
            order: String, reverse: String, limit: Int, offset: Int,
        ): List<StationDto> {
            requestedOrders += order
            return behavior(order)
        }
        override suspend fun byUuid(uuid: String): StationDto = StationDto(stationuuid = uuid)
        override suspend fun countries(): List<CountryDto> = emptyList()
        override suspend fun tags(): List<TagDto> = emptyList()
        override suspend fun registerClick(uuid: String): StationDto {
            clicks += uuid
            return StationDto(stationuuid = uuid)
        }
    }

    private class FakeStationDao : StationDao {
        val upserted = mutableListOf<StationEntity>()
        private val store = linkedMapOf<String, StationEntity>()
        override fun observeAll(): Flow<List<StationEntity>> = flowOf(emptyList())
        override suspend fun byId(id: String): StationEntity? = store[id]
        override suspend fun favorites(): List<StationEntity> =
            store.values.filter { it.favorite }
        override suspend fun setFavorite(id: String, favorite: Boolean) {
            store[id]?.let { store[id] = it.copy(favorite = favorite) }
        }
        override suspend fun upsert(station: StationEntity) {
            upserted += station
            store[station.id] = station
        }
        override suspend fun upsertAll(stations: List<StationEntity>) {
            stations.forEach { upsert(it) }
        }
        override suspend fun delete(id: String) {
            store.remove(id)
        }
        override suspend fun count() = store.size
        override suspend fun ids(): List<String> = store.keys.toList()
    }

    private class FakeCacheDao : CatalogCacheDao {
        override suspend fun byKey(key: String): CatalogCacheEntity? = null
        override suspend fun upsert(entry: CatalogCacheEntity) {}
        override suspend fun prune(before: Long) {}
    }

    private fun repo(
        apiFactory: (String) -> RadioBrowserApi,
        discovery: ServerDiscovery = ServerDiscovery(lookup = { emptyList() }),
        localSource: LocalCatalogSource? = null,
        // Герметичность: аварийный каталог (задача 1, SomaFM и др.) отвечает на
        // запросы вроде "jazz" и ломает ожидания Err — по умолчанию отключён.
        bundled: (String?, Int) -> List<app.radiorise.core.model.Station> = { _, _ -> emptyList() },
    ): StationRepository = StationRepository(
        apiFactory = apiFactory,
        stationDao = FakeStationDao(),
        cacheDao = FakeCacheDao(),
        discovery = discovery,
        localSource = localSource,
        bundledSearch = bundled,
    )

    private fun repo(api: FakeApi): StationRepository = repo({ api })

    // URL без пробелов: пробел в пути даёт MALFORMED у URI и станция отфильтруется.
    private fun dto(name: String) = StationDto(
        stationuuid = "u-$name", name = name,
        url = "https://example.com/stream",
    )

    @Test
    fun `all-mirror TIMEOUT on clickcount falls back to votes`() = runTest {
        val api = FakeApi(behavior = { order ->
            if (order == StationRepository.SEARCH_ORDER) throw SocketTimeoutException("degraded scan")
            listOf(dto("Jazz FM"))
        })
        val result = repo(api).search("jazz", null, null)

        assertTrue(result is CatalogResult.Ok)
        result as CatalogResult.Ok
        assertEquals(false, result.stale)
        assertEquals(1, result.value.size)
        assertEquals("Jazz FM", result.value[0].name)
        // Основной проход (bootstrap — одно зеркало de1), резервный — до первого успеха.
        assertEquals(
            listOf(SEARCH, FALLBACK),
            api.requestedOrders,
        )
    }

    @Test
    fun `successful clickcount pass does not trigger fallback`() = runTest {
        val api = FakeApi(behavior = { order ->
            check(order == StationRepository.SEARCH_ORDER) { "unexpected fallback" }
            listOf(dto("Jazz FM"))
        })
        val result = repo(api).search("jazz", null, null)

        // Успех на первом зеркале — цикл прерывается.
        assertEquals(listOf(SEARCH), api.requestedOrders)
    }

    @Test
    fun `non-timeout errors do not trigger fallback`() = runTest {
        val api = FakeApi(behavior = { order ->
            check(order == StationRepository.SEARCH_ORDER) { "unexpected fallback" }
            throw java.net.ConnectException("network down")
        })
        val result = repo(api).search("jazz", null, null)

        assertTrue(result is CatalogResult.Err)
        assertEquals(listOf(SEARCH), api.requestedOrders)
    }

    @Test
    fun `full radio-browser failure falls back to local catalog`() = runTest {
        val api = FakeApi(behavior = { _ -> throw SocketTimeoutException("blocked by DPI") })
        val local = StubLocalSource(listOf(localStation("Дорожное радио")))
        val result = repo({ api }, localSource = local).search("jazz", null, null)

        assertTrue(result is CatalogResult.Ok)
        result as CatalogResult.Ok
        assertEquals(false, result.stale)
        assertEquals(listOf("Дорожное радио"), result.value.map { it.name })
        // Локальный источник не проходит через зеркальный API: только 2 прохода.
        assertEquals(listOf(SEARCH, FALLBACK), api.requestedOrders)
    }

    @Test
    fun `local catalog failure falls through to error`() = runTest {
        val api = FakeApi(behavior = { _ -> throw SocketTimeoutException("blocked by DPI") })
        val result = repo({ api }, localSource = StubLocalSource(null)).search("jazz", null, null)

        assertTrue(result is CatalogResult.Err)
    }

    @Test
    fun `mixed TIMEOUT and OFFLINE across mirrors still falls back to votes`() = runTest {
        // Живой сценарий 2026-12: de1 завис на clickcount-скане (TIMEOUT),
        // у fi1 отвалился DNS (OFFLINE); fi1 не отвечает и на votes.
        val timeoutApi = FakeApi(behavior = { order ->
            if (order == StationRepository.SEARCH_ORDER) throw SocketTimeoutException("degraded scan")
            listOf(dto("Jazz FM"))
        })
        val dnsFailApi = FakeApi(behavior = { _ -> throw java.net.UnknownHostException("fi1") })
        // Два фейковых DNS-хоста: порядок обхода зеркал при этом не важен.
        val discovery = ServerDiscovery(lookup = {
            listOf(
                java.net.InetAddress.getByAddress("fi1.api.radio-browser.info", byteArrayOf(10, 0, 0, 1)),
                java.net.InetAddress.getByAddress("de1.api.radio-browser.info", byteArrayOf(10, 0, 0, 2)),
            )
        })
        val result = repo({ baseUrl ->
            if ("fi1" in baseUrl) dnsFailApi else timeoutApi
        }, discovery).search("jazz", null, null)

        assertTrue(result is CatalogResult.Ok)
        result as CatalogResult.Ok
        assertEquals(false, result.stale)
        assertEquals(1, result.value.size)
        // Порядок зеркал в candidates() перемешан, поэтому проверяем инварианты:
        // каждый хост один раз в основном проходе; votes-фолбэк состоялся
        // (de1 всегда отвечает на votes, fi1 падает и в резерве).
        assertEquals(1, timeoutApi.requestedOrders.count { it == SEARCH })
        assertEquals(1, dnsFailApi.requestedOrders.count { it == SEARCH })
        assertTrue(
            FALLBACK in timeoutApi.requestedOrders || FALLBACK in dnsFailApi.requestedOrders,
        )
    }

    @Test
    fun `favorite on unsaved search result upserts station with favorite flag`() = runTest {
        val dao = FakeStationDao()
        val repository = StationRepository(
            apiFactory = { FakeApi(behavior = { emptyList() }) },
            stationDao = dao,
            cacheDao = FakeCacheDao(),
            discovery = ServerDiscovery(lookup = { emptyList() }),
        )
        val fromSearch = localStation("Jazz FM").copy(externalUuid = "u-jazz")

        repository.setFavorite(fromSearch, favorite = true)

        // UPDATE без строки был бы тихим no-op: несохранённая станция сначала upsertится.
        assertEquals(1, dao.upserted.size)
        assertEquals(true, dao.upserted.single().favorite)
        assertEquals("Jazz FM", dao.upserted.single().name)
    }

    @Test
    fun `setFavorite on saved station keeps new favorite and existing metadata`() = runTest {
        val dao = FakeStationDao()
        val repository = StationRepository(
            apiFactory = { FakeApi(behavior = { emptyList() }) },
            stationDao = dao,
            cacheDao = FakeCacheDao(),
            discovery = ServerDiscovery(lookup = { emptyList() }),
        )
        val saved = localStation("Jazz FM").copy(externalUuid = "u-jazz", checkedAt = 42L)
        dao.upsert(saved.toEntity())

        repository.setFavorite(saved, favorite = true)

        // Регрессия: слияние с существующей строкой не должно гасить новую метку
        // (favorite из .copy приоритетнее existing) и должно сохранить checkedAt.
        val stored = dao.byId("loc:Jazz FM")!!
        assertEquals(true, stored.favorite)
        assertEquals(42L, stored.checkedAt)
    }

    @Test
    fun `onUserStarted registers click and survives api failure`() = runTest {
        val api = FakeApi(behavior = { emptyList() })
        val repository = StationRepository(
            apiFactory = { api },
            stationDao = FakeStationDao(),
            cacheDao = FakeCacheDao(),
            discovery = ServerDiscovery(lookup = { emptyList() }),
        )

        // Клик по станции с UUID регистрируется (и не на main-потоке).
        repository.onUserStarted(localStation("Radio Test").copy(externalUuid = "u-test"))
        assertEquals(listOf("u-test"), api.clicks)

        // Станции без UUID (локальный каталог/свои) клик не регистрируют.
        repository.onUserStarted(localStation("Local"))
        assertEquals(1, api.clicks.size)

        // Сбой статистики не роняет воспроизведение (06).
        val failing = StationRepository(
            apiFactory = { error("api must not be built") },
            stationDao = FakeStationDao(),
            cacheDao = FakeCacheDao(),
            discovery = ServerDiscovery(lookup = { emptyList() }),
        )
        failing.onUserStarted(localStation("Broken").copy(externalUuid = "u-broken"))
    }

    private companion object {
        const val SEARCH = StationRepository.SEARCH_ORDER
        const val FALLBACK = StationRepository.FALLBACK_ORDER
    }
    private class StubLocalSource(
        private val result: List<app.radiorise.core.model.Station>?,
    ) : LocalCatalogSource(apiFactory = { error("network must not be touched in stub") }, hosts = emptyList()) {
        override suspend fun fetch(query: String?, offset: Int, limit: Int) = result
    }

    private fun localStation(name: String) = app.radiorise.core.model.Station(
        id = "loc:$name", externalUuid = null,
        source = app.radiorise.core.model.StationSource.CATALOG,
        name = name, url = "https://stream2.n340.com/1_test", originalUrl = null,
        favicon = null, countryCode = "RU", tags = null, codec = null,
        bitrate = null, lastCheckOk = null, checkedAt = null, favorite = false,
    )
}
