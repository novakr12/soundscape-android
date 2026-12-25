package io.github.novakr12.soundscape

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h740dp-xhdpi")
class ScreenTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
    }

    @Test
    fun setupTextFits() = checkTextFits(SetupActivity::class.java)

    @Test
    fun downloadsTextFits() = checkTextFits(DownloadsActivity::class.java)

    @Test
    fun localMusicTextFits() {
        seedLocalLibrary()
        for (scale in SCALES) {
            withScreen(LocalMusicActivity::class.java, scale) { activity, content ->
                for ((tab, rowText) in LOCAL_TABS) {
                    clickTab(activity, content, tab)
                    waitForText(content) { shownTexts(content).any { it.text.toString() == rowText } }
                    assertEquals(
                        "text size $scale on tab ${activity.getString(tab)}",
                        emptyList<String>(),
                        cutTexts(content),
                    )
                }
            }
        }
    }

    private fun checkTextFits(screen: Class<out Activity>) {
        for (scale in SCALES) {
            withScreen(screen, scale) { _, content ->
                waitForText(content)
                assertEquals("text size $scale", emptyList<String>(), cutTexts(content))
            }
        }
    }

    private fun withScreen(screen: Class<out Activity>, scale: Float, body: (Activity, View) -> Unit) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(screen).setup()
        val activity = controller.get()
        body(activity, activity.findViewById(android.R.id.content))
        controller.pause().stop().destroy()
    }

    private fun seedLocalLibrary() {
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        LocalLibraryStore.addFolder(app, Uri.parse(treeUri))
        val entries = SONG_TITLES.map { title ->
            LocalEntry(
                track = LocalLibrary.buildTrack(
                    uriString = "$treeUri/document/primary%3AMusic%2F$title.flac",
                    fileName = "$title.flac",
                    metaTitle = title,
                    metaArtist = "Example Artist",
                    metaAlbum = "Example Album",
                    durationMs = 200_000L,
                ),
                folderUri = treeUri,
                folderName = "Music",
                fileName = "$title.flac",
            )
        }
        File(app.filesDir, LOCAL_CACHE_FILE).writeText(LocalLibrary.encodeEntries(entries))
    }

    private fun clickTab(activity: Activity, content: View, label: Int) {
        val name = activity.getString(label)
        waitForText(content) { shownTexts(content).any { it is Button && it.text.toString() == name } }
        shownTexts(content).first { it is Button && it.text.toString() == name }.performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitForText(content: View, ready: () -> Boolean = { shownTexts(content).isNotEmpty() }) {
        val end = System.currentTimeMillis() + 10_000
        while (!ready()) {
            assertTrue("the screen never showed the expected text", System.currentTimeMillis() < end)
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun cutTexts(view: View) = shownTexts(view).filter(::isCut).map { it.text.toString() }

    private fun shownTexts(view: View): List<TextView> = when {
        !view.isShown -> emptyList()
        view is ViewGroup -> (0 until view.childCount).flatMap { shownTexts(view.getChildAt(it)) }
        view is TextView && view !is EditText && view.text.isNotEmpty() -> listOf(view)
        else -> emptyList()
    }

    private fun isCut(view: TextView): Boolean {
        val layout = view.layout ?: return true
        val room = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
        val breaksWord = (1 until layout.lineCount).map(layout::getLineStart).any {
            view.text[it - 1].isLetter() && view.text[it].isLetter()
        }
        return breaksWord || layout.height > room || layout.getEllipsisCount(layout.lineCount - 1) > 0 ||
            view.left < 0 || view.right > (view.parent as View).width
    }

    private companion object {
        val SCALES = listOf(1f, 1.3f, 1.5f)
        val SONG_TITLES = listOf("Night Drive", "Morning Light", "Harbour Lights")
        val LOCAL_TABS = listOf(
            R.string.local_tab_songs to "Night Drive",
            R.string.local_tab_albums to "Example Album",
            R.string.local_tab_folders to "Music",
        )
        const val LOCAL_CACHE_FILE = "local_library.json"
    }
}
