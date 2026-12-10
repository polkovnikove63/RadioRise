package app.radiorise.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.radiorise.core.model.Station
import app.radiorise.data.remote.CatalogError
import app.radiorise.data.remote.CatalogResult
import app.radiorise.di.AppContainer
import app.radiorise.radio.playback.NormalRadioService
import app.radiorise.radio.playback.RadioPlayback
import app.radiorise.ui.theme.FabAccent
import app.radiorise.ui.theme.FabOnAccent
import app.radiorise.ui.theme.cardBorder
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Сентинел чипа «Избранное» в countryFilter: в API не уходит, список фильтруется по favorite. */
internal const val FAV_FILTER = "FAV"

/** Фильтр чипа → countrycode для API: сентинел FAV превращается в null. Тестируется. */
internal fun apiCountry(filter: String?): String? = filter?.takeUnless { it == FAV_FILTER }

/**
 * Радио (06, 8.1): поиск по каталогу Radio Browser, избранное, свои HTTPS-станции.
 * Запуск станции — явный клик → NormalRadioService (USAGE_MEDIA) + click-регистрация.
 */
class RadioViewModel(private val container: AppContainer) : ViewModel() {

    data class SearchUi(
        val loading: Boolean = false,
        val stale: Boolean = false,
        val error: String? = null,
        val results: List<Station> = emptyList(),
        val lastQuery: String? = null,
        /** Идёт подгрузка следующей страницы — футер-спиннер списка. */
        val isLoadingMore: Boolean = false,
        /** Последняя страница была полной — есть смысл запрашивать следующую. */
        val canLoadMore: Boolean = true,
    )

    val savedStations = container.stationRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Последняя запущенная станция — для «Недавно играло» (итерация 2). */
    val lastPlayedStationId: StateFlow<String?> = container.settingsRepository.settings
        .map { it.lastPlayedStationId }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Строка поиска: настройка «Настроек» — выключенная прячет поле, чипы остаются. */
    val showSearch: StateFlow<Boolean> = container.settingsRepository.settings
        .map { it.showSearch }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Запомнить станцию как последнюю проигранную (вызывается при старте воспроизведения). */
    fun rememberPlayed(station: Station) = viewModelScope.launch {
        container.settingsRepository.setLastPlayedStationId(station.id)
    }

    private val _search = MutableStateFlow(SearchUi())
    val search: StateFlow<SearchUi> = _search

    /** Фильтр чипов: null = «Все», FAV_FILTER = «Избранное», иначе ISO-код страны.
     *  Каскад источников не зависит от фильтра. */
    val countryFilter = MutableStateFlow<String?>(null)

    private var searchJob: Job? = null
    private var loadMoreJob: Job? = null

    /** Новые запросы отменяют старые (06); повторный «Найти» с тем же запросом
     *  не перезапускает поиск — на заблокированных сетях цепочка долгая, и
     *  нетерпеливый ретап раньше обрывал её на середине, не дав закончить. */
    fun search(query: String, countryCode: String? = countryFilter.value) {
        val q = query.trim()
        if (searchJob?.isActive == true && search.value.lastQuery == q && search.value.loading) return
        searchJob?.cancel()
        loadMoreJob?.cancel()
        // FAV — сентинел UI: в countrycode API уходит null, по сердечку фильтрует список.
        val api = apiCountry(countryCode)
        if (q.isBlank() && api == null) {
            _search.value = SearchUi()
            return
        }
        searchJob = viewModelScope.launch {
            // lastQuery сохраняем на время загрузки/ошибки — иначе список
            // откатывается к «Сохранённым» и кажется, что поиск «не работает».
            _search.value = SearchUi(loading = true, lastQuery = q)
            when (val r = container.stationRepository.search(q, api, null)) {
                is CatalogResult.Ok -> _search.value = SearchUi(
                    stale = r.stale,
                    // Дубли бывают уже в первом ответе: зеркала отдают одну станцию
                    // под разными uuid (или в обоих вариантах url). items(key=id)
                    // падает на повторном id — фильтруем и по id, и по url.
                    results = r.value.dedupeByIdAndUrl(),
                    lastQuery = q,
                    canLoadMore = r.value.size >= PAGE_SIZE,
                )
                is CatalogResult.Err -> _search.value = SearchUi(
                    error = errorText(r.error),
                    lastQuery = q,
                )
            }
        }
    }

