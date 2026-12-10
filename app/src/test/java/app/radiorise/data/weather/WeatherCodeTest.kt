package app.radiorise.data.weather

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AcUnit
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Thunderstorm
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material.icons.outlined.WbSunny
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** WMO weathercode → описание + плоская иконка (карточка погоды на «Будильниках»). */
class WeatherCodeTest {

    @Test
    fun `labels for typical codes`() {
        assertEquals("Ясно", wmoLabel(0))
        assertEquals("Малооблачно", wmoLabel(2))
        assertEquals("Пасмурно", wmoLabel(3))
        assertEquals("Туман", wmoLabel(48))
        assertEquals("Дождь", wmoLabel(63))
        assertEquals("Снег", wmoLabel(71))
        assertEquals("Ливень", wmoLabel(82))
        assertEquals("Гроза", wmoLabel(95))
    }

    @Test
    fun `unknown label code returns null - card is hidden`() {
        assertNull(wmoLabel(-1))
        assertNull(wmoLabel(1000))
    }

    @Test
    fun `typical icons map`() {
        assertSame(Icons.Outlined.WbSunny, wmoIcon(0, isDay = true))
        assertSame(Icons.Outlined.DarkMode, wmoIcon(0, isDay = false))
        assertSame(Icons.Outlined.BlurOn, wmoIcon(48, isDay = true))
        assertSame(Icons.Outlined.WaterDrop, wmoIcon(63, isDay = true))
        assertSame(Icons.Outlined.AcUnit, wmoIcon(71, isDay = true))
        assertSame(Icons.Outlined.Thunderstorm, wmoIcon(96, isDay = true))
    }

    @Test
    fun `unknown icon code falls back to Cloud`() {
        assertSame(Icons.Outlined.Cloud, wmoIcon(-1, isDay = true))
        assertSame(Icons.Outlined.Cloud, wmoIcon(1000, isDay = false))
    }
}
