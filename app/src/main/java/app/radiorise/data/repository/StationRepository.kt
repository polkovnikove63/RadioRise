package app.radiorise.data.repository

import app.radiorise.core.model.Station
import app.radiorise.core.model.StationSource
import app.radiorise.data.ce.CatalogCacheDao
import app.radiorise.data.ce.CatalogCacheEntity
import app.radiorise.data.ce.StationDao
import app.radiorise.data.ce.StationEntity
import app.radiorise.data.remote.BundledRuCatalog
import app.radiorise.data.remote.CatalogError
import app.radiorise.data.remote.CatalogResult
import app.radiorise.data.remote.HostGuard
import app.radiorise.data.remote.LocalCatalogSource
import app.radiorise.data.remote.RadioBrowserApi
import app.radiorise.data.remote.ServerDiscovery
import app.radiorise.data.remote.StationDto
import app.radiorise.data.repository.Mappers.toDomain
import app.radiorise.data.repository.Mappers.toEntity
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Каталог станций (раздел 06): поиск/избранное/свои HTTPS-станции, кэш 24 ч
 * (stale допустим офлайн), snapshot URL по UUID. Клики — только при явном запуске.
 */
class StationRepository(
    /** Фабрика API на base URL — failover зеркал (06). */
    private val apiFactory: (String) -> RadioBrowserApi,
    private val stationDao: StationDao,
    private val cacheDao: CatalogCacheDao,
    private val discovery: ServerDiscovery,
    private val registerClick: (String) -> Unit = {},
    /**
     * Резервный каталог RU-холдингов (доступен без VPN); null — источник выключен.
     * Применяется после полного провала обоих проходов по зеркалам radio-browser.
     */
    private val localSource: LocalCatalogSource? = null,
    /** Офлайн-страховка популярных RU-станций (Европа/Record/…); тесты могут подменить. */
    private val bundledSearch: (String?, Int) -> List<Station> = { q, off ->
        BundledRuCatalog.search(q, off)
    },
) {
    // Лениво: candidates() делает блокирующий DNS — не на этапе конструирования репозитория.
    private val primaryApi: RadioBrowserApi by lazy { apiFactory(discovery.candidates().first()) }

    companion object {
        const val CACHE_TTL_MS = 24 * 3600_000L
        const val CACHE_MAX_ENTRIES = 1000

        /** Серверная сортировка по спецификации (раздел 06). */
        const val SEARCH_ORDER = "clickcount"

        /**
         * Резервная сортировка: clickcount на зеркалах периодически деградирует
         * (полный скан кликов, ответ не укладывается ни в один таймаут — 2026-12),
         * votes отвечает за доли секунды. Применяется, только если ВСЕ зеркала
         * дали TIMEOUT — сигнатура зависшего скана, а не локальной сети.
         */
        const val FALLBACK_ORDER = "votes"

        /**
         * Сколько ждём цепочку зеркал после готовности локального каталога.
         * Один callTimeout каталога: если радио-browser не уложился — тарпит,
         * показываем локальный, не растягивая поиск на минуты.
         */
        const val LOCAL_GRACE_MS = 12_000L
    }

    fun observeAll(): Flow<List<Station>> =
        stationDao.observeAll().map { list -> list.map { it.toDomain() } }

    fun observeFavorites(): Flow<List<Station>> =
        observeAll().map { list -> list.filter { it.favorite } }

    /**
     * Поиск: серверная сортировка (order=clickcount), пагинация 30, отмена старых запросов
     * обеспечивает вызывающий (Job). Failover зеркал. Весь сетевой цикл — на IO:
     * discovery.candidates() делает блокирующий DNS-lookup.
     * Все зеркала ответили TIMEOUT (деградация clickcount-скана на зеркалах) —
     * резервный проход с order=votes. Полный провал зеркал (блокировка
     * radio-browser на уровне сети, см. PROGRESS.md 2026-12) — локальный
     * каталог RU-холдингов, затем stale-кэш.
     *
     * Локальный каталог гоняется с цепочкой зеркал параллельно: на заблокированных
     * сетях цепочка таймаутится минуты, а локальный отвечает за секунды. Приоритет
     * по ТЗ сохраняется: у цепочки есть LOCAL_GRACE_MS после готовности локального,
     * иначе показывается локальный (радио-browser отстаёт >12 с — почти наверняка тарпит).
     */
    suspend fun search(query: String?, countryCode: String?, tag: String?, offset: Int = 0): CatalogResult<List<Station>> =
        withContext(Dispatchers.IO) {
            val errors = mutableListOf<CatalogError>()
            android.util.Log.i("StationRepo", "search start q='${query?.take(40)}' offset=$offset")

            /** Цепочка зеркал (clickcount → votes) + stale-кэш; null — не ответила. */
            suspend fun chain(): CatalogResult.Ok<List<Station>>? {
                val primary = runSearch(query, countryCode, tag, offset, SEARCH_ORDER, errors)
                if (primary != null) return primary

                // Резерв — по сигнатуре деградации скана: был TIMEOUT (зависший
                // clickcount-скан) и нет серверных/битых ответов. Примесь OFFLINE
                // допустима (DNS/сеть отваливаются после долгих зависаний зеркал):
                // если сеть реально лежит, резервный проход упадёт быстро и вернёт
                // исходную ошибку — маскировки нет.
                if (CatalogError.TIMEOUT in errors &&
                    errors.none { it == CatalogError.SERVER || it == CatalogError.BAD_RESPONSE }
                ) {
                    runSearch(query, countryCode, tag, offset, FALLBACK_ORDER, errors)
                        ?.let { return it }
                }

                // Офлайн: stale-выдача кэша помечается как локальная (04.3).
                return readCache(cacheKey(query, countryCode, tag, offset))
                    ?.let { CatalogResult.Ok(it, stale = true) }
            }

            val local = localSource
            val result: CatalogResult<List<Station>> = if (local == null) {
                chain()
                    ?: bundledSearch(query, offset).takeIf { it.isNotEmpty() }?.let { CatalogResult.Ok(it) }
                    ?: CatalogResult.Err(errors.firstOrNull() ?: CatalogError.SERVER)
            } else {
                coroutineScope {
                    val chainDeferred = async<CatalogResult.Ok<List<Station>>?> { chain() }
                    // Холдинги + bundled: «европа» не в Дача/Love, но есть в аварийном списке.
                    val localDeferred = async {
                        val holdings = runCatching { local.fetch(query, offset) }.getOrNull()
                        val bundled = runCatching { bundledSearch(query, offset) }.getOrElse { emptyList() }
                        mergeLocal(holdings, bundled)
                    }
                    select<CatalogResult<List<Station>>> {
                        chainDeferred.onAwait { chainResult ->
                            chainResult ?: run {
                                val localReady = localDeferred.await()
                                localReady?.takeIf { it.isNotEmpty() }?.let { CatalogResult.Ok(it) }
                                    ?: CatalogResult.Err(errors.firstOrNull() ?: CatalogError.SERVER)
                            }
                        }
                        localDeferred.onAwait { localReady ->
                            val chainResult = withTimeoutOrNull(LOCAL_GRACE_MS) { chainDeferred.await() }
                            when {
                                // Цепочка успела — она приоритетнее (06).
                                chainResult != null -> chainResult
                                localReady != null && localReady.isNotEmpty() -> {
                                    chainDeferred.cancel()
                                    CatalogResult.Ok(localReady)
                                }
                                // Локальный пуст (запрос не в его названиях) — ждём цепочку до конца.
                                else -> chainDeferred.await()
                                    ?: bundledSearch(query, offset).takeIf { it.isNotEmpty() }
                                        ?.let { CatalogResult.Ok(it) }
                                    ?: CatalogResult.Err(errors.firstOrNull() ?: CatalogError.SERVER)
                            }
                        }
                    }
                }
            }
            when (result) {
                is CatalogResult.Ok -> android.util.Log.i(
                    "StationRepo",
                    "search ok n=${result.value.size} stale=${result.stale} q='${query?.take(40)}'",
                )
                is CatalogResult.Err -> android.util.Log.w(
                    "StationRepo",
                    "search err=${result.error} q='${query?.take(40)}' seen=$errors",
                )
            }
            result
        }

    /** Один проход по зеркалам с фиксированной сортировкой; Ok — успех, null — все не удались. */
    private suspend fun runSearch(
        query: String?,
        countryCode: String?,
        tag: String?,
        offset: Int,
        order: String,
        errors: MutableList<CatalogError>,
    ): CatalogResult.Ok<List<Station>>? {
        for (baseUrl in discovery.candidates()) {
            try {
                val api = withApi(baseUrl)
                val result = api.search(
                    name = query?.takeIf { it.isNotBlank() },
                    countryCode = countryCode,
                    tag = tag,
                    order = order,
                    offset = offset,
                )
                discovery.markWorking(baseUrl)
                val stations = result.mapNotNull { it.toStation() }
                cacheResult(cacheKey(query, countryCode, tag, offset), result)
                return CatalogResult.Ok(stations)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Отмена (выиграл локальный каталог и отменил chainDeferred, либо
                // отменён сам поиск) — не ошибка каталога: пробрасываем, чтобы не
                // портить errors для условия резервного прохода по votes.
                throw e
            } catch (e: retrofit2.HttpException) {
                android.util.Log.d("StationRepo", "search[$order] $baseUrl -> SERVER ${e.code()}")
                errors += CatalogError.SERVER
            } catch (e: java.net.SocketTimeoutException) {
                android.util.Log.d("StationRepo", "search[$order] $baseUrl -> TIMEOUT: $e")
                errors += CatalogError.TIMEOUT
            } catch (e: java.io.IOException) {
                android.util.Log.d("StationRepo", "search[$order] $baseUrl -> OFFLINE: $e")
                errors += CatalogError.OFFLINE
            } catch (e: Exception) {
                android.util.Log.d("StationRepo", "search[$order] $baseUrl -> BAD_RESPONSE: $e")
                errors += CatalogError.BAD_RESPONSE
            }
        }
        return null
    }

    /** Обновление актуального URL по UUID при просмотре/ручном обновлении (06). */
    suspend fun refreshById(externalUuid: String): CatalogResult<Station> = withContext(Dispatchers.IO) {
        val errors = mutableListOf<CatalogError>()
        for (baseUrl in discovery.candidates()) {
            try {
                val api = withApi(baseUrl)
                val dto = api.byUuid(externalUuid)
                discovery.markWorking(baseUrl)
                val station = dto.toStation() ?: return@withContext CatalogResult.Err(CatalogError.BAD_RESPONSE)
                // Обновляем только сетевые поля: favorite — выбор пользователя,
                // checkedAt/lastCheckOk затирать нулями из свежей копии нельзя (06).
                val entity = station.toEntity().preservingUserFields(stationDao.byId(station.id))
                stationDao.upsert(entity)
                return@withContext CatalogResult.Ok(entity.toDomain())
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Отмена запроса — не ошибка каталога (та же причина, что и в search).
                throw e
            } catch (e: retrofit2.HttpException) {
                errors += CatalogError.SERVER
            } catch (e: java.net.SocketTimeoutException) {
                errors += CatalogError.TIMEOUT
            } catch (e: java.io.IOException) {
                errors += CatalogError.OFFLINE
            } catch (e: Exception) {
                errors += CatalogError.BAD_RESPONSE
            }
        }
        CatalogResult.Err(errors.firstOrNull() ?: CatalogError.OFFLINE)
    }

    /** Явный пользовательский запуск — регистрация клика по правилам API (06). */
    suspend fun onUserStarted(station: Station) {
        // primaryApi лениво делает DNS-lookup; вся работа с сетью — только на IO.
        withContext(Dispatchers.IO) {
            val uuid = station.externalUuid ?: return@withContext
            try {
                primaryApi.registerClick(uuid)
            } catch (e: Exception) {
                // Сбой статистики не мешает воспроизведению (06).
                android.util.Log.d("StationRepo", "registerClick failed: $e")
            }
        }
    }

    /** Собственная станция: HTTPS валидация, запрет приватных адресов (раздел 10). */
    suspend fun addCustom(name: String, url: String): CatalogResult<Station> {
        when (val check = HostGuard.checkHttpsUrl(url)) {
            is HostGuard.Check.Blocked ->
                return CatalogResult.Err(
                    if (check.reason == "NOT_HTTPS") CatalogError.BLOCKED_URL else CatalogError.BAD_RESPONSE
                )
            is HostGuard.Check.Allowed -> Unit
        }
        val station = Station(
            id = UUID.randomUUID().toString(),
            externalUuid = null,
            source = StationSource.CUSTOM,
            name = name.take(60),
            url = url.trim(),
            originalUrl = null,
            favicon = null,
            countryCode = null,
            tags = null,
            codec = null,
            bitrate = null,
            lastCheckOk = null,
            checkedAt = null,
            favorite = false,
        )
        stationDao.upsert(station.toEntity())
        return CatalogResult.Ok(station)
    }

    suspend fun setFavorite(id: String, favorite: Boolean) = stationDao.setFavorite(id, favorite)

    /**
     * Избранное для станции из любого списка (в т.ч. из результатов поиска, которые
     * не сохранены в DAO): UPDATE без строки — тихий no-op, поэтому сначала upsert (06).
     */
    suspend fun setFavorite(station: Station, favorite: Boolean) = withContext(Dispatchers.IO) {
        // Станция уже сохранена — не затирать её метаданные копией из поиска
        // (checkedAt/lastCheckOk в свежем DTO всегда null). Новое favorite задано
        // выше: preserveFavorite = false, иначе слияние погасит метку пользователя.
        val entity = station.toEntity().copy(favorite = favorite)
            .preservingUserFields(stationDao.byId(station.id), preserveFavorite = false)
        stationDao.upsert(entity)
    }

    suspend fun byId(id: String): Station? = stationDao.byId(id)?.toDomain()

    suspend fun favorites(): List<Station> = stationDao.favorites().map { it.toDomain() }

    // ---- private ----

    /**
     * holdings=null — сеть холдингов упала; empty — ответили, но по запросу пусто.
     * Bundled дописывается без дублей по URL.
     */
    private fun mergeLocal(holdings: List<Station>?, bundled: List<Station>): List<Station>? {
        if (holdings == null && bundled.isEmpty()) return null
        if (bundled.isEmpty()) return holdings
        if (holdings.isNullOrEmpty()) return bundled
        val seen = holdings.map { it.url }.toHashSet()
        return holdings + bundled.filter { it.url !in seen }
    }

    private fun withApi(baseUrl: String): RadioBrowserApi = apiFactory(baseUrl)

    /**
     * Слияние свежей копии каталога с сохранённой строкой: upsert переписывает строку
     * целиком, поэтому пользовательские/накопленные поля берём из существующей записи.
     * @param preserveFavorite false — когда новое значение favorite уже задано вызывающим
     *   (setFavorite): иначе слияние гасит только что поставленную пользователем метку.
     */
    private fun StationEntity.preservingUserFields(
        existing: StationEntity?,
        preserveFavorite: Boolean = true,
    ): StationEntity =
        if (existing == null) this
        else copy(
            favorite = if (preserveFavorite) existing.favorite else favorite,
            checkedAt = existing.checkedAt,
            lastCheckOk = existing.lastCheckOk ?: lastCheckOk,
        )

    private suspend fun cacheResult(key: String, dtos: List<StationDto>) {
        try {
            val json = kotlinx.serialization.json.Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(StationDto.serializer()),
                dtos,
            )
            cacheDao.upsert(CatalogCacheEntity(key, json, System.currentTimeMillis()))
            cacheDao.prune(System.currentTimeMillis() - CACHE_TTL_MS)
        } catch (e: Exception) { }
    }

    private suspend fun readCache(key: String): List<Station>? {
        return try {
            val entry = cacheDao.byKey(key) ?: return null
            // Offline fallback только в пределах TTL; старше — как будто кэша нет
            // (иначе stale URL живут месяцами до первого успешного поиска с prune).
            if (System.currentTimeMillis() - entry.fetchedAtMs > CACHE_TTL_MS) return null
            val dtos = kotlinx.serialization.json.Json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(StationDto.serializer()),
                entry.responseJson,
            )
            dtos.mapNotNull { it.toStation() }
        } catch (e: Exception) {
            null
        }
    }

    private fun cacheKey(query: String?, country: String?, tag: String?, offset: Int) =
        listOfNotNull(query, country, tag, offset.toString()).joinToString("|")

    /** DTO → Station: приоритет безопасный url_resolved, иначе url (06). */
    private fun StationDto.toStation(): Station? {
        val uuid = stationuuid ?: return null
        val resolved = url_resolved?.let { safe(it) }
        val original = url?.let { safe(it) }
        val chosen = resolved ?: original ?: return null
        return Station(
            id = "rb:$uuid",
            externalUuid = uuid,
            source = StationSource.CATALOG,
            name = (name ?: "").take(120).ifBlank { "—" },
            url = chosen,
            originalUrl = original?.takeIf { it != chosen },
            favicon = favicon?.let { safe(it) },
            countryCode = Mappers.correctedCountry(chosen, countrycode),
            tags = tags,
            codec = codec,
            bitrate = Mappers.normalizeBitrate(bitrate),
            lastCheckOk = lastcheckok?.let { it == 1 },
            checkedAt = null,
            favorite = false,
        )
    }

    private fun safe(raw: String): String? {
        if (raw.length > HostGuard.MAX_URL_LENGTH) return null
        return if (HostGuard.checkHttpsUrl(raw) is HostGuard.Check.Allowed) raw else null
    }
}