    /** Смена фильтра страны: активный поиск перезапускается с новым countrycode.
     *  Offset не наследуется: search() создаёт SearchUi заново, и размер нового
     *  списка с нуля задаёт базу для следующей подгрузки. */
    fun setCountry(code: String?) {
        if (countryFilter.value == code) return
        countryFilter.value = code
        _search.value.lastQuery?.let { search(it) }
    }

    /**
     * Подгрузка следующей страницы: offset = размер уже показанного списка.
     * Репозиторий возвращает самостоятельный результат для этого offset —
     * добавление к списку делает ViewModel через copy(), а не перезапись.
     */
    fun loadMore() {
        val cur = _search.value
        // FAV не уходит в API: пагинация идёт по всем, сердечко фильтрует список.
        val country = apiCountry(countryFilter.value)
        // Без поиска и без страны подгружать нечего — показаны «Сохранённые станции».
        if (cur.lastQuery == null && country == null) return
        if (cur.loading || cur.isLoadingMore || cur.error != null || !cur.canLoadMore) return
        val offset = cur.results.size
        if (offset == 0) return
        _search.value = cur.copy(isLoadingMore = true)
        loadMoreJob = viewModelScope.launch {
            // Пустой запрос валиден: репозиторий превращает blank в name=null,
            // остаётся фильтр countrycode — «все станции страны».
            when (val r = container.stationRepository.search(cur.lastQuery, country, null, offset)) {
                is CatalogResult.Ok -> {
                    val known = _search.value.results
                    // Дублей быть не должно (offset), но зеркала иногда сдвигают
                    // выдачу между запросами — фильтруем по id.
                    val fresh = r.value.filter { add -> known.none { it.id == add.id } }
                    _search.value = _search.value.copy(
                        stale = _search.value.stale || r.stale,
                        results = known + fresh,
                        isLoadingMore = false,
                        canLoadMore = r.value.size >= PAGE_SIZE,
                    )
                }
                // Ошибка подгрузки не убивает показанный список: спиннер гаснет,
                // дозкролл запустит следующую попытку.
                is CatalogResult.Err -> _search.value = _search.value.copy(isLoadingMore = false)
            }
        }
    }

    fun clearSearch() {
        searchJob?.cancel()
        loadMoreJob?.cancel()
        _search.value = SearchUi()
    }

    /** Регистрация клика — вызывается после явного запуска станции пользователем (06). */
    fun registerClick(station: Station) {
        viewModelScope.launch { container.stationRepository.onUserStarted(station) }
    }

    /** Избранное из любого списка: несохранённая станция (например, из поиска) сначала сохраняется. */
    fun setFavorite(station: Station, favorite: Boolean) = viewModelScope.launch {
        container.stationRepository.setFavorite(station, favorite)
        // Результаты поиска — снимок; иначе сердце остаётся пустым, хотя CE уже favorite=true,
        // а повторный тап снова пишет favorite=true (снять нельзя).
        val cur = _search.value
        if (cur.results.isNotEmpty()) {
            _search.value = cur.copy(
                results = cur.results.map { s ->
                    if (s.id == station.id || s.url == station.url) s.copy(favorite = favorite) else s
                },
            )
        }
    }

