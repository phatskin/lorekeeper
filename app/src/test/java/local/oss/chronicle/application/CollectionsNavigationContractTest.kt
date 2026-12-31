package local.oss.chronicle.application

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CollectionsNavigationContractTest {
    @Test
    fun `collections destination is present and not explicitly hidden`() {
        val menu = File("src/main/res/menu/bottom_nav_menu.xml").readText()
        val idPosition = menu.indexOf("android:id=\"@+id/nav_collections\"")
        val itemStart = menu.lastIndexOf("<item", idPosition)
        val itemEnd = menu.indexOf("/>", idPosition)
        val collectionsItem =
            if (idPosition >= 0 && itemStart >= 0 && itemEnd > itemStart) {
                menu.substring(itemStart, itemEnd)
            } else {
                null
            }

        assertTrue("Collections must remain a navigation destination", collectionsItem != null)
        assertFalse(
            "Collections must not be hidden by the menu resource",
            collectionsItem?.contains("android:visible=\"false\"") == true,
        )
    }
}
