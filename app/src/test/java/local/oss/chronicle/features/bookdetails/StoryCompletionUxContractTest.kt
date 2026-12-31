package local.oss.chronicle.features.bookdetails

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoryCompletionUxContractTest {
    @Test
    fun `both screens open the shared story completion editor`() {
        val detailsMenu = file("src/main/res/menu/audiobook_details_menu.xml").readText()
        val nowPlayingMenu = file("src/main/res/menu/currently_playing_menu.xml").readText()
        val detailsSource = file("src/main/java/local/oss/chronicle/features/bookdetails/AudiobookDetailsFragment.kt").readText()
        val playingSource = file("src/main/java/local/oss/chronicle/features/currentlyplaying/CurrentlyPlayingFragment.kt").readText()
        val editorSource = file("src/main/java/local/oss/chronicle/features/bookdetails/StoryCompletionEditor.kt").readText()
        val debugMenu = file("src/debug/res/menu/currently_playing_menu.xml").readText()
        val betaMenu = file("src/beta/res/menu/currently_playing_menu.xml").readText()

        assertTrue(detailsMenu.contains("set_story_completion_point"))
        assertTrue(nowPlayingMenu.contains("set_story_completion_point"))
        assertTrue(debugMenu.contains("set_story_completion_point"))
        assertTrue(betaMenu.contains("set_story_completion_point"))
        assertTrue(detailsSource.contains("book_details_heading"))
        assertTrue(playingSource.contains("now_playing_heading"))
        assertTrue(detailsSource.contains("StoryCompletionEditor.show"))
        assertTrue(playingSource.contains("StoryCompletionEditor.show"))
        assertTrue(editorSource.contains("StoryCompletionCalculator.logicalChapterChoices"))
    }

    @Test
    fun `chapter picker provides scrolling and one final save action`() {
        val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(file("src/main/res/layout/dialog_story_completion_picker.xml"))

        assertNotNull(findById(document, "story_completion_chapter_list"))
        assertNotNull(findById(document, "story_completion_save_button"))
        assertNotNull(findById(document, "story_completion_timestamp_button"))
        assertTrue(file("src/main/res/layout/list_item_story_completion_chapter.xml").exists())
    }

    private fun file(relativePath: String): File = sequenceOf(
        File(relativePath),
        File("app/$relativePath"),
    ).first { it.isFile }

    private fun findById(document: org.w3c.dom.Document, id: String): org.w3c.dom.Element? {
        val nodes = document.getElementsByTagName("*")
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as org.w3c.dom.Element
            val value = element.getAttributeNS(ANDROID_NAMESPACE, "id")
            if (value == "@+id/$id" || value == "@id/$id") return element
        }
        return null
    }

    companion object {
        private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    }
}
