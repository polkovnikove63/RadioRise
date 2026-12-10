package app.radiorise.ui

import app.radiorise.core.model.Station
import app.radiorise.core.model.StationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StationMetaLineTest {

    @Test
    fun `formats country and first genre tag`() {
        assertEquals(
            "GB · Classical",
            stationMetaLine(station(country = "gb", tags = "classical,news")),
        )
        assertEquals(
            "RU · Pop",
            stationMetaLine(station(country = "RU", tags = "pop")),
        )
    }

    @Test
    fun `skips missing parts`() {
        assertEquals("DE", stationMetaLine(station(country = "DE", tags = null)))
        assertEquals("Jazz", stationMetaLine(station(country = null, tags = "jazz")))
        assertNull(stationMetaLine(null))
        assertNull(stationMetaLine(station(country = "  ", tags = "")))
    }

    private fun station(country: String?, tags: String?) = Station(
        id = "1",
        externalUuid = null,
        source = StationSource.CATALOG,
        name = "Test",
        url = "https://example.com/stream",
        originalUrl = null,
        favicon = null,
        countryCode = country,
        tags = tags,
        codec = null,
        bitrate = null,
        lastCheckOk = null,
        checkedAt = null,
        favorite = false,
    )
}