    fun addCustom(name: String, url: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            when (val r = container.stationRepository.addCustom(name, url)) {
                is CatalogResult.Ok -> {
                    // Новая станция должна быть видна: сбрасываем возможный пустой поиск.
                    _search.value = SearchUi()
                    onResult(null)
                }
                is CatalogResult.Err -> onResult(errorText(r.error))
            }
        }
    }

    private fun errorText(e: CatalogError): String = when (e) {
        CatalogError.OFFLINE -> "Нет сети"
        CatalogError.SERVER -> "Ошибка сервера каталога"
        CatalogError.BAD_RESPONSE -> "Некорректный ответ каталога"
        CatalogError.BLOCKED_URL -> "URL заблокирован: только HTTPS, без приватных адресов"
        CatalogError.TIMEOUT -> "Превышено время ожидания"
    }

    companion object {
        /** Совпадает с limit=30 в RadioBrowserApi — полная страница = «есть ещё». */
        const val PAGE_SIZE = 30
    }

    /** Первая встреча каждого id и url: повторный id роняет items(key=id), повторный url — визуальный дубликат. */
    private fun List<Station>.dedupeByIdAndUrl(): List<Station> {
        val ids = HashSet<String>(size)
        val urls = HashSet<String>(size)
        return filter { ids.add(it.id) && urls.add(it.url) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RadioScreen(
    container: AppContainer,
    vm: RadioViewModel = viewModel { RadioViewModel(container) },
) {
    // VM создаётся после unlock (CE); контекст берём из графа лениво.
    val context = LocalContext.current
    val saved by vm.savedStations.collectAsStateWithLifecycle()
    val searchUi by vm.search.collectAsStateWithLifecycle()
    val country by vm.countryFilter.collectAsStateWithLifecycle()
    val playback by RadioPlayback.state.collectAsStateWithLifecycle()
    val lastPlayedId by vm.lastPlayedStationId.collectAsStateWithLifecycle()
    val showSearch by vm.showSearch.collectAsStateWithLifecycle()

    // Единая точка запуска станции: play + click-регистрация + «Недавно играло».
    fun playStation(station: Station) {
        NormalRadioService.play(context, station.url, station.name)
        vm.registerClick(station)
        vm.rememberPlayed(station)
    }

    // Режим поиска: есть запрос / идёт загрузка / ошибка — не подмешиваем сохранённые.
    val inSearchMode = searchUi.lastQuery != null || searchUi.loading || searchUi.error != null
    val searchDoneEmpty = inSearchMode && !searchUi.loading &&
            searchUi.error == null && searchUi.results.isEmpty()

    var query by rememberSaveable { mutableStateOf("") }
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    fun runSearch() {
        // Кнопки «Найти» больше нет; повторный запрос во время загрузки гасим здесь.
        if (searchUi.loading) return
        focusManager.clearFocus()
        vm.search(query)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Радио") },
                // Статус-бар уже учтён внешним Scaffold в AppRoot — без повторного инсета.
                windowInsets = WindowInsets(0, 0, 0, 0),
                actions = {
                    // C-01: FAB «+» убран — перекрывал «Плей» у нижних станций.
                    // Добавление станции переехало в action бара.
                    IconButton(onClick = { showAddDialog = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "Добавить станцию")
                    }
                },
            )
        },
    ) { padding ->
        // Поиск, чипы, мини-плеер и список станций: единый блок для обоих режимов вёрстки.
        // LazyColumn с weight(1f) — в ландшафте список получает остаток высоты, а не
        // выталкивается за экран карточками. compact — телефон в ландшафте: короткий
        // экран, поиск и чипы сжимаются (см. вызов в конце экрана).
        val controlsAndList: @Composable ColumnScope.(Boolean) -> Unit = { compact ->
                    // C-03: поиск в стиле SearchBar M3 — пилюля, иконка лупы, запуск с клавиатуры
                    // (ImeAction.Search). compact (телефон в ландшафте): ширина фиксирована;
                    // жёсткую высоту убрали — она ломала внутренние отступы поля и прижимала
                    // текст вниз (contentPadding у строкового OutlinedTextField нет, поэтому
                    // стандартная высота ~56 dp: там контент центрируется сам). Текст ввода
                    // и плейсхолдер — bodyMedium: читаемо и одинакового размера.
            val searchField: @Composable (Modifier) -> Unit = { mod ->
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = {
                        Text(
                            "Поиск станций",
                            style = if (compact) {
                                MaterialTheme.typography.bodyMedium
                            } else {
                                MaterialTheme.typography.bodyLarge
                            },
                        )
                    },
                    modifier = mod,
                    shape = RoundedCornerShape(if (compact) 20.dp else 28.dp),
                    singleLine = true,
                    textStyle = if (compact) {
                        MaterialTheme.typography.bodyMedium
                    } else {
                        MaterialTheme.typography.bodyLarge
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { runSearch() }),
                    leadingIcon = {
                        Icon(
                            Icons.Filled.Search,
                            contentDescription = null,
                            modifier = Modifier.size(if (compact) 20.dp else 24.dp),
                        )
                    },
                    trailingIcon = {
                        if (query.isNotEmpty() || inSearchMode) {
                            IconButton(onClick = {
                                query = ""
                                vm.clearSearch()
                            }) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "Очистить поиск",
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }
                    },
                )
            }
            // Первый чип — «Все» (country == null, по умолчанию): все сохранённые.
            // Второй — «Избранное» (сентинел FAV_FILTER) с сердечком. Коды стран
            // (ISO 3166-1 alpha-2 — база radio-browser) ищут по countrycode как раньше.
            val countries = listOf(
                null to "Все",
                FAV_FILTER to "Избранное",
                "RU" to "RU",
                "US" to "US",
                "DE" to "DE",
                "FR" to "FR",
            )
            if (compact) {
                // Телефон в ландшафте: один Row — поиск фиксированной ширины слева
                // (280 dp, высота min 40 dp — не жёсткая), чипы справа в LazyRow
                // на остатке ширины; на вертикаль уходит одна строка вместо двух.
                // Чипы, не влезшие в остаток, скроллятся горизонтально.
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Настройка «Показывать строку поиска»: выключена — остаются
                    // только чипы, они занимают всю ширину Row.
                    if (showSearch) searchField(Modifier.width(280.dp).heightIn(min = 40.dp))
                    LazyRow(
                        Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(countries) { (code, label) ->
                            CountryFilterChip(
                                code = code,
                                label = label,
                                selected = country == code,
                                onSelect = { vm.setCountry(code) },
                            )
                        }
                    }
                }
            } else {
                if (showSearch) searchField(Modifier.fillMaxWidth())
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    countries.forEach { (code, label) ->
                        CountryFilterChip(
                            code = code,
                            label = label,
                            selected = country == code,
                            onSelect = { vm.setCountry(code) },
                        )
                    }
                }
            }
            if (searchUi.loading) {
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator()
                }
            }
            searchUi.error?.let { err ->
                Column(Modifier.padding(8.dp)) {
                    Text(err, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { runSearch() }) { Text("Повторить") }
                }
            }
            if (searchUi.stale) {
                Text("Офлайн: показан кэш (может быть устаревшим)", modifier = Modifier.padding(8.dp))
            }

            // «Недавно играло» (итерация 2): последняя запущенная станция из БД.
            // Не дублируем, если она уже играет; в режиме поиска скрываем — список
            // результатов важнее. hidden в twoPane не переносим — секция компактная.
            val lastPlayed = lastPlayedId?.let { id -> saved.firstOrNull { it.id == id } }
            val lastPlayedIsCurrent = lastPlayed != null &&
                    playback.url == lastPlayed.url &&
                    (playback.status == RadioPlayback.Status.CONNECTING ||
                            playback.status == RadioPlayback.Status.PLAYING)
            if (lastPlayed != null && !lastPlayedIsCurrent && !inSearchMode) {
                Text(
                    "Недавно играло",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Card(Modifier.fillMaxWidth(), border = cardBorder()) {
                    Row(
                        Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Outlined.History,
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            lastPlayed.name,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { playStation(lastPlayed) },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = "Слушать ${lastPlayed.name}")
                        }
                    }
                }
            }

            // Мини-плеер переехал в AppRoot (глобальный над навигацией) — здесь его нет,
            // иначе на экране Радио было бы два плеера.

            // Бесконечный скролл: до конца списка осталось ≤2 элемента — подгружаем.
            val listState = rememberLazyListState()
            val nearEnd by remember {
                derivedStateOf {
                    val info = listState.layoutInfo
                    val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
                    info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
                }
            }
            LaunchedEffect(nearEnd) {
                if (nearEnd) vm.loadMore()
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                // FAB «+» убран (переехал в TopAppBar) — большой отступ больше не нужен.
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                val favById = saved.associate { it.id to it.favorite }
                val favByUrl = saved.associate { it.url to it.favorite }
                fun withSavedFavorite(s: Station): Station {
                    val fav = favById[s.id] ?: favByUrl[s.url] ?: s.favorite
                    return if (fav == s.favorite) s else s.copy(favorite = fav)
                }
                val list = when {
                    searchUi.results.isNotEmpty() ->
                        searchUi.results.map(::withSavedFavorite)
                            // Поиск при чипе «Избранное»: показываем только с сердечком.
                            .let { if (country == FAV_FILTER) it.filter { s -> s.favorite } else it }
                    inSearchMode -> emptyList()
                    // Чип «Избранное»: только станции с сердечком.
                    country == FAV_FILTER -> saved.filter { it.favorite }
                    // C-07: фильтр страны действует и на сохранённые — заголовок «Станции RU»
                    // не должен врать. Без кода страны (null) станция под фильтром не видна.
                    country != null -> saved.filter { it.countryCode == country }
                    // Чип «Все»: все сохранённые станции без фильтра.
                    else -> saved
                }
                // Заголовок для «Избранного» не пишем — чип с сердечком уже говорит сам
                // (иначе две надписи подряд). Для стран — «Станции RU» и т.д.
                val header = when {
                    searchUi.loading -> "Ищем…"
                    searchUi.results.isNotEmpty() -> "Результаты поиска"
                    searchUi.error != null -> "Поиск не удался"
                    searchDoneEmpty -> "Ничего не найдено"
                    // C-06: фильтр страны отражается в заголовке — видно, что выбран RU.
                    country != null && country != FAV_FILTER -> "Станции $country"
                    // Чип «Избранное» — заголовок скрыт, чип уже говорит сам.
                    country == FAV_FILTER -> null
                    else -> "Сохранённые"
                }
                if (header != null) {
                    item {
                        Text(
                            header,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
                // FAV + поиск с результатами, где нет ни одного сердечка, — не пустота без слов.
                if (country == FAV_FILTER && searchUi.results.isNotEmpty() && list.isEmpty() &&
                    !searchUi.loading
                ) {
                    item(key = "fav-in-results-empty") {
                        Text(
                            "В результатах поиска нет избранных станций",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                // Пустое избранное — не пустой экран: подсказка, откуда брать станции.
                if (!inSearchMode && country == FAV_FILTER && saved.none { it.favorite } &&
                    searchUi.results.isEmpty() && searchUi.error == null && !searchUi.loading
                ) {
                    item(key = "favorites_hint") {
                        Text(
                            "Нет избранного — отмечайте станции сердечком, они соберутся здесь.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                items(list, key = { it.id }) { station ->
                    val isCurrent = playback.url == station.url &&
                            (playback.status == RadioPlayback.Status.CONNECTING ||
                                    playback.status == RadioPlayback.Status.PLAYING)
                    StationCard(
                        station = station,
                        isCurrent = isCurrent,
                        onPlay = { playStation(station) },
                        onStop = { NormalRadioService.stop() },
                        onFavorite = { vm.setFavorite(station, !station.favorite) },
                    )
                }
                if (searchUi.isLoadingMore) {
                    item(key = "load-more") {
                        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.Center) {
                            CircularProgressIndicator()
                        }
                    }
                }
            }
        }

        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Телефон в ландшафте: ширина как у планшета (twoPane по ширине включился
            // бы), но высота < 480 dp — экран короткий: одна колонка, а карточки сна и
            // погоды скрыты — телефон повернули слушать радио, а не смотреть на кольцо.
            val isPhoneLandscape = maxWidth > maxHeight && maxHeight < 480.dp
            val twoPane = !isPhoneLandscape &&
                    currentWindowWidthSizeClass() != WindowWidthSizeClass.Compact
            Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
                if (twoPane) {
                    // Планшет: виджеты сверху слева (без вертикального «парения»),
                    // поиск/список справа; блок ограничен по ширине.
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Row(
                            Modifier
                                .widthIn(max = 960.dp)
                                .fillMaxWidth()
                                .fillMaxSize(),
                        ) {
                            Column(
                                Modifier
                                    .weight(0.38f)
                                    .verticalScroll(rememberScrollState())
                                    .padding(end = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SleepCountdownCard(container = container, compact = true)
                                WeatherSummaryCard(container)
                            }
                            Column(Modifier.weight(0.62f)) { controlsAndList(false) }
                        }
                    }
                } else {
                    // Телефон: портрет — компактная карточка сна сверху; ландшафт — только
                    // станции и плеер. weight(1f): панель занимает остаток высоты после
                    // карточки, а не весь экран (иначе её weight-список считается от
                    // полной высоты и наезжает на контент).
                    if (!isPhoneLandscape) {
                        SleepCountdownCard(
                            container = container,
                            modifier = Modifier.padding(bottom = 4.dp),
                            compact = true,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) { controlsAndList(isPhoneLandscape) }
                }
            }
        }
    }

    if (showAddDialog) {
        var name by rememberSaveable { mutableStateOf("") }
        var url by rememberSaveable { mutableStateOf("") }
        var err by rememberSaveable { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Своя станция") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Название") })
                    OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("HTTPS-URL потока") })
                    err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    when {
                        name.isBlank() -> err = "Укажите название"
                        url.isBlank() -> err = "Укажите URL потока"
                        else -> vm.addCustom(name, url) { e ->
                            if (e == null) showAddDialog = false else err = e
                        }
                    }
                }) { Text("Добавить") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("Отмена") }
            },
        )
    }
}

