package app.radiorise.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Маппинг фильтра чипов → countrycode API: сентинел FAV не должен утекать в Radio Browser. */
class RadioFilterTest {

    @Test
    fun `FAV sentinel maps to null countrycode`() {
        assertNull(apiCountry("FAV"))
    }

    @Test
    fun `country code and null pass through`() {
        assertEquals("RU", apiCountry("RU"))
        assertEquals("US", apiCountry("US"))
        assertNull(apiCountry(null))
    }
}
