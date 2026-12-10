package app.radiorise.data.remote

import org.junit.Assert.assertTrue
import org.junit.Test

class BundledRuCatalogTest {
    @Test
    fun `европа finds Europa Plus`() {
        val hits = BundledRuCatalog.search("европа")
        assertTrue(hits.any { it.name.contains("Европа", ignoreCase = true) })
        assertTrue(hits.all { it.url.startsWith("https://") })
    }

    @Test
    fun `blank query returns popular set`() {
        assertTrue(BundledRuCatalog.search("").size >= 5)
    }

    @Test
    fun `cold start additions are searchable and https only`() {
        for (q in listOf("дача", "comedy", "радио 7", "детское")) {
            assertTrue("no hits for '$q'", BundledRuCatalog.search(q).isNotEmpty())
        }
        val all = BundledRuCatalog.all()
        assertTrue(all.any { it.id == "bundled:dacha" })
        assertTrue(all.any { it.id == "bundled:comedy" })
        assertTrue(all.any { it.id == "bundled:radio7" })
        assertTrue(all.any { it.id == "bundled:detifm" })
        assertTrue(all.all { it.url.startsWith("https://") })
    }
}
