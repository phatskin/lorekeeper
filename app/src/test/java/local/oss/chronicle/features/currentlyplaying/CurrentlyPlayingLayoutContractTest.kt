package local.oss.chronicle.features.currentlyplaying

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CurrentlyPlayingLayoutContractTest {
    @Test
    fun `chapters heading is rendered by the chapter list`() {
        val document = parser()
            .parse(layoutFile())
        assertEquals(null, findById(document, "chapters_title"))
        assertNotNull(findById(document, "tracks"))
    }

    @Test
    fun `chapter list and return control remain present`() {
        val document = parser()
            .parse(layoutFile())

        assertNotNull(findById(document, "tracks"))
        assertNotNull(findById(document, "return_to_player"))
    }

    @Test
    fun `toolbar owns heading and listening actions are an explicit labeled row`() {
        val document = parser().parse(layoutFile())
        val toolbar = findById(document, "details_toolbar")
        val chapterTitle = findById(document, "chapter_title")
        val controls = findById(document, "listening_controls")
        val divider = findById(document, "listening_controls_divider")
        val speed = findById(document, "change_speed_button")
        val collapsing = document.getElementsByTagName("com.google.android.material.appbar.CollapsingToolbarLayout").item(0)

        assertNotNull(toolbar)
        assertNotNull(chapterTitle)
        assertNotNull(controls)
        assertNotNull(divider)
        assertEquals("@drawable/ic_speedometer", speed?.getAttributeNS(ANDROID_NAMESPACE, "src"))
        assertTrue(speed?.getAttributeNS(ANDROID_NAMESPACE, "contentDescription")?.contains("Playback speed") == true)
        assertEquals("true", (collapsing as org.w3c.dom.Element).getAttributeNS(ANDROID_NAMESPACE, "clipChildren"))
        val childElements = controls?.childNodes?.let { nodes ->
            (0 until nodes.length).count { nodes.item(it).nodeType == org.w3c.dom.Node.ELEMENT_NODE }
        }
        assertEquals(3, childElements)
    }

    @Test
    fun `main play control is not anchored to the hidden book title`() {
        val document = parser().parse(layoutFile())
        val play = findById(document, "details_pause_play")

        assertEquals(
            "@id/chapter_duration",
            play?.getAttributeNS(APP_NAMESPACE, "layout_constraintTop_toBottomOf"),
        )
    }

    private fun layoutFile(): File = sequenceOf(
        File("src/main/res/layout/fragment_currently_playing.xml"),
        File("app/src/main/res/layout/fragment_currently_playing.xml"),
    ).first { it.isFile }

    private fun parser() = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder()

    private fun findById(document: org.w3c.dom.Document, id: String): org.w3c.dom.Element? {
        val nodes = document.getElementsByTagName("*")
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as org.w3c.dom.Element
            val resourceId = element.getAttributeNS(ANDROID_NAMESPACE, "id")
            if (resourceId == "@+id/$id" || resourceId == "@id/$id") return element
        }
        return null
    }

    companion object {
        private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
        private const val APP_NAMESPACE = "http://schemas.android.com/apk/res-auto"
    }
}