/** Чип фильтра стран: единый вид в портретной Row и в ландшафтной LazyRow. */
@Composable
private fun CountryFilterChip(
    code: String?,
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onSelect,
        label = { Text(label) },
        leadingIcon = if (code == FAV_FILTER) {
            {
                Icon(
                    Icons.Filled.Favorite,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (selected) FabOnAccent else FabAccent,
                )
            }
        } else {
            null
        },
        // C-04: выбранный — оранжевая заливка с тёмным текстом (акцент FAB),
        // невыбранный — прозрачный фон с тонкой обводкой.
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Color.Transparent,
            labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
            selectedContainerColor = FabAccent,
            selectedLabelColor = FabOnAccent,
        ),
        border = if (selected) {
            null
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        },
    )
}

@Composable
private fun StationCard(
    station: Station,
    isCurrent: Boolean,
    onPlay: () -> Unit,
    onStop: () -> Unit,
    onFavorite: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(),
        border = cardBorder(),
    ) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(station.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    listOfNotNull(
                        station.countryCode,
                        station.bitrate?.let { "$it kbps" },
                        station.codec,
                        if (station.lastCheckOk == false) "недоступна" else null,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = onFavorite,
                modifier = Modifier.semantics {
                    // B-06: действие + явное состояние избранного.
                    contentDescription = if (station.favorite) {
                        "Убрать из избранного: ${station.name}"
                    } else {
                        "Добавить в избранное: ${station.name}"
                    }
                    stateDescription = if (station.favorite) "В избранном" else "Не в избранном"
                },
            ) {
                Icon(
                    // C-05: Outlined.FavoriteBorder — раньше бралась filled-версия и сердце
                    // всегда было залитым. Избранное — оранжевое, остальное — приглушённое.
                    if (station.favorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (station.favorite) FabAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = if (isCurrent) onStop else onPlay) {
                // Stop, не Pause: live-стрим при остановке уничтожается —
                // «пауза» обещала бы возобновление, которого не будет.
                Icon(
                    if (isCurrent) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = if (isCurrent) "Остановить" else "Слушать",
                    modifier = Modifier.size(24.dp),
                    tint = if (isCurrent) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                )
            }
        }
    }
}

/** Мини-плеер перенесён в AppRoot.kt — глобальный для всех вкладок. */
