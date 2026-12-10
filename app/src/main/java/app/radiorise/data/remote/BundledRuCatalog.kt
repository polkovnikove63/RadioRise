package app.radiorise.data.remote

import app.radiorise.core.model.Station
import app.radiorise.core.model.StationSource

/**
 * Аварийный офлайн-каталог (BundledFallbackCatalog): RU-станции + зарубежные потоки.
 *
 * На сетях с DPI-тарпитом radio-browser.info (см. PROGRESS 2026-12) зеркала
 * отвечают SocketTimeout, а Дача/Love Radio не покрывают «Европа», «Record» и т.п.
 * Зарубежный блок (SomaFM, Radio Paradise, Bauer/Akamai) закрывает jazz/classic/
 * chill/rock/pop, когда единственный источник зарубежного контента недоступен.
 * Все URL проверены HEAD/range из домашней сети без VPN (2026-12-07, см. чат);
 * SRG-потоки исключены — их редирект уводит на http://, который режет HostGuard.
 * Имя объекта и файла исторические: импорты и тесты не трогаем.
 */
object BundledRuCatalog {

    data class Entry(
        val id: String,
        val name: String,
        val url: String,
        /** Доп. слова для поиска (через запятую), без учёта регистра. */
        val aliases: String = "",
        val bitrate: Int? = null,
        val codec: String? = null,
        /** ISO-код страны для карточки; RU-блок по умолчанию. */
        val country: String = "RU",
    )

    /**
     * Короткие живые HTTPS-потоки hostingradio / radiorecord.
     * Не раздувать: это страховка, не замена каталога 06.
     */
    val ENTRIES: List<Entry> = listOf(
        Entry("bundled:europaplus", "Европа Плюс", "https://ep256.hostingradio.ru:8052/europaplus256.mp3", "европа,europa,europe,plus", 256, "MP3"),
        Entry("bundled:europaplus128", "Европа Плюс 128", "https://ep128.hostingradio.ru:8030/ep128", "европа,europa,europe", 128, "MP3"),
        Entry("bundled:dfm", "DFM", "https://dfm.hostingradio.ru/dfm96.aacp", "dfm,dance", 96, "AAC"),
        Entry("bundled:maximum", "Maximum", "https://maximum.hostingradio.ru/maximum96.aacp", "maximum,рок,rock", 96, "AAC"),
        Entry("bundled:retro", "Ретро FM", "https://retro.hostingradio.ru:8043/retro256.mp3", "ретро,retro", 256, "MP3"),
        Entry("bundled:nashe", "Наше Радио", "https://nashe1.hostingradio.ru/nashe-256", "наше,nashe", 256, "MP3"),
        Entry("bundled:chanson", "Радио Шансон", "https://chanson.hostingradio.ru:8041/chanson128.mp3", "шансон,chanson", 128, "MP3"),
        // Битрейт/кодек из ice-audio-info заголовков потока (320/MP3), не декларация.
        Entry("bundled:dorozhnoe", "Дорожное Радио", "https://dorognoe.hostingradio.ru:8000/radio", "дорожное,dorozhnoe", 320, "MP3"),
        Entry("bundled:record", "Radio Record", "https://radiorecord.hostingradio.ru/rr_main96.aacp", "record,рекорд", 96, "AAC"),
        Entry("bundled:hitfm", "Хит FM", "https://hitfm.hostingradio.ru/hitfm96.aacp", "хит,hit", 96, "AAC"),

        // ---- Cold start: популярные RU, проверены HEAD/range 2026-12-08 (см. чат) ----
        // Дача: домен radiodacha.hostingradio.ru отдаёт чужой сертификат,
        // живой TLS-поток — origin vdfm.ru. Битрейт замером (сходится к ~128).
        Entry("bundled:dacha", "Радио Дача", "https://listen13.vdfm.ru:8000/dacha",
            "дача,dacha", 128, "MP3"),
        // GPM-прогрессивные потоки (aacp = HE-AAC): битрейт наклоном двух замеров
        // (10 с и 20 с) — ~94 kbps → 96; HLS-плейлист здесь не источник: его
        // варианты — отдельные энкоды (128 LC), не этот поток.
        Entry("bundled:comedy", "Comedy Radio", "https://gpm.hostingradio.ru/gpm-comedyradio495.aacp",
            "comedy,комеди", 96, "AAC"),
        Entry("bundled:radio7", "Радио 7 на семи холмах", "https://radio7.hostingradio.ru:8040/radio7256.mp3",
            "радио 7,radio7,семи холмах", 256, "MP3"),
        // Детское: detifm.hostingradio.ru — тот же битый сертификат,
        // официальный поток — gpm.hostingradio.ru (редирект с 101.ru).
        Entry("bundled:detifm", "Детское Радио", "https://gpm.hostingradio.ru/gpm-detifm495.aacp",
            "детское,deti,дети", 96, "AAC"),

        // ---- Зарубежные (SomaFM / Radio Paradise / Bauer-Akamai; 200 OK без VPN, 2026-12-07) ----
        // Jazz
        Entry("bundled:somafm-sonicuniverse", "SomaFM Sonic Universe", "https://ice1.somafm.com/sonicuniverse-128-mp3",
            "sonic,universe,jazz,джаз", 128, "MP3", "US"),
        Entry("bundled:somafm-secretagent", "SomaFM Secret Agent", "https://ice1.somafm.com/secretagent-128-mp3",
            "secret,agent,jazz,джаз,lounge,лаунж", 128, "MP3", "US"),
        Entry("bundled:somafm-illstreet", "SomaFM Illinois Street Lounge", "https://ice1.somafm.com/illstreet-128-mp3",
            "illinois,lounge,лаунж,jazz,джаз,retro", 128, "MP3", "US"),
        // Classical
        Entry("bundled:classicfm", "Classic FM", "https://media-ssl.musicradio.com/ClassicFMMP3",
            "classic,классика,классическ,classic fm", 128, "MP3", "GB"),
        // Chillout / ambient
        Entry("bundled:somafm-groovesalad", "SomaFM Groove Salad", "https://ice1.somafm.com/groovesalad-128-mp3",
            "groove,salad,chill,chillout,чилл,эмбиент,ambient,lofi", 128, "MP3", "US"),
        Entry("bundled:somafm-lush", "SomaFM Lush", "https://ice1.somafm.com/lush-128-mp3",
            "lush,chill,чилл,vocal,вокал", 128, "MP3", "US"),
        Entry("bundled:somafm-dronezone", "SomaFM Drone Zone", "https://ice1.somafm.com/dronezone-128-mp3",
            "drone,zone,ambient,эмбиент,chill,чилл", 128, "MP3", "US"),
        Entry("bundled:rp-mellow", "Radio Paradise Mellow", "https://stream.radioparadise.com/mellow-128",
            "mellow,paradise,chill,чилл,rock,рок", 128, "MP3", "US"),
        // Pop / eclectic
        Entry("bundled:somafm-u80s", "SomaFM Underground 80s", "https://ice1.somafm.com/u80s-128-mp3",
            "80s,underground,pop,поп,retro,electronic", 128, "MP3", "US"),
        Entry("bundled:rp-main", "Radio Paradise", "https://stream.radioparadise.com/mp3-192",
            "paradise,rock,рок,pop,поп,eclectic", 192, "MP3", "US"),
        Entry("bundled:heart-london", "Heart London", "https://media-ssl.musicradio.com/HeartLondonMP3",
            "heart,pop,поп,london,лондон", 128, "MP3", "GB"),
        Entry("bundled:gold-london", "Gold Radio", "https://media-ssl.musicradio.com/GoldMP3",
            "gold,oldies,ретро,pop,поп", 128, "MP3", "GB"),
        // Rock
        Entry("bundled:somafm-seventies", "SomaFM The Seventies", "https://ice1.somafm.com/seventies-128-mp3",
            "seventies,70s,rock,рок,classic", 128, "MP3", "US"),
    )

