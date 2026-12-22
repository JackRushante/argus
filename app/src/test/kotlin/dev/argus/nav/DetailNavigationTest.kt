package dev.argus.nav

import kotlin.test.Test
import kotlin.test.assertEquals

class DetailNavigationTest {
    @Test
    fun `an alert for another rule replaces the open detail`() {
        assertEquals(DetailNavigation.OPEN, detailNavigation(null, "a"))
        assertEquals(DetailNavigation.STAY, detailNavigation("a", "a"))
        assertEquals(DetailNavigation.REPLACE, detailNavigation("a", "b"))
    }
}
