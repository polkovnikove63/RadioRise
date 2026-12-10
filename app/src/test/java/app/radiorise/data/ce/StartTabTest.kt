package app.radiorise.data.ce

import app.radiorise.ui.nav.Routes
import app.radiorise.ui.startTabAsNavKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Итерация 3: маппинг StartTab ↔ DataStore / стартовый NavKey. */
class StartTabTest {

    @Test
    fun `parseStartTab maps known names and falls back to ALARMS`() {
        assertEquals(StartTab.ALARMS, parseStartTab("ALARMS"))
        assertEquals(StartTab.RADIO, parseStartTab("RADIO"))
        assertEquals(StartTab.ALARMS, parseStartTab(null))
        assertEquals(StartTab.ALARMS, parseStartTab(""))
        assertEquals(StartTab.ALARMS, parseStartTab("bogus"))
    }

    @Test
    fun `startTabAsNavKey maps to Alarms or Radio route`() {
        assertSame(Routes.Alarms, startTabAsNavKey(StartTab.ALARMS))
        assertSame(Routes.Radio, startTabAsNavKey(StartTab.RADIO))
    }
}