    /** Полный каталог без поиска — для сеяния при первом запуске (cold start). */
    fun all(): List<Station> =
        ENTRIES.filter { HostGuard.checkHttpsUrl(it.url) is HostGuard.Check.Allowed }
            .map { it.toStation() }

    fun search(query: String?, offset: Int = 0, limit: Int = 30): List<Station> {
        val q = query?.trim()?.lowercase().orEmpty()
        return ENTRIES.asSequence()
            .filter { HostGuard.checkHttpsUrl(it.url) is HostGuard.Check.Allowed }
            .filter { e ->
                if (q.isEmpty()) true
                else {
                    val name = e.name.lowercase()
                    if (name.contains(q)) return@filter true
                    e.aliases.split(',')
                        .map { it.trim().lowercase() }
                        .filter { it.isNotEmpty() }
                        .any { alias -> alias.contains(q) || q.contains(alias) }
                }
            }
            .drop(offset.coerceAtLeast(0))
            .take(limit)
            .map { it.toStation() }
            .toList()
    }

    private fun Entry.toStation(): Station = Station(
        id = id,
        externalUuid = null,
        source = StationSource.CATALOG,
        name = name,
        url = url,
        originalUrl = null,
        favicon = null,
        countryCode = country,
        tags = aliases.ifBlank { null },
        codec = codec,
        bitrate = bitrate,
        lastCheckOk = null,
        checkedAt = null,
        favorite = false,
    )
}

/** Новое имя каталога; старые импорты (StationRepository, тесты) продолжают работать. */
typealias BundledFallbackCatalog = BundledRuCatalog
