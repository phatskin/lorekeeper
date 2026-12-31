package local.oss.chronicle.features.bookdetails

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiobookDetailsLayoutContractTest {
    @Test
    fun `details uses readable progress labels and a touchable download status`() {
        val document = parser().parse(layoutFile())
        val totalProgress = findById(document, "progress")
        val download = findById(document, "download_indicator_container")
        val more = findById(document, "info_expand_summary")
        val tracks = findById(document, "tracks")
        val collapsing = document.getElementsByTagName("com.google.android.material.appbar.CollapsingToolbarLayout").item(0)
        val connectivity = findById(document, "connectivity_container")

        assertEquals("@{`Total ` + viewModel.progressString}", totalProgress?.getAttributeNS(ANDROID_NAMESPACE, "text"))
        assertEquals("true", download?.getAttributeNS(ANDROID_NAMESPACE, "clickable"))
        assertEquals("@style/TextAppearance.Chronicle.LinkButton", more?.getAttribute("style"))
        assertEquals("@dimen/space_small", tracks?.getAttributeNS(ANDROID_NAMESPACE, "paddingTop"))
        assertEquals("true", collapsing?.let { (it as org.w3c.dom.Element).getAttributeNS(ANDROID_NAMESPACE, "clipChildren") })
        assertEquals("?attr/lorekeeperBackground", connectivity?.getAttributeNS(ANDROID_NAMESPACE, "background"))
        assertTrue(findById(document, "chapters_title") != null)
        assertNotNull(findById(document, "progressPercentage"))
    }

    private fun layoutFile(): File = sequenceOf(
        File("src/main/res/layout/fragment_audiobook_details.xml"),
        File("app/src/main/res/layout/fragment_audiobook_details.xml"),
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
    }
}
